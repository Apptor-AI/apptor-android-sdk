package com.apptorai.push.internal

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Flushes the [RequestQueue] in the background. One-time unique work, run
 * only with a network, retried with exponential backoff from 30 s while the
 * queue answers Retry. A 429 or 503 carrying `Retry-After` also holds the
 * queue: retries inside that wait send nothing (see [RequestQueue]).
 *
 * The app key and base URL travel in the work's input data, so a worker
 * WorkManager starts in a fresh process (before `Apptor.initialize`) can
 * still send. What it cannot have there is the app's auth handler (the
 * identity token is minted fresh, never stored) or the SDK to act on the
 * answer (a seq resync, or the register that must follow a logout), so
 * such a cold worker holds every register and logout back and sends only
 * events; `initialize` schedules a flush that sends the rest.
 */
internal class QueueFlushWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        // The last initialize's key and URL win over the ones this work was
        // scheduled with: a flush scheduled under an older key that had not run
        // yet must not send another environment's requests with that key.
        val latest = ReceiveConfig.load(applicationContext)
        val baseUrl = latest.baseUrl ?: inputData.getString(KEY_BASE_URL) ?: return Result.failure()
        val appKey = latest.appKey ?: inputData.getString(KEY_APP_KEY) ?: return Result.failure()
        if (hooks == null) ApptorLog.adoptSavedLevel(applicationContext) // a cold process: the app's last log level
        val result = flush(applicationContext, baseUrl, appKey) { isStopped }
        return if (result.retryLater) Result.retry() else Result.success()
    }

    /**
     * What the started SDK gives every flush in its process: the identity
     * token for a register (asked for right before it is sent) and the
     * answers to device writes.
     */
    class Hooks(
        val identity: (QueuedRequest.Register) -> String?,
        val onAnswer: (QueuedRequest, JSONObject?) -> Unit,
        val onDropped: (QueuedRequest) -> Unit = {},
    )

    companion object {
        const val UNIQUE_NAME = "apptor-push-queue-flush"
        const val BACKOFF_SECONDS = 30L
        private const val KEY_BASE_URL = "baseUrl"
        private const val KEY_APP_KEY = "appKey"

        /** Null in a process where `Apptor.initialize` has not run: flushes then hold registers back. */
        @Volatile
        var hooks: Hooks? = null

        /** One flush of the queue, from the worker or (tests) directly. Blocking. */
        fun flush(context: Context, baseUrl: String, appKey: String, isStopped: () -> Boolean = { false }): FlushResult {
            val current = hooks
            val result = RequestQueue(context).flush(
                api = ApiClient(baseUrl, appKey),
                identity = { current?.identity?.invoke(it) },
                onAnswer = current?.onAnswer,
                isStopped = isStopped,
                holdDeviceWrites = current == null,
                onDropped = current?.onDropped,
            )
            if (result.heldDeviceWrites) {
                ApptorLog.info("push device writes kept queued until Apptor.initialize runs in this process")
            }
            return result
        }

        fun inputData(baseUrl: String, appKey: String): Data =
            workDataOf(KEY_BASE_URL to baseUrl, KEY_APP_KEY to appKey)

        fun request(baseUrl: String, appKey: String): OneTimeWorkRequest =
            OneTimeWorkRequestBuilder<QueueFlushWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_SECONDS, TimeUnit.SECONDS)
                .setInputData(inputData(baseUrl, appKey))
                .build()

        /**
         * APPEND_OR_REPLACE: a flush that is running or waiting out its backoff
         * is left alone (its backoff is honoured, a running one is not
         * cancelled), and the new one runs after it, so whatever was just
         * queued still gets a flush. A finished, failed or cancelled chain is
         * replaced.
         */
        val EXISTING_WORK_POLICY = ExistingWorkPolicy.APPEND_OR_REPLACE

        /**
         * Schedules a flush to run after any flush already scheduled, unless
         * the chain already holds one that has not started (BLOCKED, or
         * ENQUEUED and never run): that one reads the queue when it runs, so
         * it sends what was just queued too, and the chain does not grow by
         * one item per call. Blocks briefly on WorkManager's database: call
         * it off the main thread.
         */
        fun schedule(context: Context, baseUrl: String, appKey: String) {
            val workManager = WorkManager.getInstance(context)
            val pending = try {
                workManager.getWorkInfosForUniqueWork(UNIQUE_NAME).get()
            } catch (e: Exception) {
                ApptorLog.warn("push flush chain unreadable, scheduling anyway", e)
                emptyList()
            }
            if (pending.any { it.notStarted() }) return
            workManager.enqueueUniqueWork(UNIQUE_NAME, EXISTING_WORK_POLICY, request(baseUrl, appKey))
        }

        private fun WorkInfo.notStarted() =
            state == WorkInfo.State.BLOCKED || (state == WorkInfo.State.ENQUEUED && runAttemptCount == 0)
    }
}
