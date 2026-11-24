package com.apptorai.push.internal

import org.json.JSONException
import org.json.JSONObject
import java.util.UUID

/**
 * The `apptor` data field of an Apptor push (messaging-service
 * `buildPushPayload`): a JSON string `{ v, sid, did, title, body, image?,
 * link?, data? }`. It carries no channel: that comes from `ApptorOptions`.
 */
internal data class PushPayload(
    val sendId: String,
    val deliveryId: String,
    val title: String,
    val body: String,
    val image: String?,
    val link: String?,
    /** The string values of `data`; anything else is left out. */
    val data: Map<String, String>,
) {
    /** The delivery id as the events API takes it; null when it is not a UUID (then nothing is reported). */
    val deliveryUUID: UUID? get() = deliveryUuidOf(deliveryId)

    companion object {
        const val KEY = "apptor"
        const val VERSION = 1

        /** Null unless `data["apptor"]` is a version-1 payload with non-empty `sid`, `did`, `title` and `body`. */
        fun parse(data: Map<String, String>): PushPayload? = parseJson(data[KEY])

        fun parseJson(raw: String?): PushPayload? {
            if (raw.isNullOrEmpty()) return null
            val json = try {
                JSONObject(raw)
            } catch (e: JSONException) {
                return null
            }
            val v = json.opt("v") as? Number ?: return null // a JSON `true` is a Boolean, not a Number
            if (v.toDouble() != VERSION.toDouble()) return null
            return PushPayload(
                sendId = json.requiredString("sid") ?: return null,
                deliveryId = json.requiredString("did") ?: return null,
                title = json.requiredString("title") ?: return null,
                body = json.requiredString("body") ?: return null,
                image = json.requiredString("image"),
                link = json.requiredString("link"),
                data = json.optJSONObject("data")?.let { obj ->
                    obj.keys().asSequence().mapNotNull { key -> (obj.opt(key) as? String)?.let { key to it } }.toMap()
                } ?: emptyMap(),
            )
        }

        fun deliveryUuidOf(deliveryId: String?): UUID? {
            if (deliveryId == null) return null
            return try {
                UUID.fromString(deliveryId).takeIf { it.toString().equals(deliveryId, ignoreCase = true) }
            } catch (e: IllegalArgumentException) {
                null
            }
        }

        /** A non-empty string value, or null. */
        private fun JSONObject.requiredString(key: String): String? = (opt(key) as? String)?.takeIf { it.isNotEmpty() }
    }
}
