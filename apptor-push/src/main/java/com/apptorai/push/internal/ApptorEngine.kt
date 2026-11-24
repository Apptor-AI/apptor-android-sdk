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
 * - Push consent is off until the app turns it on.
 * - The identity token is asked for when a register is sent, not when it is
 *   queued, and only when a customer is set. It is never logged.
 * - Every device-write answer carries the device's stored seq. Above the seq
 *   sent: the write was stale. Below it: an unverified seq beyond the
 *   backend's window was refused. Either way the counter becomes stored+1 and
 *   the current state is sent once more, but only when the answered write is
 *   still the newest one ([Installation.resyncSeq]). Equal: applied.
 */
internal class ApptorEngine(
    context: Context,
    val appKey: String,
    val baseUrl: String,
    private val options: ApptorOptions,
    private val deps: EngineDependencies,
) {
    private val context = context.applicationContext
    val executor = SerialExecutor("apptor-push")
    private val store = EngineStore(this.context)
    private val queue = RequestQueue(this.context)
    private val authPool = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "apptor-push-auth").apply { isDaemon = true }
    }

    // Engine thread only.
    private var inputs = StoredInputs()
    private var inputsLoaded = false

    val hooks = QueueFlushWorker.Hooks(
        identity = ::identityFor,
        onAnswer = { request, body -> executor.execute { handleAnswer(request, body) } },
    )

    fun start() = executor.execute {
        loadInputs()
        scheduleFlush() // whatever a cold worker held back, or a previous launch left
        registerIfNeeded(periodic = true)
    }

    fun onForeground() = executor.execute {
        registerIfNeeded(periodic = true)
        scheduleFlush()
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
     * Queues the logout with the next seq and clears the customer. The device
     * stays registered: the current state (now without a customer, with the
     * app's own push consent) is registered again right after it.
     */
    fun logout() = executor.execute {
        if (!update("logout") { it.copy(customerId = null) }) return@execute
        val request = try {
            QueuedRequest.Logout(Installation.id(context), Installation.nextSeq(context))
        } catch (e: IOException) {
            ApptorLog.error("Apptor.logout: the installation id is unavailable; the logout is not sent", e)
            return@execute
        }
        if (queue.enqueue(request)) scheduleFlush()
        registerIfNeeded(periodic = false)
    }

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
        osPushAllowed = NotificationManagerCompat.from(context).areNotificationsEnabled(),
        appVersion = appVersion(),
        sdkVersion = SDK_VERSION,
        osVersion = Build.VERSION.RELEASE ?: "unknown",
        locale = Locale.getDefault().toLanguageTag(),
        timezone = TimeZone.getDefault().id,
    )

    private fun registerIfNeeded(periodic: Boolean) {
        if (!loadInputs()) return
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
        val changed = inputs.lastSentInstallationId != id || state.differsFrom(inputs.lastSent)
        val due = periodic && inputs.lastSentAt.let { last ->
            if (last == null) {
                true
            } else {
                val elapsed = deps.clock() - last
                elapsed >= RESEND_INTERVAL_MILLIS || elapsed < 0 // a clock moved back counts as due
            }
        }
        if (!changed && !due) return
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
        inputs = inputs.copy(lastSent = state, lastSentAt = deps.clock(), lastSentInstallationId = id)
        store.save(inputs)
        scheduleFlush()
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
        if (body == null || !loadInputs()) return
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
                val state = currentState()
                if (state.token == null) return
                ApptorLog.info("register not applied (stored seq $stored, sent ${request.seq}); sending it again")
                enqueueRegister(request.installationId, state, isResync = true) {
                    Installation.resyncSeq(context, stored, request.seq)
                }
            }
            is QueuedRequest.Logout -> {
                val stored = answeredSeq(body) ?: return
                if (!shouldResync(stored, request.seq, request.isResync, request.installationId)) return
                ApptorLog.info("logout not applied (stored seq $stored, sent ${request.seq}); sending it again")
                val seq = try {
                    Installation.resyncSeq(context, stored, request.seq) ?: return // a newer write decides
                } catch (e: IOException) {
                    ApptorLog.error("the installation seq is unavailable; the logout was not sent again", e)
                    return
                }
                if (!queue.enqueue(QueuedRequest.Logout(request.installationId, seq, isResync = true))) return
                scheduleFlush()
                // The resent logout replaced any register queued behind it and
                // clears the device again: register the current state after it.
                val state = currentState()
                if (state.token == null) return
                enqueueRegister(request.installationId, state, isResync = true) { Installation.nextSeq(context) }
            }
            is QueuedRequest.Event -> Unit
        }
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
        const val SDK_VERSION = "0.1.0"
        const val RESEND_INTERVAL_MILLIS = 24 * 60 * 60 * 1000L

        /** The backend's `Number.MAX_SAFE_INTEGER` limit on `seq`. */
        const val MAX_SEQ = 9_007_199_254_740_991L
    }
}
