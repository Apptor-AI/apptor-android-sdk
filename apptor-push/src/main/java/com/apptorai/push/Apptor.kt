package com.apptorai.push

import android.app.Application
import android.content.Context
import android.content.Intent
import com.apptorai.push.internal.ApptorEngine
import com.apptorai.push.internal.ApptorLog
import com.apptorai.push.internal.EngineDependencies
import com.apptorai.push.internal.Endpoints
import com.apptorai.push.internal.ForegroundTracker
import com.apptorai.push.internal.QueueFlushWorker
import com.google.firebase.messaging.RemoteMessage
import org.json.JSONException
import org.json.JSONObject

/** What kind of push token [Apptor.setPushToken] is given. */
enum class TokenType {
    /** An FCM registration token (`FirebaseMessaging.getToken()`). */
    FCM_TOKEN,

    /** A Firebase installation id, when only that is available. */
    FID,
}

/**
 * The Apptor push SDK.
 *
 * Every call returns at once and is applied in the order it was made, on a
 * background thread. The SDK never asks Firebase for a token and declares no
 * `FirebaseMessagingService`: the app passes its token to [setPushToken] and
 * hands incoming messages to [handleMessage] from its own service.
 *
 * Calls made before [initialize] are logged and ignored.
 */
object Apptor {
    private val lock = Any()

    @Volatile
    private var engine: ApptorEngine? = null

    /** [initialize] ran and failed (no app key, no base URL): everything is ignored. */
    @Volatile
    private var disabled = false

    private var tracker: Pair<Application, ForegroundTracker>? = null

    /** Tests only: replaces the engine's clock, auth timeout and flush scheduling. */
    internal var testDependencies: EngineDependencies? = null

    /**
     * Starts the SDK. Call once, from `Application.onCreate`. Only the first
     * call counts. Needs [ApptorOptions.baseUrl] until the environment
     * addresses are published.
     */
    fun initialize(context: Context, appKey: String, options: ApptorOptions = ApptorOptions()) {
        synchronized(lock) {
            if (engine != null || disabled) {
                ApptorLog.warn("Apptor.initialize called again; ignored")
                return
            }
            ApptorLog.level = options.logLevel
            val key = appKey.trim()
            if (key.isEmpty()) {
                ApptorLog.error("Apptor.initialize: the app key is empty. Push is off; nothing will be sent.")
                disabled = true
                return
            }
            val baseUrl = options.baseUrl?.trim()?.takeIf { it.isNotEmpty() } ?: Endpoints.url(options.environment)
            if (baseUrl == null) {
                ApptorLog.error(
                    "Apptor.initialize: no push API address for the ${options.environment} environment; " +
                        "set ApptorOptions.baseUrl. Push is off; nothing will be sent.",
                )
                disabled = true
                return
            }
            val app = context.applicationContext
            val started = ApptorEngine(app, key, baseUrl, options, testDependencies ?: EngineDependencies())
            engine = started
            QueueFlushWorker.hooks = started.hooks
            (app as? Application)?.let { application ->
                val foreground = ForegroundTracker { started.onForeground() }
                application.registerActivityLifecycleCallbacks(foreground)
                tracker = application to foreground
            }
            started.start()
        }
    }

    /** The tenant's own customer id for the signed-in user (at most 255 characters). */
    fun setCustomer(customerId: String) {
        running("setCustomer")?.setCustomer(customerId)
    }

    /** Unlinks the customer from this device. The device stays registered, keeping its push consent. */
    fun logout() {
        running("logout")?.logout()
    }

    /** The user's marketing-push consent. Off until this is called with true. */
    fun setPushConsent(enabled: Boolean) {
        running("setPushConsent")?.setPushConsent(enabled)
    }

    /** The push token, from `FirebaseMessaging.getToken()` or `onNewToken`. */
    fun setPushToken(token: String, type: TokenType = TokenType.FCM_TOKEN) {
        val wire = when (type) {
            TokenType.FCM_TOKEN -> "fcm_token"
            TokenType.FID -> "fid"
        }
        running("setPushToken")?.setPushToken(token, wire)
    }

    /** Whether [message] was sent by Apptor: its `apptor` data field is a version-1 payload. */
    fun isApptorMessage(message: RemoteMessage): Boolean = isApptorPayload(message.data[PAYLOAD_KEY])

    /**
     * Call from `FirebaseMessagingService.onMessageReceived`. False when the
     * message is not Apptor's: handle it yourself.
     */
    fun handleMessage(context: Context, message: RemoteMessage): Boolean {
        // TODO(Task 2.3): draw the notification and record the receipt.
        return isApptorMessage(message)
    }

    /** Call with the intent that opened an activity. False when it is not an Apptor notification tap. */
    fun handleNotificationIntent(intent: Intent?): Boolean {
        // TODO(Task 2.3): record the tap and open its link.
        return isApptorPayload(intent?.getStringExtra(PAYLOAD_KEY))
    }

    private const val PAYLOAD_KEY = "apptor"

    private fun isApptorPayload(raw: String?): Boolean {
        if (raw == null) return false
        val version = try {
            JSONObject(raw).opt("v") as? Number
        } catch (e: JSONException) {
            null
        } ?: return false
        return version.toDouble() == 1.0
    }

    private fun running(call: String): ApptorEngine? {
        engine?.let { return it }
        if (!disabled) ApptorLog.warn("Apptor.$call called before Apptor.initialize; ignored")
        return null
    }

    // ---- Tests ----

    /** Waits until every call so far is applied and every flush they caused has finished. */
    internal fun awaitIdleForTesting() {
        val current = engine ?: return
        val flush = testDependencies?.flushExecutor
        repeat(200) {
            current.executor.drain()
            flush?.drain()
            if (current.executor.settled && (flush?.settled != false)) return
        }
    }

    internal fun resetForTesting() {
        synchronized(lock) {
            awaitIdleForTesting()
            tracker?.let { (app, callbacks) -> app.unregisterActivityLifecycleCallbacks(callbacks) }
            tracker = null
            engine?.shutdown()
            engine = null
            disabled = false
            QueueFlushWorker.hooks = null
            testDependencies = null
            ApptorLog.level = LogLevel.WARN
        }
    }
}
