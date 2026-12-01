package com.apptorai.push.internal

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationManagerCompat
import com.apptorai.push.ApptorOptions
import org.json.JSONObject
import java.io.IOException
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * The SDK's state and rules. Every public call becomes a block on one serial
 * thread, so calls return at once and are applied in the order they were made.
 *
 * - Every change of the registration state queues a register with the next
 *   `seq`, but only when it differs from what was last queued. On initialize
 *   and on foreground an unchanged state is re-sent at most once per 24 h.
 *   On every activity resume (and `Apptor.refreshPermission`) only a change
 *   of `osPushAllowed` queues one.
 * - Push consent is off until the app turns it on.
 * - The identity token is asked for when a register is sent, not when it is
 *   queued, and only when a customer is set. It is never logged.
 * - Every device-write answer carries the device's stored seq. Above the seq
 *   sent: the write was stale. Below it: an unverified seq beyond the
 *   backend's window was refused. Either way the counter becomes stored+1 and
 *   the current state is sent once more, but only when the answered write is
 *   still the newest one ([Installation.resyncSeq]). Equal: applied.
 * - A logout is durable and confirmed before anything follows it: `logout()`
 *   saves `pendingLogout` with the cleared customer in one write; the owed
 *   logout is queued before any register; while it is unconfirmed
 *   (`logoutInFlight`) no register is queued, so its answer is still the
 *   newest write and a mismatch can be resent once. Once it is confirmed
 *   (applied, resent once, or dropped by the server) the current state is
 *   always registered again, changed or not: the backend cleared the
 *   device's token on logout.
 */
internal class ApptorEngine(
    context: Context,
    val appKey: String,
    val baseUrl: String,
    val options: ApptorOptions,
    private val deps: EngineDependencies,
) {
    val context: Context = context.applicationContext
    val executor = SerialExecutor("apptor-push")
    private val store = EngineStore(this.context)
    private val queue = RequestQueue(this.context)
    private val authPool = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "apptor-push-auth").apply { isDaemon = true }
    }

    // Engine thread only.
    private var inputs = StoredInputs()

    /** Identifies the server registers go to; see [StoredInputs.lastSentTarget]. */
    private val target: String = registrationTarget(appKey, baseUrl)
    private var inputsLoaded = false

    val hooks = QueueFlushWorker.Hooks(
        identity = ::identityFor,
        onAnswer = { request, body -> executor.execute { handleAnswer(request, body) } },
        onDropped = { request -> executor.execute { if (request is QueuedRequest.Logout) logoutConfirmed(request) } },
    )

    fun start() = executor.execute {
        // For a push FCM delivers to a process where initialize has not run (yet).
        ReceiveConfig.save(
            context,
            ReceiveConfig(baseUrl, appKey, options.notificationChannelId, options.notificationChannelName, options.logLevel),
        )
        if (loadInputs()) recoverLostLogoutAnswer()
        scheduleFlushIfQueued() // whatever a cold worker held back, or a previous launch left
        registerIfNeeded(periodic = true)
    }

    fun onForeground() = executor.execute {
        registerIfNeeded(periodic = true)
        scheduleFlushIfQueued()
    }

    /**
     * An activity resumed, or the app called `Apptor.refreshPermission`: the
     * user may have just answered the notification-permission dialog (which
     * only pauses the activity) or changed the setting and come back. Queues
     * a register only when whether the OS lets the app show Apptor
     * notifications differs from what was last sent; otherwise nothing is
     * done, and the 24 h re-send is never triggered from here.
     */
    fun onPermissionMaybeChanged() = executor.execute {
        if (!loadInputs()) return@execute
        val last = inputs.lastSent ?: return@execute // nothing registered yet: the first register reads it anyway
        if (osPushAllowed() == last.osPushAllowed) return@execute
        registerIfNeeded(periodic = false)
    }

    fun setCustomer(customerId: String) = executor.execute {
        val trimmed = customerId.trim()
        if (trimmed.isEmpty()) {
            ApptorLog.warn("Apptor.setCustomer: the customer id is empty; ignored (use Apptor.logout to unlink)")
            return@execute
        }
        if (trimmed.length > RequestQueue.Companion.Limits.CUSTOMER_ID) {
            ApptorLog.error("Apptor.setCustomer: the customer id is longer than ${RequestQueue.Companion.Limits.CUSTOMER_ID} characters; ignored")
            return@execute
        }
        if (!update("setCustomer") { it.copy(customerId = trimmed) }) return@execute
        registerIfNeeded(periodic = false)
    }

    fun setPushConsent(enabled: Boolean) = executor.execute {
        if (!update("setPushConsent") { it.copy(pushConsent = enabled) }) return@execute
        registerIfNeeded(periodic = false)
    }

    fun setPushToken(token: String, tokenType: String) = executor.execute {
        if (token.isEmpty()) {
            ApptorLog.warn("Apptor.setPushToken: the token is empty; ignored")
            return@execute
        }
        if (token.length > RequestQueue.Companion.Limits.TOKEN) {
            ApptorLog.error("Apptor.setPushToken: the token is longer than ${RequestQueue.Companion.Limits.TOKEN} characters; ignored")
            return@execute
        }
        if (!update("setPushToken") { it.copy(token = token, tokenType = tokenType) }) return@execute
        registerIfNeeded(periodic = false)
    }

    /**
     * Clears the customer and records the logout as owed, in one write, then
     * queues it. The device stays registered: once the logout is confirmed,
     * the current state (no customer, the app's own push consent) is
     * registered again.
     */
    fun logout() = executor.execute {
        if (!loadInputs()) {
            ApptorLog.warn("Apptor.logout: the saved push state cannot be read; ignored")
            return@execute
        }
        if (inputs.customerId == null && !inputs.pendingLogout && inputs.logoutInFlight == null) {
            ApptorLog.info("Apptor.logout: no customer is set; nothing to do")
            return@execute
        }
        if (!update("logout") { it.copy(customerId = null, pendingLogout = true) }) return@execute
        registerIfNeeded(periodic = false) // queues the owed logout first
    }

    /** Schedules a flush of whatever is queued (a push event). */
    fun flushSoon() = executor.execute { scheduleFlush() }

    /** The engine's clock (the phone's, outside tests). */
    fun now(): Long = deps.clock()

    fun shutdown() {
        executor.shutdown()
        authPool.shutdownNow()
    }

    // ---- Registering ----

    private fun loadInputs(): Boolean {
        if (inputsLoaded) return true
        try {
            inputs = store.load()
            inputsLoaded = true
        } catch (e: IOException) {
            ApptorLog.error("the saved push state cannot be read", e)
        }
        return inputsLoaded
    }

    private fun update(call: String, change: (StoredInputs) -> StoredInputs): Boolean {
        if (!loadInputs()) {
            ApptorLog.warn("Apptor.$call: the saved push state cannot be read; ignored")
            return false
        }
        inputs = change(inputs)
        store.save(inputs)
        return true
    }

    private fun currentState() = RegistrationState(
        token = inputs.token,
        tokenType = inputs.tokenType,
        customerId = inputs.customerId,
        pushConsent = inputs.pushConsent,
        osPushAllowed = osPushAllowed(),
        appVersion = appVersion(),
        sdkVersion = SDK_VERSION,
        osVersion = Build.VERSION.RELEASE ?: "unknown",
        locale = Locale.getDefault().toLanguageTag(),
        timezone = TimeZone.getDefault().id,
    )

    /** The same rule as drawing: app notifications on, POST_NOTIFICATIONS (33+), the Apptor channel not blocked. */
    private fun osPushAllowed(): Boolean = try {
        NotificationRenderer.osPushAllowed(context, options.notificationChannelId)
    } catch (e: Exception) {
        NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    /**
     * Queues the owed logout with the next seq. The flag is cleared only once
     * it is queued, so a storage failure or a crash before that leaves it
     * owed for the next call or the next launch.
     */
    private fun sendPendingLogout() {
        if (!inputs.pendingLogout) return
        val request = try {
            QueuedRequest.Logout(Installation.id(context), Installation.nextSeq(context))
        } catch (e: IOException) {
            ApptorLog.warn("Apptor.logout: the installation id is unavailable; the logout is kept and sent later")
            return
        }
        if (!queue.enqueue(request)) {
            ApptorLog.warn("Apptor.logout: the logout could not be queued; it is kept and sent later")
            return
        }
        inputs = inputs.copy(pendingLogout = false, logoutInFlight = request.seq)
        store.save(inputs)
        scheduleFlush()
    }

    /**
     * A logout recorded as in flight that is no longer queued went out, but
     * its answer was never handled (the process died first). Its outcome is
     * unknown, so it is owed again.
     */
    private fun recoverLostLogoutAnswer() {
        val seq = inputs.logoutInFlight ?: return
        val stillQueued = queue.pending().any { it is QueuedRequest.Logout && it.seq == seq }
        if (stillQueued) return
        inputs = inputs.copy(pendingLogout = true, logoutInFlight = null)
        store.save(inputs)
    }

    /** The logout [request] is settled: applied, resent once already, or refused for good. */
    private fun logoutConfirmed(request: QueuedRequest.Logout) {
        if (!loadInputs() || inputs.logoutInFlight != request.seq) return // a newer logout decides
        inputs = inputs.copy(logoutInFlight = null)
        store.save(inputs)
        registerIfNeeded(periodic = false, force = true)
    }

    /** [force]: register even when the state did not change (after a logout). */
    private fun registerIfNeeded(periodic: Boolean, force: Boolean = false) {
        if (!loadInputs()) return
        sendPendingLogout()
        if (inputs.pendingLogout || inputs.logoutInFlight != null) return // registers wait for the logout
        val state = currentState()
        if (state.token == null) {
            ApptorLog.debug("no push token yet; the register waits for Apptor.setPushToken")
            return
        }
        val id = try {
            Installation.id(context)
        } catch (e: IOException) {
            ApptorLog.error("the installation id is unavailable; the register is postponed", e)
            return
        }
        val changed = inputs.lastSentInstallationId != id ||
            inputs.lastSentTarget != target ||
            state.differsFrom(inputs.lastSent)
        val due = periodic && inputs.lastSentAt.let { last ->
            if (last == null) {
                true
            } else {
                val elapsed = deps.clock() - last
                elapsed >= RESEND_INTERVAL_MILLIS || elapsed < 0 // a clock moved back counts as due
            }
        }
        if (!changed && !due && !force) return
        enqueueRegister(id, state, isResync = false) { Installation.nextSeq(context) }
    }

    /** [nextSeq] returning null means a newer write decides: nothing is queued. */
    private fun enqueueRegister(id: UUID, state: RegistrationState, isResync: Boolean, nextSeq: () -> Long?) {
        val seq = try {
            nextSeq() ?: return
        } catch (e: IOException) {
            ApptorLog.error("the installation seq is unavailable; the register is postponed", e)
            return
        }
        if (!queue.enqueue(QueuedRequest.Register(id, seq, state, isResync))) return
        inputs = inputs.copy(lastSent = state, lastSentAt = deps.clock(), lastSentInstallationId = id, lastSentTarget = target)
        store.save(inputs)
        scheduleFlush()
    }

    private fun scheduleFlushIfQueued() {
        if (queue.pending().isNotEmpty()) scheduleFlush()
    }

    private fun scheduleFlush() {
        val direct = deps.flushExecutor
        if (direct != null) {
            direct.execute { QueueFlushWorker.flush(context, baseUrl, appKey) }
        } else {
            QueueFlushWorker.schedule(context, baseUrl, appKey)
        }
    }

    // ---- Sending (flush thread) ----

    /** The auth handler's token for a register, run with a timeout. Called on the flush thread. */
    private fun identityFor(request: QueuedRequest.Register): String? {
        val handler = options.authHandler ?: return null
        val customer = request.state.customerId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val future = try {
            authPool.submit(Callable { handler.identityToken(customer) })
        } catch (e: Exception) {
            return null // shut down
        }
        return try {
            future.get(deps.authTimeoutMillis, TimeUnit.MILLISECONDS)?.takeIf { it.isNotEmpty() }
        } catch (e: TimeoutException) {
            future.cancel(true)
            ApptorLog.warn("the auth handler did not answer within ${deps.authTimeoutMillis / 1000.0} s; the register is sent without an identity token")
            null
        } catch (e: ExecutionException) {
            ApptorLog.warn("the auth handler threw ${e.cause?.javaClass?.name}; the register is sent without an identity token")
            null
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        }
    }

    // ---- Answers (engine thread) ----

    private fun handleAnswer(request: QueuedRequest, body: JSONObject?) {
        if (!loadInputs()) return
        if (request is QueuedRequest.Logout) return handleLogoutAnswer(request, body)
        if (body == null) return
        when (request) {
            is QueuedRequest.Register -> {
                if (body.optString("identity") == "anonymous" && !request.state.customerId.isNullOrBlank()) {
                    ApptorLog.warn(
                        "a customer is set but the backend answered identity \"anonymous\": the auth handler returned " +
                            "no identity token, the token expired, or it was signed with a key this app does not know",
                    )
                }
                val stored = answeredSeq(body) ?: return
                if (!shouldResync(stored, request.seq, request.isResync, request.installationId)) return
                if (inputs.pendingLogout || inputs.logoutInFlight != null) return // the logout goes first; its register follows
                val state = currentState()
                if (state.token == null) return
                ApptorLog.info("register not applied (stored seq $stored, sent ${request.seq}); sending it again")
                enqueueRegister(request.installationId, state, isResync = true) {
                    Installation.resyncSeq(context, stored, request.seq)
                }
            }
            is QueuedRequest.Logout -> Unit
            is QueuedRequest.Event -> Unit
        }
    }

    /**
     * The answer to the logout in flight. A mismatch is resent once as a
     * logout; it can be, because no register was queued behind it, so it is
     * still the newest write. Anything else confirms it.
     */
    private fun handleLogoutAnswer(request: QueuedRequest.Logout, body: JSONObject?) {
        if (inputs.logoutInFlight != request.seq) return // a newer logout decides
        val stored = body?.let(::answeredSeq)
        if (stored != null && shouldResync(stored, request.seq, request.isResync, request.installationId)) {
            val seq = try {
                Installation.resyncSeq(context, stored, request.seq)
            } catch (e: IOException) {
                ApptorLog.error("the installation seq is unavailable; the logout was not sent again", e)
                null
            }
            if (seq != null) {
                val resend = QueuedRequest.Logout(request.installationId, seq, isResync = true)
                if (queue.enqueue(resend)) {
                    ApptorLog.info("logout not applied (stored seq $stored, sent ${request.seq}); sending it again")
                    inputs = inputs.copy(logoutInFlight = seq)
                    store.save(inputs)
                    scheduleFlush()
                    return
                }
            }
        }
        logoutConfirmed(request)
    }

    private fun answeredSeq(body: JSONObject): Long? {
        val value = body.opt("seq") as? Number ?: return null
        val seq = value.toLong()
        return seq.takeIf { it.toDouble() == value.toDouble() }
    }

    /** Any mismatch, once per original write, only for this installation, never past the maximum. */
    private fun shouldResync(stored: Long, sent: Long, isResync: Boolean, installation: UUID): Boolean {
        if (stored == sent || stored < 0 || isResync) return false
        val id = try {
            Installation.id(context)
        } catch (e: IOException) {
            return false
        }
        if (id != installation) return false
        if (stored >= MAX_SEQ) {
            ApptorLog.error("the backend's seq for this device is at its maximum; the write was not sent again")
            return false
        }
        return true
    }

    private fun appVersion(): String = try {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "unknown"
    } catch (e: PackageManager.NameNotFoundException) {
        "unknown"
    }

    companion object {
        const val SDK_VERSION = "0.1.1"
        const val RESEND_INTERVAL_MILLIS = 24 * 60 * 60 * 1000L

        /** The backend's `Number.MAX_SAFE_INTEGER` limit on `seq`. */
        const val MAX_SEQ = 9_007_199_254_740_991L
    }
}
