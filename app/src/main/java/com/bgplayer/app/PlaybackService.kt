package com.bgplayer.app

import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.bgplayer.core.BgLog
import com.bgplayer.core.Chapter
import com.bgplayer.core.ChapterExclusions
import com.bgplayer.core.ChapterNavigator
import com.bgplayer.core.ChapterReader
import com.bgplayer.core.ForegroundPolicy
import com.bgplayer.core.HeadsetButtonDetector
import com.bgplayer.core.PlaybackSnapshot
import com.bgplayer.core.RandomAccessSource
import com.bgplayer.core.SleepTimer
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import java.io.FileInputStream
import java.util.concurrent.Executors

/**
 * Owns the player. Lives as a foreground media service, so audio keeps playing
 * with the screen off or the app in background.
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {

    companion object {
        private const val TAG = "Service"
        /** While playing, the position is saved this often: a kill loses at most this much. */
        private const val SAVE_INTERVAL_MS = 2_000L
    }

    private lateinit var exo: ExoPlayer
    private var session: MediaSession? = null
    private lateinit var detector: HeadsetButtonDetector
    private lateinit var sleepTimer: SleepTimer
    private lateinit var foregroundPolicy: ForegroundPolicy
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "chapters") }

    /** In-memory only (no cache between launches): mediaId -> chapters. */
    private val chapterCache = HashMap<String, List<Chapter>>()

    /** mediaId -> file key (name + size) used for per-file chapter exclusions. */
    private val fileKeys = HashMap<String, String>()
    /** file key -> exclusions (loaded from ExclusionStore on first use). */
    private val exclusionsByFile = HashMap<String, ChapterExclusions>()

    @Volatile var sleepRemainingMs: Long = -1
        private set

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate() {
        super.onCreate()
        BgLog.i(TAG, "onCreate")
        exo = ExoPlayer.Builder(this)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                /* handleAudioFocus = */ true
            )
            .setHandleAudioBecomingNoisy(true) // pause when headphones are unplugged
            .setWakeMode(C.WAKE_MODE_LOCAL)    // keep CPU awake with the screen off
            .build()
        exo.repeatMode = if (Prefs.loop) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        BgLog.i(TAG, "repeat mode from settings: ${repeatName(exo.repeatMode)}")
        exo.addListener(playerListener)

        val scheduler = HandlerScheduler(main)
        foregroundPolicy = ForegroundPolicy(scheduler, { keep, reason ->
            BgLog.i(TAG, "foreground policy: keep=$keep ($reason)")
            // Becoming "keep" is applied by Media3's own notification updates (see onUpdateNotification).
            // Losing it must be pushed explicitly: nothing else happens in the player at that moment.
            if (!keep) session?.let { onUpdateNotification(it, false) }
        }, ForegroundPolicy.DEFAULT_PAUSE_TIMEOUT_MS)
        detector = HeadsetButtonDetector(scheduler) { action ->
            BgLog.i(TAG, "headset action $action")
            when (action) {
                HeadsetButtonDetector.Action.PLAY_PAUSE -> togglePlayPause("headset")
                HeadsetButtonDetector.Action.NEXT_CHAPTER -> nextChapter("headset")
                HeadsetButtonDetector.Action.PREVIOUS_CHAPTER -> previousChapter("headset")
                null -> {}
            }
        }
        sleepTimer = SleepTimer(scheduler, object : SleepTimer.Listener {
            override fun onVolume(volume: Float) {
                exo.volume = volume
            }

            override fun onExpired() {
                BgLog.i(TAG, "sleep timer expired -> pause")
                exo.pause()
            }

            override fun onTick(remainingMs: Long) {
                sleepRemainingMs = remainingMs
            }
        })

        val activityIntent = Intent(this, PlayerActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pending = PendingIntent.getActivity(
            this, 0, activityIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        session = MediaSession.Builder(this, ChapterPlayer(exo))
            .setCallback(sessionCallback)
            .setSessionActivity(pending)
            .build()
        PlayerHub.service = this
        restoreSnapshot()
        updateForegroundPolicy("onCreate")
    }

    /**
     * Media3 asks to start the foreground only while playing. We also keep it for
     * ForegroundPolicy.DEFAULT_PAUSE_TIMEOUT_MS after a pause, otherwise with the screen off
     * Android freezes/kills the paused service within ~1 minute and the headset can't resume.
     */
    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        val keep = startInForegroundRequired || foregroundPolicy.keepForeground()
        BgLog.d(TAG, "onUpdateNotification media3Wants=$startInForegroundRequired policy=${foregroundPolicy.keepForeground()} -> foreground=$keep")
        try {
            super.onUpdateNotification(session, keep)
        } catch (t: Throwable) {
            BgLog.e(TAG, "foreground update failed (keep=$keep), falling back to Media3 default", t)
            if (keep != startInForegroundRequired) super.onUpdateNotification(session, startInForegroundRequired)
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        BgLog.d(TAG, "onGetSession from ${controllerInfo.packageName}")
        return session
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val keep = exo.playWhenReady && exo.mediaItemCount > 0
        BgLog.i(TAG, "onTaskRemoved, keepPlaying=$keep")
        saveSnapshot("task removed")
        if (!keep) stopSelf()
    }

    override fun onDestroy() {
        BgLog.i(TAG, "onDestroy")
        saveSnapshot("destroy")
        main.removeCallbacks(periodicSave)
        main.removeCallbacks(autoSkipCheck)
        foregroundPolicy.release()
        PlayerHub.service = null
        sleepTimer.cancel()
        detector.reset()
        session?.release()
        session = null
        exo.removeListener(playerListener)
        exo.release()
        io.shutdownNow()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ public API (via PlayerHub)

    fun currentChapters(): List<Chapter> {
        val id = exo.currentMediaItem?.mediaId ?: return emptyList()
        return chapterCache[id] ?: emptyList()
    }

    fun currentPositionMs(): Long = exo.currentPosition

    fun startSleepTimer(minutes: Int) {
        BgLog.i(TAG, "sleep timer: $minutes min")
        sleepTimer.start(minutes * 60_000L)
    }

    fun cancelSleepTimer() = sleepTimer.cancel()

    fun setVideoEnabled(enabled: Boolean) {
        BgLog.i(TAG, "video track ${if (enabled) "enabled" else "disabled (background)"}")
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, !enabled)
            .build()
    }

    /** Chosen in the "Главы" list: plays the chapter; an excluded one is un-excluded (agreed behaviour). */
    fun seekToChapter(index: Int) {
        val ch = currentChapters().getOrNull(index) ?: return
        val ex = currentExclusions()
        if (ex != null && ex.isExcluded(ch)) {
            ex.unexclude(ch.startMs)
            persistExclusions()
            BgLog.i(TAG, "chapter #$index '${ch.title}' chosen in list -> exclusion removed")
        }
        BgLog.i(TAG, "seek to chapter #$index '${ch.title}' at ${ch.startMs}ms")
        exo.seekTo(ch.startMs)
    }

    fun nextChapter(source: String) {
        val chapters = chaptersForNavigation()
        val pos = exo.currentPosition
        val ex = currentExclusions()
        if (ex != null && ex.isEnabled && chapters.isNotEmpty()) {
            // Exclusion mode: the chapter being skipped is remembered for this file.
            val idx = Chapter.indexAt(chapters, pos + ChapterNavigator.TOLERANCE_MS)
            if (ex.recordSkip(chapters, idx)) persistExclusions()
        }
        val a = ChapterNavigator.next(chapters, pos, exo.hasNextMediaItem(), ex?.activeExcludedStarts() ?: emptySet())
        BgLog.i(TAG, "next chapter [$source] -> $a")
        apply(a)
    }

    fun previousChapter(source: String) {
        val chapters = chaptersForNavigation()
        val ex = currentExclusions()
        val a = ChapterNavigator.previous(chapters, exo.currentPosition, exo.hasPreviousMediaItem(),
            ex?.activeExcludedStarts() ?: emptySet())
        BgLog.i(TAG, "previous chapter [$source] -> $a")
        apply(a)
    }

    // ------------------------------------------------------------------ chapter exclusions (per file)

    class ExclusionInfo(val title: String, val enabled: Boolean, val excludedCount: Int, val chapterCount: Int)

    /** null while no file is open or its chapters/key are not loaded yet. */
    fun exclusionInfo(): ExclusionInfo? {
        val item = exo.currentMediaItem ?: return null
        val chapters = chapterCache[item.mediaId] ?: return null
        val ex = currentExclusions() ?: return null
        return ExclusionInfo(item.mediaMetadata.title?.toString() ?: "", ex.isEnabled, ex.countIn(chapters), chapters.size)
    }

    fun isChapterExcluded(index: Int): Boolean {
        val ch = currentChapters().getOrNull(index) ?: return false
        return currentExclusions()?.isExcluded(ch) ?: false
    }

    fun setExclusionsEnabled(on: Boolean) {
        val ex = currentExclusions() ?: return
        ex.setEnabled(on)
        persistExclusions()
        BgLog.i(TAG, "chapter exclusion mode ${if (on) "ON" else "OFF"} for '${currentFileKey()}'")
    }

    /** @return how many exclusions were removed for the current file. */
    fun resetExclusions(): Int {
        val ex = currentExclusions() ?: return 0
        val n = ex.clear()
        persistExclusions()
        BgLog.i(TAG, "exclusions reset for '${currentFileKey()}': $n removed")
        return n
    }

    private fun currentFileKey(): String? = exo.currentMediaItem?.mediaId?.let { fileKeys[it] }

    private fun currentExclusions(): ChapterExclusions? {
        val key = currentFileKey() ?: return null
        return exclusionsByFile.getOrPut(key) { ExclusionStore.load(key) }
    }

    private fun persistExclusions() {
        val key = currentFileKey() ?: return
        exclusionsByFile[key]?.let { ExclusionStore.save(key, it) }
    }

    /** While playing: leave an excluded chapter as soon as playback enters it. */
    private val autoSkipCheck = object : Runnable {
        override fun run() {
            main.postDelayed(this, 250)
            val ex = currentExclusions() ?: return
            if (!ex.isEnabled || ex.excludedStarts().isEmpty()) return
            val chapters = exo.currentMediaItem?.mediaId?.let { chapterCache[it] } ?: return
            val a = ChapterNavigator.autoSkip(chapters, exo.currentPosition, ex.excludedStarts(),
                exo.repeatMode == Player.REPEAT_MODE_ONE, exo.hasNextMediaItem()) ?: return
            BgLog.i(TAG, "auto skip -> $a")
            apply(a)
        }
    }

    /** Identifies a file by name + size, so it is recognised however it was opened. */
    private fun fileKeyFor(uri: Uri, fallbackName: String): String {
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val name = c.getString(0) ?: fallbackName
                    val size = if (c.isNull(1)) -1L else c.getLong(1)
                    if (size > 0) return "$name|$size"
                }
            }
        } catch (t: Throwable) {
            BgLog.w(TAG, "no name/size for $uri, exclusions keyed by uri", t)
        }
        return "uri:$uri"
    }

    fun togglePlayPause(source: String) {
        BgLog.i(TAG, "play/pause [$source], playing=${exo.isPlaying} state=${stateName(exo.playbackState)}")
        if (exo.isPlaying) {
            exo.pause()
        } else {
            if (exo.playbackState == Player.STATE_IDLE) exo.prepare()
            if (exo.playbackState == Player.STATE_ENDED) exo.seekToDefaultPosition()
            exo.play()
        }
    }

    /**
     * Raw media key from the session or from the activity (when it has focus).
     * @return true if consumed.
     */
    fun handleMediaKey(ev: KeyEvent, source: String): Boolean {
        BgLog.v(TAG, "key [$source] ${KeyEvent.keyCodeToString(ev.keyCode)} " +
                "action=${if (ev.action == KeyEvent.ACTION_DOWN) "DOWN" else if (ev.action == KeyEvent.ACTION_UP) "UP" else ev.action} " +
                "repeat=${ev.repeatCount} flags=0x${Integer.toHexString(ev.flags)} " +
                "downTime=${ev.downTime} eventTime=${ev.eventTime}")
        when (ev.keyCode) {
            KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                when (ev.action) {
                    KeyEvent.ACTION_DOWN ->
                        detector.onKeyDown(ev.repeatCount, (ev.flags and KeyEvent.FLAG_LONG_PRESS) != 0)
                    KeyEvent.ACTION_UP ->
                        if ((ev.flags and KeyEvent.FLAG_CANCELED) != 0) {
                            BgLog.d(TAG, "UP with FLAG_CANCELED (system took the press) -> reset")
                            detector.reset()
                        } else {
                            detector.onKeyUp()
                        }
                }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_NEXT -> {
                if (ev.action == KeyEvent.ACTION_DOWN && ev.repeatCount == 0) nextChapter("$source:NEXT")
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                if (ev.action == KeyEvent.ACTION_DOWN && ev.repeatCount == 0) previousChapter("$source:PREV")
                return true
            }
        }
        return false
    }

    // ------------------------------------------------------------------ internals

    // ------------------------------------------------------------------ foreground + persistence

    private fun updateForegroundPolicy(why: String) {
        val active = exo.playWhenReady &&
                (exo.playbackState == Player.STATE_READY || exo.playbackState == Player.STATE_BUFFERING)
        BgLog.v(TAG, "foreground policy update [$why] active=$active items=${exo.mediaItemCount}")
        foregroundPolicy.update(active, exo.mediaItemCount > 0)
    }

    private val periodicSave = object : Runnable {
        override fun run() {
            saveSnapshot("periodic")
            main.postDelayed(this, SAVE_INTERVAL_MS)
        }
    }

    private fun currentSnapshot(): PlaybackSnapshot? {
        if (exo.mediaItemCount == 0) return null
        val items = (0 until exo.mediaItemCount).map { i ->
            val mi = exo.getMediaItemAt(i)
            val uri = mi.localConfiguration?.uri?.toString() ?: mi.mediaId
            PlaybackSnapshot.Item(uri, mi.mediaMetadata.title?.toString())
        }
        return PlaybackSnapshot(items, exo.currentMediaItemIndex, exo.currentPosition.coerceAtLeast(0), System.currentTimeMillis())
    }

    private fun saveSnapshot(why: String) {
        val snap = currentSnapshot() ?: return
        Prefs.playbackSnapshot = snap.encode()
        // Periodic saves are not logged (every 2 s would flood the log); all others are.
        if (why != "periodic") BgLog.i(TAG, "saved $snap [$why]")
    }

    private fun loadSnapshot(): PlaybackSnapshot? = PlaybackSnapshot.decode(Prefs.playbackSnapshot)

    private fun snapshotItems(snap: PlaybackSnapshot): List<MediaItem> = snap.items.map { it ->
        val uri = Uri.parse(it.uri)
        MediaItem.Builder()
            .setMediaId(it.uri)
            .setUri(uri)
            .setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(uri).build())
            .setMediaMetadata(
                androidx.media3.common.MediaMetadata.Builder()
                    .setTitle(it.title).setDisplayTitle(it.title).build()
            )
            .build()
    }

    /** After the process was killed: put the last playlist back, paused at the saved position. */
    private fun restoreSnapshot() {
        if (exo.mediaItemCount > 0) return
        val snap = loadSnapshot()
        if (snap == null) {
            BgLog.i(TAG, "restore: nothing saved")
            return
        }
        BgLog.i(TAG, "restore $snap '${snap.items[snap.index].title}' (saved ${(System.currentTimeMillis() - snap.savedAtMs) / 1000}s ago)")
        exo.setMediaItems(snapshotItems(snap), snap.index, snap.positionMs)
        exo.playWhenReady = false
        exo.prepare()
    }

    private fun chaptersForNavigation(): List<Chapter> {
        val id = exo.currentMediaItem?.mediaId
        val ch = id?.let { chapterCache[it] }
        if (id != null && ch == null) BgLog.w(TAG, "chapters for current item not loaded yet")
        return ch ?: emptyList()
    }

    private fun apply(a: ChapterNavigator.Action) {
        when (a.kind) {
            ChapterNavigator.Kind.SEEK -> exo.seekTo(a.positionMs)
            ChapterNavigator.Kind.NEXT_ITEM -> exo.seekToNextMediaItem()
            ChapterNavigator.Kind.PREVIOUS_ITEM -> exo.seekToPreviousMediaItem()
            ChapterNavigator.Kind.END ->
                if (exo.duration != C.TIME_UNSET) exo.seekTo(exo.duration) else exo.pause()
            null -> {}
        }
    }

    private fun loadChapters(item: MediaItem?) {
        item ?: return
        val id = item.mediaId
        if (chapterCache.containsKey(id)) {
            BgLog.d(TAG, "chapters already known for $id: ${chapterCache[id]?.size}")
            return
        }
        val uri = item.localConfiguration?.uri ?: Uri.parse(id)
        val name = item.mediaMetadata.title?.toString() ?: uri.lastPathSegment ?: id
        BgLog.d(TAG, "loading chapters for '$name' ($uri)")
        io.execute {
            val result = try {
                contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                    FileInputStream(pfd.fileDescriptor).use { input ->
                        ChapterReader.read(RandomAccessSource.OfChannel(input.channel), name)
                    }
                } ?: emptyList()
            } catch (t: Throwable) {
                BgLog.e(TAG, "cannot open '$name' for chapters", t)
                emptyList()
            }
            val key = fileKeyFor(uri, name)
            BgLog.d(TAG, "file key for '$name': $key")
            main.post {
                chapterCache[id] = result
                fileKeys[id] = key
            }
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            BgLog.i(TAG, "item -> '${mediaItem?.mediaMetadata?.title}' index=${exo.currentMediaItemIndex}/" +
                    "${exo.mediaItemCount} reason=${transitionName(reason)}")
            loadChapters(mediaItem)
            updateForegroundPolicy("item transition")
            saveSnapshot("item transition")
        }

        override fun onPlaybackStateChanged(state: Int) {
            BgLog.i(TAG, "state ${stateName(state)} pos=${exo.currentPosition}")
            updateForegroundPolicy("state ${stateName(state)}")
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            BgLog.i(TAG, "isPlaying=$isPlaying")
            main.removeCallbacks(periodicSave)
            main.removeCallbacks(autoSkipCheck)
            if (isPlaying) {
                main.postDelayed(periodicSave, SAVE_INTERVAL_MS)
                main.post(autoSkipCheck)
            } else {
                saveSnapshot("not playing")
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            BgLog.i(TAG, "playWhenReady=$playWhenReady reason=${pwrReasonName(reason)}")
            updateForegroundPolicy("playWhenReady=$playWhenReady")
        }

        override fun onPlaybackSuppressionReasonChanged(reason: Int) {
            BgLog.i(TAG, "suppression reason=$reason")
        }

        override fun onRepeatModeChanged(repeatMode: Int) {
            BgLog.i(TAG, "repeat mode -> ${repeatName(repeatMode)}")
            Prefs.loop = repeatMode == Player.REPEAT_MODE_ONE
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int
        ) {
            BgLog.v(TAG, "discontinuity reason=$reason ${oldPosition.positionMs}ms -> ${newPosition.positionMs}ms " +
                    "(item ${oldPosition.mediaItemIndex} -> ${newPosition.mediaItemIndex})")
            if (reason == Player.DISCONTINUITY_REASON_SEEK) saveSnapshot("seek")
        }

        override fun onTracksChanged(tracks: Tracks) {
            val desc = tracks.groups.joinToString { g ->
                "${trackTypeName(g.type)}${if (g.isSelected) "*" else ""}"
            }
            BgLog.d(TAG, "tracks: $desc")
        }

        override fun onPlayerError(error: PlaybackException) {
            BgLog.e(TAG, "player error ${error.errorCodeName}", error)
        }
    }

    private val sessionCallback = object : MediaSession.Callback {
        override fun onConnect(
            session: MediaSession, controller: MediaSession.ControllerInfo
        ): MediaSession.ConnectionResult {
            BgLog.d(TAG, "controller connected: ${controller.packageName} uid=${controller.uid}")
            return super.onConnect(session, controller)
        }

        /**
         * Headset "play" after the process was killed: the system wakes the app through
         * MediaButtonReceiver and Media3 asks what to play.
         */
        override fun onPlaybackResumption(
            mediaSession: MediaSession, controller: MediaSession.ControllerInfo
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val snap = currentSnapshot() ?: loadSnapshot()
            BgLog.i(TAG, "playback resumption requested by ${controller.packageName}: $snap")
            if (snap == null) return Futures.immediateFailedFuture(UnsupportedOperationException("nothing to resume"))
            return Futures.immediateFuture(
                MediaSession.MediaItemsWithStartPosition(snapshotItems(snap), snap.index, snap.positionMs)
            )
        }

        override fun onDisconnected(session: MediaSession, controller: MediaSession.ControllerInfo) {
            BgLog.d(TAG, "controller disconnected: ${controller.packageName}")
        }

        /** MediaItems sent by a controller lose their URI; restore it from requestMetadata / mediaId. */
        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>
        ): ListenableFuture<MutableList<MediaItem>> {
            val resolved = mediaItems.map { item ->
                val uri = item.requestMetadata.mediaUri ?: Uri.parse(item.mediaId)
                item.buildUpon().setUri(uri).build()
            }.toMutableList()
            BgLog.i(TAG, "add ${resolved.size} item(s) from ${controller.packageName}")
            return Futures.immediateFuture(resolved)
        }

        override fun onMediaButtonEvent(
            session: MediaSession, controllerInfo: MediaSession.ControllerInfo, intent: Intent
        ): Boolean {
            val ev = keyEventFrom(intent)
            if (ev == null) {
                BgLog.w(TAG, "media button intent without KeyEvent: $intent")
                return false
            }
            return handleMediaKey(ev, "session:${controllerInfo.packageName}")
        }
    }

    @Suppress("DEPRECATION")
    private fun keyEventFrom(intent: Intent): KeyEvent? =
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
        else intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)

    /**
     * Notification / Bluetooth "next"/"previous" commands arrive as seekToNext/seekToPrevious:
     * they are mapped to chapter navigation.
     */
    private inner class ChapterPlayer(player: ExoPlayer) : ForwardingPlayer(player) {
        override fun seekToNext() = nextChapter("command:seekToNext")
        override fun seekToPrevious() = previousChapter("command:seekToPrevious")
    }
}

/** Same-process access from the activity to the running service. */
object PlayerHub {
    @Volatile var service: PlaybackService? = null
}

internal fun stateName(s: Int) = when (s) {
    Player.STATE_IDLE -> "IDLE"
    Player.STATE_BUFFERING -> "BUFFERING"
    Player.STATE_READY -> "READY"
    Player.STATE_ENDED -> "ENDED"
    else -> "?$s"
}

internal fun repeatName(m: Int) = when (m) {
    Player.REPEAT_MODE_OFF -> "OFF"
    Player.REPEAT_MODE_ONE -> "ONE"
    Player.REPEAT_MODE_ALL -> "ALL"
    else -> "?$m"
}

private fun transitionName(r: Int) = when (r) {
    Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT -> "REPEAT"
    Player.MEDIA_ITEM_TRANSITION_REASON_AUTO -> "AUTO"
    Player.MEDIA_ITEM_TRANSITION_REASON_SEEK -> "SEEK"
    Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED -> "PLAYLIST_CHANGED"
    else -> "?$r"
}

private fun pwrReasonName(r: Int) = when (r) {
    Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST -> "USER"
    Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS -> "AUDIO_FOCUS_LOSS"
    Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY -> "HEADPHONES_UNPLUGGED"
    Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE -> "REMOTE"
    Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM -> "END_OF_ITEM"
    else -> "?$r"
}

private fun trackTypeName(t: Int) = when (t) {
    C.TRACK_TYPE_VIDEO -> "video"
    C.TRACK_TYPE_AUDIO -> "audio"
    C.TRACK_TYPE_TEXT -> "text"
    C.TRACK_TYPE_METADATA -> "metadata"
    else -> "type$t"
}
