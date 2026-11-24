package com.apptorai.push

import android.app.Application
import android.content.Context
import android.content.Intent
import com.apptorai.push.internal.ApptorEngine
import com.apptorai.push.internal.ApptorTapActivity
import com.apptorai.push.internal.ApptorLog
import com.apptorai.push.internal.EngineDependencies
import com.apptorai.push.internal.Endpoints
import com.apptorai.push.internal.ForegroundTracker
import com.apptorai.push.internal.NotificationRenderer
import com.apptorai.push.internal.PushEvents
import com.apptorai.push.internal.PushPayload
import com.apptorai.push.internal.QueueFlushWorker
import com.apptorai.push.internal.ReceiveConfig
import com.google.firebase.messaging.RemoteMessage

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

    /**
     * Whether [message] was sent by Apptor: its `apptor` data field is a
     * version-1 payload with a send id, delivery id, title and body.
     */
    fun isApptorMessage(message: RemoteMessage): Boolean = PushPayload.parse(message.data) != null

    /**
     * Call from `FirebaseMessagingService.onMessageReceived`, before your
     * other providers. False when the message is not Apptor's: nothing was
     * done, handle it yourself. Otherwise draws it (on
     * `ApptorOptions.notificationChannelId`, unless the OS would not show
     * it), reports its receipt once per delivery, and returns true.
     *
     * Blocking for up to about 10 s while the image downloads: call it from
     * the service's own (background) thread, as FCM does. Called on the main
     * thread it draws the push without its image.
     *
     * Works before [initialize] in this process (FCM can start the process
     * just for the push): it then uses the channel the last [initialize]
     * saved, or the default one, and the receipt is queued and sent as soon
     * as it can be.
     */
    fun handleMessage(context: Context, message: RemoteMessage): Boolean {
        val payload = PushPayload.parse(message.data) ?: return false
        val app = context.applicationContext
        val options = engine?.options ?: ReceiveConfig.load(app).let {
            ApptorOptions(notificationChannelId = it.channelId, notificationChannelName = it.channelName)
        }
        val deliveryId = payload.deliveryUUID
        if (deliveryId == null) {
            ApptorLog.warn("the push delivery id is not a UUID; it is drawn but its receipt is not reported")
        } else if (NotificationRenderer.isMainThread()) {
            PushEvents.recordAsync(app, PushEvents.RECEIVED, deliveryId)
        } else {
            PushEvents.record(app, PushEvents.RECEIVED, deliveryId)
        }
        try {
            NotificationRenderer.show(app, payload, options)
        } catch (e: Exception) {
            ApptorLog.error("the push could not be drawn", e)
        }
        return true
    }

    /**
     * Call from your launcher activity's `onCreate` and `onNewIntent` with
     * the intent it received. True when that intent is an Apptor
     * notification tap; then `intent.data` is the push's link, if it had one
     * (and `ApptorOptions.urlHandler` did not open it), for you to route to.
     *
     * A tap on a notification the SDK drew has already been reported (by the
     * SDK's own tap activity, which then started your launcher activity), so
     * this only recognises it. A tap on one the system drew from an `apptor`
     * data field is reported here, once per delivery. Any other intent:
     * false, and nothing is done.
     */
    fun handleNotificationIntent(intent: Intent?): Boolean {
        if (intent == null) return false
        val (tapped, raw) = try {
            intent.hasExtra(ApptorTapActivity.EXTRA_DELIVERY_ID) to intent.getStringExtra(PushPayload.KEY)
        } catch (e: RuntimeException) {
            return false // extras that cannot be unparcelled are not ours
        }
        if (tapped) return true
        val payload = PushPayload.parseJson(raw) ?: return false
        val deliveryId = payload.deliveryUUID ?: return true
        val running = engine
        if (running == null) {
            ApptorLog.warn("Apptor.handleNotificationIntent called before Apptor.initialize; the tap is not reported")
        } else {
            PushEvents.recordAsync(running.context, PushEvents.OPENED, deliveryId)
        }
        return true
    }

    /** The started SDK, or null in a process where [initialize] has not run (or failed). */
    internal fun runningEngine(): ApptorEngine? = engine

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
