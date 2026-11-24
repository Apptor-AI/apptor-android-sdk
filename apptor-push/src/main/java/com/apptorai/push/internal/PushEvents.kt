package com.apptorai.push.internal

import android.content.Context
import com.apptorai.push.Apptor
import com.apptorai.push.LogLevel
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * What a push needs from the last `Apptor.initialize`, kept for a process
 * FCM starts before (or without) `initialize`: the channel to draw on, and
 * where to flush a receipt. `noBackupFilesDir/apptor-receive-config.json`.
 */
internal data class ReceiveConfig(
    val baseUrl: String? = null,
    val appKey: String? = null,
    val channelId: String = DEFAULT_CHANNEL_ID,
    val channelName: String = DEFAULT_CHANNEL_NAME,
    /** The last `initialize`'s log level, for a process where it has not run. */
    val logLevel: LogLevel? = null,
) {
    companion object {
        const val FILE_NAME = "apptor-receive-config.json"
        const val DEFAULT_CHANNEL_ID = "promotions"
        const val DEFAULT_CHANNEL_NAME = "Promotions"

        private val lock = Any()

        /** The defaults when nothing was saved or the file cannot be read. */
        fun load(context: Context): ReceiveConfig = synchronized(lock) {
            val text = try {
                AtomicJsonFile.read(file(context))
            } catch (e: IOException) {
                null
            } ?: return ReceiveConfig()
            try {
                val json = JSONObject(text)
                ReceiveConfig(
                    baseUrl = json.optStringOrNull("baseUrl"),
                    appKey = json.optStringOrNull("appKey"),
                    channelId = json.optStringOrNull("channelId")?.takeIf { it.isNotBlank() } ?: DEFAULT_CHANNEL_ID,
                    channelName = json.optStringOrNull("channelName")?.takeIf { it.isNotBlank() } ?: DEFAULT_CHANNEL_NAME,
                    logLevel = json.optStringOrNull("logLevel")?.let { name -> LogLevel.values().firstOrNull { it.name == name } },
                )
            } catch (e: JSONException) {
                ReceiveConfig()
            }
        }

        fun save(context: Context, config: ReceiveConfig) = synchronized(lock) {
            if (load(context) == config) return@synchronized
            val json = JSONObject()
                .putOpt("baseUrl", config.baseUrl)
                .putOpt("appKey", config.appKey)
                .put("channelId", config.channelId)
                .put("channelName", config.channelName)
                .putOpt("logLevel", config.logLevel?.name)
            try {
                AtomicJsonFile.write(file(context), json.toString())
            } catch (e: IOException) {
                ApptorLog.error("the push receive settings were not saved", e)
            }
        }

        private fun file(context: Context) = File(context.applicationContext.noBackupFilesDir, FILE_NAME)
    }
}

/**
 * The last [MAX] keys seen, as `type:deliveryId` (`drawn`, `received`,
 * `opened`), so a message FCM delivers twice is drawn and reported once,
 * and a notification tapped twice is reported once.
 * `noBackupFilesDir/apptor-recent-deliveries.json`. A file that cannot be
 * read counts as empty: reporting twice is better than never (the backend
 * keeps the first receipt per delivery).
 */
internal object RecentDeliveries {
    const val FILE_NAME = "apptor-recent-deliveries.json"
    /** Three keys (drawn, received, opened) for each of the last 100 deliveries. */
    const val MAX = 300

    private val lock = Any()

    fun contains(context: Context, key: String): Boolean = synchronized(lock) { key in load(context) }

    fun add(context: Context, key: String) = synchronized(lock) {
        val keys = load(context).filterNot { it == key }.toMutableList()
        keys += key
        val kept = keys.takeLast(MAX)
        val array = JSONArray()
        kept.forEach { array.put(it) }
        try {
            AtomicJsonFile.write(file(context), array.toString())
        } catch (e: IOException) {
            ApptorLog.warn("the recent push deliveries were not saved")
        }
    }

    /** True (and remembered) when [key] was not seen recently. */
    fun markIfNew(context: Context, key: String): Boolean = synchronized(lock) {
        if (contains(context, key)) return false
        add(context, key)
        true
    }

    fun size(context: Context): Int = synchronized(lock) { load(context).size }

    private fun load(context: Context): List<String> {
        val text = try {
            AtomicJsonFile.read(file(context))
        } catch (e: IOException) {
            null
        } ?: return emptyList()
        return try {
            val array = JSONArray(text)
            (0 until array.length()).mapNotNull { array.opt(it) as? String }
        } catch (e: JSONException) {
            emptyList()
        }
    }

    private fun file(context: Context) = File(context.applicationContext.noBackupFilesDir, FILE_NAME)
}

/**
 * Receipts and taps. Each is queued in the [RequestQueue] (which needs only
 * a Context, so this works before `Apptor.initialize`) at most once per
 * delivery, then a flush is scheduled: by the running SDK, or, in a process
 * where it has not started, as a cold worker with the last initialize's
 * address (that worker sends events only). With neither, the event waits
 * for the next initialize.
 */
internal object PushEvents {
    const val RECEIVED = "received"
    const val OPENED = "opened"
    const val DRAWN = "drawn"

    /** For calls made on the main thread (a tap), so no file I/O runs there. */
    val executor = SerialExecutor("apptor-push-events")

    private val lock = Any()

    /** Tests only: runs at the start of every [record] with its event type. */
    @Volatile
    var recordHook: ((String) -> Unit)? = null

    /** Blocking. False when it was reported already or could not be queued. */
    fun record(context: Context, type: String, deliveryId: UUID, atMillis: Long = now()): Boolean {
        val app = context.applicationContext
        val key = "$type:$deliveryId"
        recordHook?.invoke(type)
        synchronized(lock) {
            if (RecentDeliveries.contains(app, key)) {
                ApptorLog.debug("push $type already reported for this delivery; not sent again")
                return false
            }
            val installationId = try {
                Installation.id(app)
            } catch (e: IOException) {
                ApptorLog.error("the installation id is unavailable; the push $type was not recorded", e)
                return false
            }
            if (!RequestQueue(app).enqueue(QueuedRequest.Event(installationId, type, deliveryId, atMillis))) {
                ApptorLog.error("the push $type could not be queued")
                return false
            }
            RecentDeliveries.add(app, key)
        }
        flushSoon(app)
        return true
    }

    fun recordAsync(context: Context, type: String, deliveryId: UUID) {
        val app = context.applicationContext
        val at = now()
        executor.execute { record(app, type, deliveryId, at) }
    }

    private fun now(): Long = Apptor.runningEngine()?.now() ?: System.currentTimeMillis()

    private fun flushSoon(context: Context) {
        Apptor.runningEngine()?.let { return it.flushSoon() }
        val config = ReceiveConfig.load(context)
        val baseUrl = config.baseUrl ?: return
        val appKey = config.appKey ?: return
        try {
            QueueFlushWorker.schedule(context, baseUrl, appKey)
        } catch (e: Exception) {
            ApptorLog.warn("the push event flush could not be scheduled; it is sent after the next Apptor.initialize")
        }
    }
}

/**
 * One-time tokens the tap activity puts on the launcher intent it starts, so
 * `Apptor.handleNotificationIntent` accepts only a launch the SDK made (the
 * launcher activity is exported: any app can send it the same extras).
 * Keyed by delivery id, the last [MAX] kept, each consumed by its check.
 * `noBackupFilesDir/apptor-tap-tokens.json`.
 */
internal object TapTokens {
    const val FILE_NAME = "apptor-tap-tokens.json"
    const val MAX = 20

    private val lock = Any()

    /** A new token for [deliveryId]; it replaces any older one. */
    fun issue(context: Context, deliveryId: String): String = synchronized(lock) {
        val token = UUID.randomUUID().toString()
        val tokens = load(context)
        tokens.remove(deliveryId)
        tokens[deliveryId] = token
        while (tokens.size > MAX) tokens.remove(tokens.keys.first())
        save(context, tokens)
        token
    }

    /** True once, when [token] is the one issued for [deliveryId]. */
    fun consume(context: Context, deliveryId: String, token: String?): Boolean = synchronized(lock) {
        if (token.isNullOrEmpty()) return false
        val tokens = load(context)
        if (tokens[deliveryId] != token) return false
        tokens.remove(deliveryId)
        save(context, tokens)
        true
    }

    private fun load(context: Context): LinkedHashMap<String, String> {
        val map = LinkedHashMap<String, String>()
        val text = try {
            AtomicJsonFile.read(file(context))
        } catch (e: IOException) {
            null
        } ?: return map
        try {
            val array = JSONArray(text)
            for (i in 0 until array.length()) {
                val entry = array.optJSONObject(i) ?: continue
                val id = entry.optStringOrNull("did") ?: continue
                val token = entry.optStringOrNull("token") ?: continue
                map[id] = token
            }
        } catch (e: JSONException) {
            map.clear()
        }
        return map
    }

    private fun save(context: Context, tokens: Map<String, String>) {
        val array = JSONArray()
        tokens.forEach { (id, token) -> array.put(JSONObject().put("did", id).put("token", token)) }
        try {
            AtomicJsonFile.write(file(context), array.toString())
        } catch (e: IOException) {
            ApptorLog.warn("the push tap token was not saved")
        }
    }

    private fun file(context: Context) = File(context.applicationContext.noBackupFilesDir, FILE_NAME)
}
