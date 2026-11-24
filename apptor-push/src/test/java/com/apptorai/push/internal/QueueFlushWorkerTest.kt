package com.apptorai.push.internal

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.BackoffPolicy
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.testing.TestListenableWorkerBuilder
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class QueueFlushWorkerTest {
    private lateinit var context: Context
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        File(context.noBackupFilesDir, RequestQueue.FILE_NAME).delete()
        server = MockWebServer()
        server.start()
        RequestQueue(context).enqueue(
            QueuedRequest.Event(UUID.randomUUID(), "received", UUID.randomUUID(), 1_700_000_000_000L),
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun worker() = TestListenableWorkerBuilder<QueueFlushWorker>(context)
        .setInputData(QueueFlushWorker.inputData(server.url("/push/v1").toString(), "key"))
        .build()

    @Test
    fun theRequestNeedsANetworkAndBacksOffExponentiallyFromThirtySeconds() {
        val request = QueueFlushWorker.request("https://api.example.com/push/v1", "key")
        assertEquals(NetworkType.CONNECTED, request.workSpec.constraints.requiredNetworkType)
        assertEquals(BackoffPolicy.EXPONENTIAL, request.workSpec.backoffPolicy)
        assertEquals(TimeUnit.SECONDS.toMillis(30), request.workSpec.backoffDelayDuration)
    }

    @Test
    fun aFlushThatGoesThroughSucceedsAndEmptiesTheQueue() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        assertEquals(ListenableWorker.Result.success(), worker().startWork().get())
        assertTrue(RequestQueue(context).pending().isEmpty())
    }

    @Test
    fun aRetryAnswerMakesTheWorkerRetry() {
        server.enqueue(MockResponse().setResponseCode(503))
        assertEquals(ListenableWorker.Result.retry(), worker().startWork().get())
        assertEquals(1, RequestQueue(context).pending().size)
    }

    @Test
    fun schedulingAgainUsesAppendOrReplace() {
        assertEquals(androidx.work.ExistingWorkPolicy.APPEND_OR_REPLACE, QueueFlushWorker.EXISTING_WORK_POLICY)
    }

    @Test
    fun schedulingWhileAFlushIsInBackoffKeepsThatBackoff() {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
        )
        val workManager = WorkManager.getInstance(context)
        val driver = WorkManagerTestInitHelper.getTestDriver(context)!!
        val baseUrl = server.url("/push/v1").toString()
        server.enqueue(MockResponse().setResponseCode(503))

        QueueFlushWorker.schedule(context, baseUrl, "key")
        val first = workManager.getWorkInfosForUniqueWork(QueueFlushWorker.UNIQUE_NAME).get().single()
        driver.setAllConstraintsMet(first.id)
        val retried = workManager.getWorkInfoById(first.id).get()!!
        assertEquals(WorkInfo.State.ENQUEUED, retried.state)
        assertEquals(1, retried.runAttemptCount) // now waiting out its backoff

        QueueFlushWorker.schedule(context, baseUrl, "key")

        val infos = workManager.getWorkInfosForUniqueWork(QueueFlushWorker.UNIQUE_NAME).get()
        val kept = infos.single { it.id == first.id }
        assertEquals(WorkInfo.State.ENQUEUED, kept.state)
        assertEquals(1, kept.runAttemptCount)
        assertEquals(WorkInfo.State.BLOCKED, infos.single { it.id != first.id }.state)
    }
}
