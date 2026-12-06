package com.bgplayer.core;

/**
 * Decides whether the playback service must stay in the foreground.
 *
 * Media3 by default leaves the foreground as soon as playback pauses; with the screen off Android
 * then freezes or kills the process within about a minute and headset buttons stop working.
 * Policy:
 *   - playing (active)                     -> foreground
 *   - paused with media loaded             -> foreground for pauseTimeoutMs after the pause, then not
 *   - no media                             -> not
 * Repeated "paused" updates do not restart the timeout; becoming active again resets it.
 */
public final class ForegroundPolicy {

    private static final String TAG = "FgPolicy";

    public interface Listener {
        void onKeepForegroundChanged(boolean keep, String reason);
    }

    public static final long DEFAULT_PAUSE_TIMEOUT_MS = 15 * 60_000L;

    private final Scheduler scheduler;
    private final Listener listener;
    private final long pauseTimeoutMs;

    private boolean keep;
    /** True between the start of a pause and the end of its timeout. */
    private boolean pauseTimerRunning;
    /** True after the timeout of the current pause expired (until playback becomes active again). */
    private boolean pauseExpired;
    private Scheduler.Task task;

    public ForegroundPolicy(Scheduler scheduler, Listener listener, long pauseTimeoutMs) {
        this.scheduler = scheduler;
        this.listener = listener;
        this.pauseTimeoutMs = pauseTimeoutMs;
    }

    public void update(boolean active, boolean hasMedia) {
        BgLog.v(TAG, "update active=" + active + " hasMedia=" + hasMedia + " keep=" + keep
                + " timer=" + pauseTimerRunning + " expired=" + pauseExpired);
        if (!hasMedia) {
            cancelTimer();
            pauseExpired = false;
            set(false, "no media");
            return;
        }
        if (active) {
            cancelTimer();
            pauseExpired = false;
            set(true, "playing");
            return;
        }
        // Paused with media.
        if (pauseExpired) {
            set(false, "pause timeout already expired");
            return;
        }
        if (!pauseTimerRunning) {
            pauseTimerRunning = true;
            BgLog.i(TAG, "paused: keep foreground for " + (pauseTimeoutMs / 1000) + "s");
            task = scheduler.schedule(this::onPauseTimeout, pauseTimeoutMs);
        }
        set(true, "paused, waiting up to " + (pauseTimeoutMs / 1000) + "s");
    }

    public boolean keepForeground() {
        return keep;
    }

    public void release() {
        cancelTimer();
    }

    private void onPauseTimeout() {
        task = null;
        pauseTimerRunning = false;
        pauseExpired = true;
        set(false, "paused longer than " + (pauseTimeoutMs / 1000) + "s");
    }

    private void cancelTimer() {
        if (task != null) {
            task.cancel();
            task = null;
        }
        pauseTimerRunning = false;
    }

    private void set(boolean k, String reason) {
        if (k == keep) return;
        keep = k;
        BgLog.i(TAG, "keepForeground=" + k + " (" + reason + ")");
        listener.onKeepForegroundChanged(k, reason);
    }
}
