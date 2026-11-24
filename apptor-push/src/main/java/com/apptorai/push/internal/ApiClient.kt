package com.apptorai.push.internal

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

internal sealed class ApiResult {
    /** 2xx. [body] is the parsed answer, or null when it was empty or not a JSON object. */
    data class Ok(val body: JSONObject?) : ApiResult() {
        // JSONObject has identity equality; compare by content so results are testable.
        override fun equals(other: Any?) = other is Ok && other.body?.toString() == body?.toString()
        override fun hashCode() = body?.toString().hashCode()
    }

    /** Network error, 429, 5xx (or a 1xx/3xx): keep the request and retry later. */
    data object Retry : ApiResult()

    /** Any other 4xx (400, 401, 413, ...): the request can never succeed, drop it. */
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
            result(status, text)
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

        fun result(status: Int, body: String?): ApiResult = when (status) {
            in 200..299 -> ApiResult.Ok(parse(body))
            429 -> ApiResult.Retry
            in 400..499 -> ApiResult.Drop
            else -> ApiResult.Retry
        }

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
