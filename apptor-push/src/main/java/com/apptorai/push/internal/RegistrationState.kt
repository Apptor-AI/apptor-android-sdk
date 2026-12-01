package com.apptorai.push.internal

import org.json.JSONObject

/**
 * Everything a register carries besides the installation id and `seq`. The
 * SDK re-registers when this differs from what it last sent.
 *
 * `tokenType` is `fcm_token` (an FCM registration token) or `fid` (a Firebase
 * installation id, when only that is available).
 */
internal data class RegistrationState(
    val token: String?,
    val tokenType: String?,
    val customerId: String?,
    val pushConsent: Boolean,
    val osPushAllowed: Boolean,
    val appVersion: String,
    val sdkVersion: String,
    val osVersion: String,
    val locale: String,
    val timezone: String,
) {
    fun toJson(): JSONObject = JSONObject()
        .putOpt("token", token)
        .putOpt("tokenType", tokenType)
        .putOpt("customerId", customerId)
        .put("pushConsent", pushConsent)
        .put("osPushAllowed", osPushAllowed)
        .put("appVersion", appVersion)
        .put("sdkVersion", sdkVersion)
        .put("osVersion", osVersion)
        .put("locale", locale)
        .put("timezone", timezone)

    companion object {
        /** Throws `JSONException` when a required field is missing. */
        fun fromJson(json: JSONObject) = RegistrationState(
            token = json.optStringOrNull("token"),
            tokenType = json.optStringOrNull("tokenType"),
            customerId = json.optStringOrNull("customerId"),
            pushConsent = json.getBoolean("pushConsent"),
            osPushAllowed = json.getBoolean("osPushAllowed"),
            appVersion = json.getString("appVersion"),
            sdkVersion = json.getString("sdkVersion"),
            osVersion = json.getString("osVersion"),
            locale = json.getString("locale"),
            timezone = json.getString("timezone"),
        )
    }
}

/** True when there is no last state, or any field differs from it. */
internal fun RegistrationState.differsFrom(last: RegistrationState?): Boolean = this != last

internal fun JSONObject.optStringOrNull(name: String): String? =
    if (has(name) && !isNull(name)) getString(name) else null

/** SHA-256 (hex) of the app key and base URL: stored instead of the key. */
internal fun registrationTarget(appKey: String, baseUrl: String): String =
    java.security.MessageDigest.getInstance("SHA-256")
        .digest("$appKey\n$baseUrl".toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
