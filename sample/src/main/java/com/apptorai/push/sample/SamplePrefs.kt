package com.apptorai.push.sample

import android.content.Context

/** What the sample screen remembers, so `Application.onCreate` can initialize on a cold start. */
class SamplePrefs(context: Context) {
    private val prefs = context.getSharedPreferences("apptor_sample", Context.MODE_PRIVATE)

    var appKey: String
        get() = prefs.getString("appKey", "") ?: ""
        set(value) = prefs.edit().putString("appKey", value).apply()

    var baseUrl: String
        get() = prefs.getString("baseUrl", "") ?: ""
        set(value) = prefs.edit().putString("baseUrl", value).apply()

    var customerId: String
        get() = prefs.getString("customerId", "") ?: ""
        set(value) = prefs.edit().putString("customerId", value).apply()

    var consent: Boolean
        get() = prefs.getBoolean("consent", false)
        set(value) = prefs.edit().putBoolean("consent", value).apply()

    /** The OneSignal app id (optional; the second provider is skipped without it). */
    var oneSignalAppId: String
        get() = prefs.getString("oneSignalAppId", "") ?: ""
        set(value) = prefs.edit().putString("oneSignalAppId", value).apply()
}
