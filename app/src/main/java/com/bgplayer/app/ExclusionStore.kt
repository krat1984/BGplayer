package com.bgplayer.app

import android.content.Context
import android.content.SharedPreferences
import com.bgplayer.core.BgLog
import com.bgplayer.core.ChapterExclusions

/**
 * Per-file "Исключение глав" settings, kept between launches.
 * Key = file name + size (same file found via "Папка" or "Файл"); value = ChapterExclusions.encode()
 * (versioned: entries of another version are ignored).
 */
object ExclusionStore {

    private const val TAG = "ExclusionStore"
    private lateinit var sp: SharedPreferences

    fun init(context: Context) {
        sp = context.getSharedPreferences("chapter_exclusions", Context.MODE_PRIVATE)
        BgLog.d(TAG, "files with exclusion settings: ${sp.all.size}")
    }

    fun load(fileKey: String): ChapterExclusions {
        val e = ChapterExclusions.decode(sp.getString(fileKey, null)) ?: ChapterExclusions.empty()
        BgLog.d(TAG, "load '$fileKey' -> $e")
        return e
    }

    fun save(fileKey: String, e: ChapterExclusions) {
        sp.edit().putString(fileKey, e.encode()).apply()
        BgLog.d(TAG, "save '$fileKey' -> $e")
    }
}
