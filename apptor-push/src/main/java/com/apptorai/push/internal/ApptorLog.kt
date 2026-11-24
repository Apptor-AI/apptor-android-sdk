package com.apptorai.push.internal

import android.util.Log
import com.apptorai.push.LogLevel

/** Logcat output at or above [level]. Never pass it a push token or identity token. */
internal object ApptorLog {
    const val TAG = "ApptorPush"

    @Volatile
    var level: LogLevel = LogLevel.WARN

    fun debug(message: String) { if (enabled(LogLevel.DEBUG)) Log.d(TAG, message) }
    fun info(message: String) { if (enabled(LogLevel.INFO)) Log.i(TAG, message) }
    fun warn(message: String) { if (enabled(LogLevel.WARN)) Log.w(TAG, message) }
    fun error(message: String, error: Throwable? = null) { if (enabled(LogLevel.ERROR)) Log.e(TAG, message, error) }

    private fun enabled(at: LogLevel) = level != LogLevel.NONE && at.ordinal >= level.ordinal
}
