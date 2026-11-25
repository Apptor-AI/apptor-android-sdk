package com.apptorai.push.internal

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

internal sealed class ApiResult {
    /** 2xx. [body] is the parsed answer, or null when it was empty or not a JSON object. */
    data class Ok(val body: JSONObject?) : ApiResult() {
        // JSONObject has identity equality; compare by content so results are testable.
        override fun equals(other: Any?) = other is Ok && other.body?.toString() == body?.toString()
        override fun hashCode() = body?.toString().hashCode()
    }

    /** Network error or any non-2xx status other than 400, 401 and 413: keep the request and retry later. */
    data object Retry : ApiResult()

    /**
     * 429 or 503 with a usable `Retry-After`: keep the request and send
     * nothing for [seconds] (1 to [ApiClient.MAX_RETRY_AFTER_SECONDS]).
     */
    data class RetryAfter(val seconds: Long) : ApiResult()

    /** 400, 401 or 413: the request can never succeed, drop it. */
    data object Drop : ApiResult()
}

/** What the request queue sends through: [ApiClient] in the app, a fake in tests. */
internal fun interface RequestSender {
    fun post(path: String, body: JSONObject, identity: String?): ApiResult
}

/**
 * Posts JSON to the public push API with [HttpURLConnection]. [baseUrl]
 * already ends in the `push/v1` prefix; `path` is relative to it.
 *
 * Headers: `X-Apptor-App-Key`, `Content-Type: application/json`, and
 * `X-Apptor-Identity` when an identity is given. Never `Authorization`.
 * Blocking: call it off the main thread.
 */
internal class ApiClient(baseUrl: String, private val appKey: String) : RequestSender {
    private val base = baseUrl.trimEnd('/')

    override fun post(path: String, body: JSONObject, identity: String?): ApiResult {
        val connection = try {
            URL("$base/${path.trimStart('/')}").openConnection() as HttpURLConnection
        } catch (e: IOException) {
            return ApiResult.Retry
        }
        return try {
            val bytes = body.toString().toByteArray(Charsets.UTF_8)
            connection.requestMethod = "POST"
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.useCaches = false
            connection.instanceFollowRedirects = false
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty(APP_KEY_HEADER, appKey)
            if (!identity.isNullOrEmpty()) connection.setRequestProperty(IDENTITY_HEADER, identity)
            connection.outputStream.use { it.write(bytes) }
            val status = connection.responseCode
            val text = if (status in 200..299) {
                connection.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            } else {
                connection.errorStream?.close()
                null
            }
            result(status, text, connection.getHeaderField(RETRY_AFTER_HEADER))
        } catch (e: IOException) {
            ApiResult.Retry
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        const val TIMEOUT_MS = 15_000
        const val APP_KEY_HEADER = "X-Apptor-App-Key"
        const val IDENTITY_HEADER = "X-Apptor-Identity"

        const val RETRY_AFTER_HEADER = "Retry-After"

        /** A longer `Retry-After` (or a clock far off) never holds the queue for more than an hour. */
        const val MAX_RETRY_AFTER_SECONDS = 3_600L

        /**
         * 429 (the gateway's per app key and IP rate limit) and 503 with a
         * usable `Retry-After` wait it out; without one they are a plain
         * Retry, so the queue's own backoff applies. Neither is ever dropped.
         */
        fun result(status: Int, body: String?, retryAfter: String? = null, nowMillis: Long = System.currentTimeMillis()): ApiResult =
            when (status) {
                in 200..299 -> ApiResult.Ok(parse(body))
                400, 401, 413 -> ApiResult.Drop
                429, 503 -> retryAfterSeconds(retryAfter, nowMillis)?.let { ApiResult.RetryAfter(it) } ?: ApiResult.Retry
                else -> ApiResult.Retry
            }

        /**
         * `Retry-After` as whole seconds from now, capped at
         * [MAX_RETRY_AFTER_SECONDS]: delay-seconds or an HTTP-date. Null when
         * absent, unreadable, or not in the future.
         */
        fun retryAfterSeconds(header: String?, nowMillis: Long): Long? {
            val value = header?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val seconds = if (value.all { it in '0'..'9' }) {
                value.toLongOrNull() ?: MAX_RETRY_AFTER_SECONDS // too many digits: the cap
            } else {
                val date = try {
                    httpDate().parse(value)
                } catch (e: ParseException) {
                    null
                } ?: return null
                val millis = date.time - nowMillis
                (millis + 999) / 1000 // round up: never retry before the date
            }
            return seconds.takeIf { it > 0 }?.coerceAtMost(MAX_RETRY_AFTER_SECONDS)
        }

        private fun httpDate() = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("GMT") }

        private fun parse(body: String?): JSONObject? {
            if (body.isNullOrBlank()) return null
            return try {
                JSONObject(body)
            } catch (e: JSONException) {
                null
            }
        }
    }
}
