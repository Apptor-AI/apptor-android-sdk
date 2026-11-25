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
import com.apptorai.push.internal.Installation
import com.apptorai.push.internal.NotificationRenderer
import com.apptorai.push.internal.PushEvents
import com.apptorai.push.internal.PushPayload
import com.apptorai.push.internal.QueueFlushWorker
import com.apptorai.push.internal.ReceiveConfig
import com.apptorai.push.internal.RecentDeliveries
import com.apptorai.push.internal.TapTokens
import com.google.firebase.messaging.RemoteMessage
import java.io.IOException
import java.util.Locale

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

    /** [initialize] ran and failed (no app key): everything is ignored. */
    @Volatile
    private var disabled = false

    private var tracker: Pair<Application, ForegroundTracker>? = null

    /** Tests only: replaces the engine's clock, auth timeout and flush scheduling. */
    internal var testDependencies: EngineDependencies? = null

    /**
     * Starts the SDK. Call once, from `Application.onCreate`. Only the first
     * call counts. Talks to the public push gateway unless
     * [ApptorOptions.baseUrl] is set; the app key decides the environment.
     */
    @JvmStatic
    @JvmOverloads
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
            val baseUrl = Endpoints.baseUrl(options)
            val app = context.applicationContext
            val started = ApptorEngine(app, key, baseUrl, options, testDependencies ?: EngineDependencies())
            engine = started
            QueueFlushWorker.hooks = started.hooks
            (app as? Application)?.let { application ->
                val foreground = ForegroundTracker(
                    onForeground = { started.onForeground() },
                    onResumed = { started.onPermissionMaybeChanged() },
                )
                application.registerActivityLifecycleCallbacks(foreground)
                tracker = application to foreground
            }
            started.start()
        }
    }

    /** The tenant's own customer id for the signed-in user (at most 255 characters). */
    @JvmStatic
    fun setCustomer(customerId: String) {
        running("setCustomer")?.setCustomer(customerId)
    }

    /** Unlinks the customer from this device. The device stays registered, keeping its push consent. */
    @JvmStatic
    fun logout() {
        running("logout")?.logout()
    }

    /** The user's marketing-push consent. Off until this is called with true. */
    @JvmStatic
    fun setPushConsent(enabled: Boolean) {
        running("setPushConsent")?.setPushConsent(enabled)
    }

    /** The push token, from `FirebaseMessaging.getToken()` or `onNewToken`. */
    @JvmStatic
    @JvmOverloads
    fun setPushToken(token: String, type: TokenType = TokenType.FCM_TOKEN) {
        val wire = when (type) {
            TokenType.FCM_TOKEN -> "fcm_token"
            TokenType.FID -> "fid"
        }
        running("setPushToken")?.setPushToken(token, wire)
    }

    /**
     * Re-reads whether the OS lets the app show Apptor notifications and, only
     * if that changed since the last register, registers again (the backend
     * sends only to devices that allow them). Call it from
     * `onRequestPermissionsResult` (or your `ActivityResultCallback`) after
     * asking for `POST_NOTIFICATIONS`. The SDK also re-checks on every
     * activity resume, so this only makes the update immediate.
     */
    @JvmStatic
    fun refreshPermission() {
        running("refreshPermission")?.onPermissionMaybeChanged()
    }

    /**
     * This install's installation id: the lower-case UUID the SDK sends as
     * `installationId` on every register, and the id a test push is sent to.
     * It stays the same for the life of the install (it lives in
     * `noBackupFilesDir`, so a backup restored on a new phone does not copy it).
     *
     * Null before [initialize] (or after one that failed), and when the id
     * cannot be read from storage. Before [initialize] it touches no file.
     * After it, the first call may create the id the SDK's first register
     * would create anyway; the register then sends that same id.
     *
     * Reads a small file on the calling thread (StrictMode shows a disk read).
     */
    @JvmStatic
    fun installationId(): String? {
        val running = engine ?: return null
        return try {
            Installation.id(running.context).toString().lowercase(Locale.ROOT)
        } catch (e: IOException) {
            ApptorLog.error("the installation id is unavailable", e)
            null
        }
    }

    /**
     * Whether [message] was sent by Apptor: its `apptor` data field is a
     * version-1 payload with a send id, delivery id, title and body.
     */
    @JvmStatic
    fun isApptorMessage(message: RemoteMessage): Boolean = PushPayload.parse(message.data) != null

    /**
     * Call from `FirebaseMessagingService.onMessageReceived`, before your
     * other providers. False when the message is not Apptor's: nothing was
     * done, handle it yourself. Otherwise returns true, and the
     * first time a delivery arrives draws it (on
     * `ApptorOptions.notificationChannelId`, unless the OS would not show
     * it) and reports its receipt; a redelivery is ignored. It never throws
     * for an Apptor message.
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
    @JvmStatic
    fun handleMessage(context: Context, message: RemoteMessage): Boolean {
        val payload = PushPayload.parse(message.data) ?: return false
        try {
            receive(context.applicationContext, payload)
        } catch (e: Exception) {
            ApptorLog.error("the push could not be handled", e) // never into the app's onMessageReceived
        }
        return true
    }

    private fun receive(app: Context, payload: PushPayload) {
        if (engine == null) ApptorLog.adoptSavedLevel(app) // FCM may have started the process just for this push
        // Once per delivery: a redelivery (FCM may) after the notification was dismissed or tapped is not drawn again.
        val firstTime = try {
            RecentDeliveries.markIfNew(app, "${PushEvents.DRAWN}:${payload.deliveryId}")
        } catch (e: Exception) {
            true
        }
        if (!firstTime) {
            ApptorLog.debug("push delivery already handled; ignored")
            return
        }
        val deliveryId = payload.deliveryUUID
        try {
            if (deliveryId == null) {
                ApptorLog.warn("the push delivery id is not a UUID; it is drawn but its receipt is not reported")
            } else if (NotificationRenderer.isMainThread()) {
                PushEvents.recordAsync(app, PushEvents.RECEIVED, deliveryId)
            } else {
                PushEvents.record(app, PushEvents.RECEIVED, deliveryId)
            }
        } catch (e: Exception) {
            ApptorLog.error("the push receipt could not be recorded", e)
        }
        try {
            val options = engine?.options ?: ReceiveConfig.load(app).let {
                ApptorOptions(notificationChannelId = it.channelId, notificationChannelName = it.channelName)
            }
            NotificationRenderer.show(app, payload, options)
        } catch (e: Exception) {
            ApptorLog.error("the push could not be drawn", e)
        }
    }

    /**
     * Call from your launcher activity's `onCreate` and `onNewIntent` with
     * the intent it received. True when that intent is an Apptor
     * notification tap; then `intent.data` is the push's link, if it had one
     * (and `ApptorOptions.urlHandler` did not open it), for you to route to.
     *
     * A tap on a notification the SDK drew has already been reported (by the
     * SDK's own tap activity, which then started your launcher activity with
     * a one-time token), so this only recognises it, and only once: the
     * token is spent by the check. A tap on one the system drew from an
     * `apptor` data field is reported here, once per delivery. Any other
     * intent: false, and nothing is done.
     *
     * It returns true once per tap, not once per call: call it on a fresh
     * launch (`savedInstanceState == null` in `onCreate`) and from
     * `onNewIntent`, never on a recreate (rotation re-delivers the same
     * intent, which would then read as already spent).
     *
     * A true result does not make `intent.data` trusted: your launcher
     * activity is exported, so validate the URL (scheme, host, path) before
     * acting on it, exactly as you would for any deep link.
     *
     * For an Apptor tap it reads and rewrites a small file (the one-time tap
     * tokens) on the calling thread, normally the main thread; under
     * StrictMode that shows as a disk read/write violation. The SDK's own tap
     * activity does the same when it issues the token. Any other intent
     * touches no file.
     */
    @JvmStatic
    fun handleNotificationIntent(intent: Intent?): Boolean {
        if (intent == null) return false
        return try {
            recognise(intent)
        } catch (e: Exception) {
            false // extras that cannot be unparcelled, or storage trouble: not ours
        }
    }

    private fun recognise(intent: Intent): Boolean {
        val running = engine
        val context = running?.context ?: ApptorTapActivity.lastContext
        val launchedFor = intent.getStringExtra(ApptorTapActivity.EXTRA_DELIVERY_ID)
        if (launchedFor != null && context != null &&
            TapTokens.consume(context, launchedFor, intent.getStringExtra(ApptorTapActivity.EXTRA_TAP_TOKEN))
        ) {
            return true
        }
        val payload = PushPayload.parseJson(intent.getStringExtra(PushPayload.KEY)) ?: return false
        val deliveryId = payload.deliveryUUID ?: return true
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
            ApptorLog.resetForTesting()
        }
    }
}
