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
        File(context.noBackupFilesDir, ReceiveConfig.FILE_NAME).delete()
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
    fun aFlushScheduledBeforeAnotherKeyWasInitializedSendsWithTheNewKey() {
        // A flush scheduled under the old key had not run when the app started
        // with another key (another environment): what it sends belongs there.
        ReceiveConfig.save(context, ReceiveConfig(baseUrl = server.url("/push/v1").toString(), appKey = "new-key"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        val stale = TestListenableWorkerBuilder<QueueFlushWorker>(context)
            .setInputData(QueueFlushWorker.inputData("https://old.invalid/push/v1", "old-key"))
            .build()

        assertEquals(ListenableWorker.Result.success(), stale.startWork().get())
        val sent = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("new-key", sent.getHeader("X-Apptor-App-Key"))
        assertTrue(RequestQueue(context).pending().isEmpty())
    }

    @Test
    fun aRetryAnswerMakesTheWorkerRetry() {
        server.enqueue(MockResponse().setResponseCode(503))
        assertEquals(ListenableWorker.Result.retry(), worker().startWork().get())
        assertEquals(1, RequestQueue(context).pending().size)
    }

    @Test
    fun aRateLimitedAnswerMakesTheWorkerRetryAndKeepsTheQueue() {
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "5"))
        assertEquals(ListenableWorker.Result.retry(), worker().startWork().get())
        assertEquals(1, RequestQueue(context).pending().size)
        // Inside the wait the next attempt sends nothing and retries again.
        assertEquals(ListenableWorker.Result.retry(), worker().startWork().get())
        assertEquals(1, server.requestCount)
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

    private fun testWorkManager(): WorkManager {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
        )
        return WorkManager.getInstance(context)
    }

    @Test
    fun schedulingAgainWhileAFlushHasNotStartedAddsNothing() {
        val workManager = testWorkManager()
        val baseUrl = server.url("/push/v1").toString()

        QueueFlushWorker.schedule(context, baseUrl, "key") // ENQUEUED, waiting for a network
        QueueFlushWorker.schedule(context, baseUrl, "key")
        QueueFlushWorker.schedule(context, baseUrl, "key")

        val info = workManager.getWorkInfosForUniqueWork(QueueFlushWorker.UNIQUE_NAME).get().single()
        assertEquals(WorkInfo.State.ENQUEUED, info.state)
        assertEquals(0, info.runAttemptCount)
    }

    @Test
    fun schedulingAgainBehindABlockedFlushAddsNothing() {
        val workManager = testWorkManager()
        val driver = WorkManagerTestInitHelper.getTestDriver(context)!!
        val baseUrl = server.url("/push/v1").toString()
        server.enqueue(MockResponse().setResponseCode(503))

        QueueFlushWorker.schedule(context, baseUrl, "key")
        val first = workManager.getWorkInfosForUniqueWork(QueueFlushWorker.UNIQUE_NAME).get().single()
        driver.setAllConstraintsMet(first.id) // 503: back in ENQUEUED with runAttemptCount 1
        QueueFlushWorker.schedule(context, baseUrl, "key") // BLOCKED behind it
        QueueFlushWorker.schedule(context, baseUrl, "key") // nothing: the BLOCKED one has not started
        QueueFlushWorker.schedule(context, baseUrl, "key")

        val infos = workManager.getWorkInfosForUniqueWork(QueueFlushWorker.UNIQUE_NAME).get()
        assertEquals(2, infos.size)
        assertEquals(1, infos.count { it.state == WorkInfo.State.BLOCKED })
    }

    @Test
    fun aColdWorkerWithoutTheSdkStartedHoldsDeviceWritesButSendsEvents() {
        QueueFlushWorker.hooks = null
        val state = RegistrationState("tok", "fcm_token", "c-1", true, true, "1", "0.1.0", "14", "en-US", "UTC")
        val id = UUID.randomUUID()
        val logout = QueuedRequest.Logout(id, 1)
        val register = QueuedRequest.Register(id, 2, state)
        RequestQueue(context).enqueue(logout)
        RequestQueue(context).enqueue(register)
        server.enqueue(MockResponse().setResponseCode(204))

        assertEquals(ListenableWorker.Result.success(), worker().startWork().get())

        assertEquals(1, server.requestCount)
        assertEquals("/push/v1/events", server.takeRequest().path)
        assertEquals(listOf(logout, register), RequestQueue(context).pending())
    }

    @Test
    fun aWorkerInAStartedProcessSendsRegistersWithTheHooksIdentity() {
        val state = RegistrationState("tok", "fcm_token", "c-1", true, true, "1", "0.1.0", "14", "en-US", "UTC")
        RequestQueue(context).enqueue(QueuedRequest.Register(UUID.randomUUID(), 1, state))
        QueueFlushWorker.hooks = QueueFlushWorker.Hooks(identity = { "jwt" }, onAnswer = { _, _ -> })
        try {
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"identity":"verified","seq":1}"""))
            server.enqueue(MockResponse().setResponseCode(204))
            assertEquals(ListenableWorker.Result.success(), worker().startWork().get())
            val register = server.takeRequest()
            assertEquals("/push/v1/devices", register.path)
            assertEquals("jwt", register.getHeader("X-Apptor-Identity"))
            assertTrue(RequestQueue(context).pending().isEmpty())
        } finally {
            QueueFlushWorker.hooks = null
        }
    }
}
