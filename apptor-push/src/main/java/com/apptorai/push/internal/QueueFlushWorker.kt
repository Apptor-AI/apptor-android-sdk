package com.apptorai.push.internal

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Flushes the [RequestQueue] in the background. One-time unique work, run
 * only with a network, retried with exponential backoff from 30 s while the
 * queue answers Retry.
 */
internal class QueueFlushWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val baseUrl = inputData.getString(KEY_BASE_URL) ?: return Result.failure()
        val appKey = inputData.getString(KEY_APP_KEY) ?: return Result.failure()
        val result = RequestQueue(applicationContext).flush(
            api = ApiClient(baseUrl, appKey),
            identity = { identityProvider?.invoke(it) },
            onAnswer = onAnswer,
            isStopped = { isStopped },
        )
        return if (result.retryLater) Result.retry() else Result.success()
    }

    companion object {
        const val UNIQUE_NAME = "apptor-push-queue-flush"
        const val BACKOFF_SECONDS = 30L
        private const val KEY_BASE_URL = "baseUrl"
        private const val KEY_APP_KEY = "appKey"

        /** Set by the SDK at start: the identity token to send with a register. */
        @Volatile
        var identityProvider: ((QueuedRequest.Register) -> String?)? = null

        /** Set by the SDK at start: told about each device write that went through. */
        @Volatile
        var onAnswer: ((QueuedRequest, JSONObject?) -> Unit)? = null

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

        /** Schedules a flush to run after any flush already scheduled. */
        fun schedule(context: Context, baseUrl: String, appKey: String) {
            WorkManager.getInstance(context)
                .enqueueUniqueWork(UNIQUE_NAME, EXISTING_WORK_POLICY, request(baseUrl, appKey))
        }
    }
}
