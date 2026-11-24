package com.apptorai.push.internal

import android.content.Context
import android.util.Log
import com.apptorai.push.LogLevel

/**
 * Every line the SDK writes to Logcat goes through here, so [LogLevel.NONE]
 * silences all of it. Never pass it a push token, identity token or app key.
 *
 * Before `Apptor.initialize` in a process (a cold WorkManager flush, or a
 * push FCM started the process for) the level is WARN, or, once
 * [adoptSavedLevel] has run, the level the last `initialize` saved.
 */
internal object ApptorLog {
    const val TAG = "ApptorPush"

    @Volatile
    private var current: LogLevel = LogLevel.WARN

    /** `initialize` set [level] in this process: a saved level never overrides it. */
    @Volatile
    private var configured = false

    /** Set by `initialize`. */
    var level: LogLevel
        get() = current
        set(value) = synchronized(this) {
            current = value
            configured = true
        }

    fun debug(message: String) { if (enabled(LogLevel.DEBUG)) Log.d(TAG, message) }
    fun info(message: String) { if (enabled(LogLevel.INFO)) Log.i(TAG, message) }
    fun warn(message: String, error: Throwable? = null) { if (enabled(LogLevel.WARN)) Log.w(TAG, message, error) }
    fun error(message: String, error: Throwable? = null) { if (enabled(LogLevel.ERROR)) Log.e(TAG, message, error) }

    /**
     * In a process where `initialize` has not run, uses the level the last
     * `initialize` saved (WARN when none was saved). A small file read: call
     * it off the main thread where possible.
     */
    fun adoptSavedLevel(context: Context) {
        if (configured) return
        val saved = try {
            ReceiveConfig.load(context).logLevel
        } catch (e: Exception) {
            null
        } ?: return
        synchronized(this) { if (!configured) current = saved }
    }

    /** Tests only: back to the state of a fresh process. */
    fun resetForTesting() {
        synchronized(this) {
            current = LogLevel.WARN
            configured = false
        }
    }

    private fun enabled(at: LogLevel) = level != LogLevel.NONE && at.ordinal >= level.ordinal
}
