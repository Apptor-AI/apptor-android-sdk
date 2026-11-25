package com.apptorai.push.internal

import android.content.Context
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/** One request waiting to be sent. */
internal sealed class QueuedRequest {
    /** [isResync]: sent again after a seq mismatch; its own mismatch is not resent (at most once). */
    data class Register(
        val installationId: UUID,
        val seq: Long,
        val state: RegistrationState,
        val isResync: Boolean = false,
    ) : QueuedRequest()

    data class Logout(val installationId: UUID, val seq: Long, val isResync: Boolean = false) : QueuedRequest()

    /** A receipt or tap. [type] is `received`, `opened` or `dismissed`; [atMillis] is the phone's clock. */
    data class Event(
        val installationId: UUID,
        val type: String,
        val deliveryId: UUID,
        val atMillis: Long,
    ) : QueuedRequest()
}

internal data class FlushResult(
    val sent: Int = 0,
    val dropped: Int = 0,
    /** A request answered Retry (or the flush was stopped); it and everything after it are still queued. */
    val retryLater: Boolean = false,
    /**
     * Set while a `Retry-After` wait is running: how long until the queue
     * sends again. A retry before then sends nothing.
     */
    val retryAfterMillis: Long? = null,
    /** The answer body (`{ identity, seq }`) of the last register that went through. */
    val registerAnswer: JSONObject? = null,
    /** Device writes were kept back unsent (`holdDeviceWrites`); the next flush of a started SDK sends them. */
    val heldDeviceWrites: Boolean = false,
)

/**
 * The offline queue of device writes and events, persisted as JSON in
 * `noBackupFilesDir/apptor-queue.json` so nothing is lost when the app is
 * killed or offline.
 *
 * - A register replaces every queued register of the same installation, so
 *   only the newest (highest `seq`) is kept; one with a seq not above a queued
 *   device write of its installation is refused. A logout likewise replaces
 *   older device writes of its installation. The backend orders writes by
 *   `seq` and ignores stale ones, so sending them would only waste requests.
 * - Events are kept in order, at most [MAX_EVENTS]; the oldest are dropped
 *   first. They go out in batches of at most [EVENTS_PER_REQUEST].
 * - A flush sends device writes (by `seq`), then events. Ok and Drop remove
 *   the request; Retry stops the flush and keeps the rest.
 * - A RetryAfter (the gateway's 429 rate limit, or a 503) is a Retry that
 *   also stores a not-before time (in shared preferences, so a new process
 *   honours it too): until then a flush sends nothing and answers
 *   `retryLater`, so the worker's backoff carries on. The wait is capped at
 *   [ApiClient.MAX_RETRY_AFTER_SECONDS], also when the clock moves back.
 *
 * Every file read-modify-write happens under one process-wide lock, and only
 * one flush runs at a time; the network call itself is made outside the file
 * lock, so [enqueue] from the app thread never waits on the network.
 */
internal class RequestQueue(context: Context, private val clock: () -> Long = System::currentTimeMillis) {
    private val file = File(context.applicationContext.noBackupFilesDir, FILE_NAME)
    private val rateLimit = context.applicationContext.getSharedPreferences(RATE_LIMIT_PREFS, Context.MODE_PRIVATE)

    private data class Entry(val id: String, val request: QueuedRequest)

    /** What is queued; empty when the file cannot be read. */
    fun pending(): List<QueuedRequest> = synchronized(fileLock) {
        try {
            load().map { it.request }
        } catch (e: IOException) {
            emptyList()
        }
    }

    /**
     * Returns false when the request was not queued: a register the backend
     * would refuse whatever happens (see [registerBody]: no token, an unknown
     * token type, or a customerId over 255 characters), a device write not
     * newer than one already queued, or a storage failure. A queue file that
     * exists but cannot be read is never overwritten.
     */
    fun enqueue(request: QueuedRequest): Boolean = synchronized(fileLock) {
        if (request is QueuedRequest.Register && registerBody(request) == null) {
            ApptorLog.error("push register not queued: it needs a token (at most 4096), tokenType fcm_token|fid, and a customerId of at most 255")
            return false
        }
        val entries = try {
            load().toMutableList()
        } catch (e: IOException) {
            return false
        }
        if (!insert(entries, request)) return false
        save(entries)
    }

    /**
     * Sends what is queued, in order, until done, a Retry, or [isStopped].
     * [identity] gives the `X-Apptor-Identity` token for a register;
     * [onAnswer] is told about every device write that went through, with
     * the answer body, unless that request was replaced in the queue (by a
     * newer register or a logout) while it was in flight. A queue file that
     * cannot be read or written ends the flush with `retryLater`.
     * [onDropped] is told about every device write the server refused for
     * good (Drop), under the same not-replaced rule.
     * [holdDeviceWrites] keeps every register and logout queued and unsent
     * (events still go): a worker in a process where the SDK has not started
     * has no auth handler and no one to act on the answer.
     * Blocking: call it off the main thread.
     */
    fun flush(
        api: RequestSender,
        identity: (QueuedRequest.Register) -> String? = { null },
        onAnswer: ((QueuedRequest, JSONObject?) -> Unit)? = null,
        isStopped: () -> Boolean = { false },
        holdDeviceWrites: Boolean = false,
        onDropped: ((QueuedRequest) -> Unit)? = null,
    ): FlushResult = synchronized(flushLock) {
        try {
            flushLocked(api, identity, onAnswer, onDropped, isStopped, holdDeviceWrites)
        } catch (e: IOException) {
            ApptorLog.error("push queue file unreadable, flushing later", e)
            FlushResult(retryLater = true)
        }
    }

    private fun flushLocked(
        api: RequestSender,
        identity: (QueuedRequest.Register) -> String?,
        onAnswer: ((QueuedRequest, JSONObject?) -> Unit)?,
        onDropped: ((QueuedRequest) -> Unit)?,
        isStopped: () -> Boolean,
        holdDeviceWrites: Boolean,
    ): FlushResult {
        var sent = 0
        var dropped = 0
        var held = false
        var registerAnswer: JSONObject? = null
        var retryAfterMillis: Long? = null
        fun result(retryLater: Boolean) = FlushResult(sent, dropped, retryLater, retryAfterMillis, registerAnswer, held)
        fun rateLimited(seconds: Long): FlushResult {
            retryAfterMillis = seconds * 1000
            rateLimit.edit().putLong(KEY_NOT_BEFORE, clock() + seconds * 1000).apply()
            ApptorLog.warn("push API rate limited; sending again in $seconds s")
            return result(retryLater = true)
        }

        waitLeft()?.let {
            retryAfterMillis = it
            return result(retryLater = true)
        }

        while (true) {
            if (isStopped()) return result(retryLater = true)
            val entry = synchronized(fileLock) {
                load().filter { it.request !is QueuedRequest.Event }.minByOrNull { seqOf(it.request) }
            } ?: break
            if (holdDeviceWrites) {
                held = true
                break
            }
            val answer = when (val request = entry.request) {
                is QueuedRequest.Register -> {
                    val body = registerBody(request)
                    if (body == null) {
                        // Queued by an older build; the backend would answer 400.
                        ApiResult.Drop
                    } else {
                        api.post("devices", body, identity(request))
                    }
                }
                is QueuedRequest.Logout ->
                    api.post("devices/${request.installationId.lower()}/logout", JSONObject().put("seq", request.seq), null)
                is QueuedRequest.Event -> error("unreachable")
            }
            when (answer) {
                is ApiResult.Ok -> {
                    sent++
                    if (entry.request is QueuedRequest.Register) registerAnswer = answer.body
                }
                ApiResult.Drop -> {
                    dropped++
                    ApptorLog.error("push device write dropped by the server")
                }
                ApiResult.Retry -> return result(retryLater = true)
                is ApiResult.RetryAfter -> return rateLimited(answer.seconds)
            }
            val removed = remove(setOf(entry.id)) ?: return result(retryLater = true)
            // Removed meanwhile = replaced by a newer device write; its answer is stale.
            if (answer is ApiResult.Ok && removed > 0) onAnswer?.invoke(entry.request, answer.body)
            if (answer == ApiResult.Drop && removed > 0) onDropped?.invoke(entry.request)
        }

        while (true) {
            if (isStopped()) return result(retryLater = true)
            val batch = synchronized(fileLock) {
                load().filter { it.request is QueuedRequest.Event }.take(EVENTS_PER_REQUEST)
            }
            if (batch.isEmpty()) break
            val events = JSONArray()
            batch.forEach { events.put(eventJson(it.request as QueuedRequest.Event)) }
            when (val answer = api.post("events", JSONObject().put("events", events), null)) {
                is ApiResult.Ok -> sent += batch.size
                ApiResult.Drop -> {
                    dropped += batch.size
                    ApptorLog.error("push events dropped by the server")
                }
                ApiResult.Retry -> return result(retryLater = true)
                is ApiResult.RetryAfter -> return rateLimited(answer.seconds)
            }
            remove(batch.map { it.id }.toSet()) ?: return result(retryLater = true)
        }
        return result(retryLater = false)
    }

    /** What is left of a stored Retry-After wait, or null when none is running (or it is past the cap). */
    private fun waitLeft(): Long? {
        val notBefore = rateLimit.getLong(KEY_NOT_BEFORE, 0L)
        if (notBefore == 0L) return null
        val left = notBefore - clock()
        if (left <= 0 || left > ApiClient.MAX_RETRY_AFTER_SECONDS * 1000) {
            rateLimit.edit().remove(KEY_NOT_BEFORE).apply()
            return null
        }
        return left
    }

    // ---- Collapse rules (caller holds fileLock) ----

    private fun insert(entries: MutableList<Entry>, request: QueuedRequest): Boolean {
        when (request) {
            is QueuedRequest.Register -> {
                if (entries.any { deviceWriteSeq(it.request, request.installationId)?.let { s -> s >= request.seq } == true }) {
                    return false // a newer device write is already queued
                }
                entries.removeAll { (it.request as? QueuedRequest.Register)?.installationId == request.installationId }
            }
            is QueuedRequest.Logout -> {
                if (entries.any { (it.request as? QueuedRequest.Logout)?.let { l -> l.installationId == request.installationId && l.seq >= request.seq } == true }) {
                    return false
                }
                entries.removeAll { deviceWriteSeq(it.request, request.installationId)?.let { s -> s < request.seq } == true }
            }
            is QueuedRequest.Event -> Unit
        }
        entries += Entry(UUID.randomUUID().toString(), request)
        trimEvents(entries)
        return true
    }

    private fun trimEvents(entries: MutableList<Entry>) {
        var excess = entries.count { it.request is QueuedRequest.Event } - MAX_EVENTS
        if (excess <= 0) return
        val iterator = entries.iterator()
        while (excess > 0 && iterator.hasNext()) {
            if (iterator.next().request is QueuedRequest.Event) {
                iterator.remove()
                excess--
            }
        }
    }

    private fun deviceWriteSeq(request: QueuedRequest, installationId: UUID): Long? = when (request) {
        is QueuedRequest.Register -> request.seq.takeIf { request.installationId == installationId }
        is QueuedRequest.Logout -> request.seq.takeIf { request.installationId == installationId }
        is QueuedRequest.Event -> null
    }

    private fun seqOf(request: QueuedRequest): Long = when (request) {
        is QueuedRequest.Register -> request.seq
        is QueuedRequest.Logout -> request.seq
        is QueuedRequest.Event -> Long.MAX_VALUE
    }

    // ---- Persistence ----

    /**
     * Removes [ids] from the file and returns how many were still there, or
     * null when the file could not be saved (the flush must stop, or it would
     * resend the same request forever). Throws when it cannot be read.
     */
    private fun remove(ids: Set<String>): Int? = synchronized(fileLock) {
        val entries = load()
        val kept = entries.filterNot { it.id in ids }
        val removed = entries.size - kept.size
        if (removed > 0 && !save(kept)) null else removed
    }

    /**
     * A missing file or an unparseable one (corrupt) reads as empty. Throws
     * [IOException] when the file exists but cannot be read, so callers never
     * overwrite a queue they could not see.
     */
    @Throws(IOException::class)
    private fun load(): List<Entry> {
        val text = AtomicJsonFile.read(file) ?: return emptyList()
        return try {
            val array = JSONArray(text)
            // Entries this build cannot decode are skipped, so the next save drops them.
            (0 until array.length()).mapNotNull { decode(array.getJSONObject(it)) }
        } catch (e: JSONException) {
            // Not the exception: org.json puts the input text, push token included, in its message.
            ApptorLog.error("push queue file corrupt, starting empty")
            emptyList()
        }
    }

    private fun save(entries: List<Entry>): Boolean {
        val array = JSONArray()
        entries.forEach { array.put(encode(it)) }
        return try {
            AtomicJsonFile.write(file, array.toString())
            true
        } catch (e: IOException) {
            ApptorLog.error("push queue not saved", e)
            false
        }
    }

    private fun encode(entry: Entry): JSONObject {
        val json = JSONObject().put("id", entry.id)
        when (val r = entry.request) {
            is QueuedRequest.Register -> json.put("kind", "register")
                .put("installationId", r.installationId.toString()).put("seq", r.seq).put("state", r.state.toJson())
                .put("isResync", r.isResync)
            is QueuedRequest.Logout -> json.put("kind", "logout")
                .put("installationId", r.installationId.toString()).put("seq", r.seq).put("isResync", r.isResync)
            is QueuedRequest.Event -> json.put("kind", "event")
                .put("installationId", r.installationId.toString()).put("type", r.type)
                .put("deliveryId", r.deliveryId.toString()).put("at", r.atMillis)
        }
        return json
    }

    /** Null (skipped) for an entry this build does not understand. */
    private fun decode(json: JSONObject): Entry? = try {
        val installationId = UUID.fromString(json.getString("installationId"))
        val request = when (json.getString("kind")) {
            "register" -> QueuedRequest.Register(
                installationId,
                json.getLong("seq"),
                RegistrationState.fromJson(json.getJSONObject("state")),
                json.optBoolean("isResync", false),
            )
            "logout" -> QueuedRequest.Logout(installationId, json.getLong("seq"), json.optBoolean("isResync", false))
            "event" -> QueuedRequest.Event(installationId, json.getString("type"), UUID.fromString(json.getString("deliveryId")), json.getLong("at"))
            else -> null
        }
        request?.let { Entry(json.getString("id"), it) }
    } catch (e: JSONException) {
        null
    } catch (e: IllegalArgumentException) {
        null
    }

    companion object {
        const val FILE_NAME = "apptor-queue.json"
        const val MAX_EVENTS = 500
        private const val RATE_LIMIT_PREFS = "com.apptorai.push.rate_limit"
        private const val KEY_NOT_BEFORE = "notBefore"

        /** Backend `PUSH_SDK_MAX_EVENTS`. */
        const val EVENTS_PER_REQUEST = 50
        private val fileLock = Any()
        private val flushLock = Any()

        /** Backend `RegisterDeviceDto` limits, in UTF-16 units (what class-validator counts). */
        object Limits {
            const val TOKEN = 4096
            const val APP_VERSION = 32
            const val SDK_VERSION = 32
            const val OS_VERSION = 32
            const val LOCALE = 35
            const val TIMEZONE = 64
            const val CUSTOMER_ID = 255
            val TOKEN_TYPES = setOf("fcm_token", "fid")
        }

        /**
         * The `POST /devices` body, or null when the backend would refuse it
         * whatever happens: no token (or one over 4096), a token type other
         * than `fcm_token`/`fid`, or a customerId over 255 after trimming
         * (never cut: that would name another customer). A blank customerId
         * is sent as none. Version, locale and timezone are clamped.
         */
        fun registerBody(request: QueuedRequest.Register): JSONObject? {
            val s = request.state
            val token = s.token
            if (token.isNullOrEmpty() || token.length > Limits.TOKEN) return null
            if (s.tokenType !in Limits.TOKEN_TYPES) return null
            val customer = s.customerId?.trim()?.takeIf { it.isNotEmpty() }
            if (customer != null && customer.length > Limits.CUSTOMER_ID) return null
            return JSONObject()
                .put("installationId", request.installationId.lower())
                .put("seq", request.seq)
                .put("platform", "android")
                .put("token", token)
                .put("tokenType", s.tokenType)
                .putOpt("customerId", customer)
                .put("pushConsent", s.pushConsent)
                .put("osPushAllowed", s.osPushAllowed)
                .put("appVersion", clamp(s.appVersion, Limits.APP_VERSION))
                .put("sdkVersion", clamp(s.sdkVersion, Limits.SDK_VERSION))
                .put("osVersion", clamp(s.osVersion, Limits.OS_VERSION))
                .put("locale", clamp(s.locale, Limits.LOCALE))
                .put("timezone", clamp(s.timezone, Limits.TIMEZONE))
        }

        /** At most [max] UTF-16 units, never splitting a surrogate pair. */
        fun clamp(value: String, max: Int): String {
            if (value.length <= max) return value
            val end = if (max > 0 && Character.isHighSurrogate(value[max - 1])) max - 1 else max
            return value.substring(0, end)
        }

        fun eventJson(event: QueuedRequest.Event): JSONObject = JSONObject()
            .put("installationId", event.installationId.lower())
            .put("type", event.type)
            .put("deliveryId", event.deliveryId.lower())
            .put("at", iso8601(event.atMillis))

        /** ISO 8601 in UTC with milliseconds (`java.time` needs API 26). */
        private fun iso8601(millis: Long): String =
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
                .apply { timeZone = TimeZone.getTimeZone("UTC") }
                .format(Date(millis))
    }
}

private fun UUID.lower() = toString().lowercase(Locale.ROOT)
