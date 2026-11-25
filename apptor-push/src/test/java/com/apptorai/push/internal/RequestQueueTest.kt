package com.apptorai.push.internal

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
class RequestQueueTest {
    private lateinit var context: Context
    private lateinit var queue: RequestQueue
    private val installationId = UUID.fromString("0f8fad5b-d9cb-469f-a165-70867728950e")

    private data class Sent(val path: String, val body: JSONObject, val identity: String?)

    private class FakeSender(var answer: (String) -> ApiResult = { ApiResult.Ok(null) }) : RequestSender {
        val sent = mutableListOf<Sent>()
        override fun post(path: String, body: JSONObject, identity: String?): ApiResult {
            sent += Sent(path, JSONObject(body.toString()), identity)
            return answer(path)
        }
    }

    private fun state(appVersion: String = "1.0", pushConsent: Boolean = true) = RegistrationState(
        token = "tok",
        tokenType = "fcm_token",
        customerId = "c-1",
        pushConsent = pushConsent,
        osPushAllowed = true,
        appVersion = appVersion,
        sdkVersion = "0.1.0",
        osVersion = "14",
        locale = "en-US",
        timezone = "Europe/Paris",
    )

    private fun register(seq: Long, s: RegistrationState = state()) =
        QueuedRequest.Register(installationId, seq, s)

    private fun event(n: Int) = QueuedRequest.Event(
        installationId = installationId,
        type = "received",
        deliveryId = UUID(0, n.toLong()),
        atMillis = 1_700_000_000_000L + n,
    )

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        File(context.noBackupFilesDir, RequestQueue.FILE_NAME).delete()
        queue = RequestQueue(context)
    }

    @Test
    fun threeRegistersFlushAsOneCarryingTheNewestStateAndHighestSeq() {
        queue.enqueue(register(1, state(appVersion = "1.0")))
        queue.enqueue(register(3, state(appVersion = "3.0")))
        assertFalse("an older register is not queued", queue.enqueue(register(2, state(appVersion = "2.0"))))
        assertEquals(1, queue.pending().size)

        val sender = FakeSender { ApiResult.Ok(JSONObject("""{"identity":"id-token","seq":3}""")) }
        val result = queue.flush(sender)

        assertEquals(1, sender.sent.size)
        val body = sender.sent.single().body
        assertEquals("devices", sender.sent.single().path)
        assertEquals(3L, body.getLong("seq"))
        assertEquals("3.0", body.getString("appVersion"))
        assertEquals(1, result.sent)
        assertFalse(result.retryLater)
        assertEquals("id-token", result.registerAnswer?.getString("identity"))
        assertTrue(queue.pending().isEmpty())
    }

    @Test
    fun registerBodyIsExactlyTheBackendContract() {
        queue.enqueue(register(7))
        val sender = FakeSender()
        queue.flush(sender, identity = { "ident" })
        val sent = sender.sent.single()
        assertEquals("ident", sent.identity)
        assertEquals(
            setOf(
                "installationId", "seq", "platform", "token", "tokenType", "customerId", "pushConsent",
                "osPushAllowed", "appVersion", "sdkVersion", "osVersion", "locale", "timezone",
            ),
            sent.body.keys().asSequence().toSet(),
        )
        assertEquals("0f8fad5b-d9cb-469f-a165-70867728950e", sent.body.getString("installationId"))
        assertEquals("android", sent.body.getString("platform"))
        assertEquals("fcm_token", sent.body.getString("tokenType"))
        assertTrue(sent.body.getBoolean("pushConsent"))
    }

    @Test
    fun retryKeepsTheQueue() {
        queue.enqueue(register(1))
        queue.enqueue(event(1))
        val sender = FakeSender { ApiResult.Retry }
        val result = queue.flush(sender)
        assertTrue(result.retryLater)
        assertEquals(1, sender.sent.size) // stopped at the first Retry
        assertEquals(2, queue.pending().size)
        // Survives a new queue instance (a new process).
        assertEquals(2, RequestQueue(context).pending().size)
    }

    @Test
    fun aRateLimitedAnswerKeepsEverythingAndNothingIsSentBeforeItsRetryAfter() {
        var now = 1_700_000_000_000L
        queue = RequestQueue(context) { now }
        queue.enqueue(register(1))
        queue.enqueue(event(1))

        val limited = FakeSender { ApiResult.RetryAfter(120) }
        val first = queue.flush(limited)
        assertTrue(first.retryLater)
        assertEquals(0, first.dropped)
        assertEquals(120_000L, first.retryAfterMillis)
        assertEquals(1, limited.sent.size)
        assertEquals(2, queue.pending().size)

        now += 60_000
        val early = FakeSender()
        val second = queue.flush(early)
        assertTrue("still inside the Retry-After wait", second.retryLater)
        assertTrue(early.sent.isEmpty())
        assertEquals(60_000L, second.retryAfterMillis)
        assertEquals(2, queue.pending().size)

        now += 60_000
        val later = FakeSender()
        val third = queue.flush(later)
        assertFalse(third.retryLater)
        assertEquals(2, later.sent.size)
        assertTrue(queue.pending().isEmpty())
    }

    @Test
    fun theRetryAfterWaitHoldsInANewProcess() {
        val now = 1_700_000_000_000L
        queue = RequestQueue(context) { now }
        queue.enqueue(event(1))
        queue.flush(FakeSender { ApiResult.RetryAfter(30) })

        val sender = FakeSender()
        val result = RequestQueue(context) { now + 10_000 }.flush(sender)
        assertTrue(result.retryLater)
        assertTrue(sender.sent.isEmpty())
    }

    @Test
    fun aClockMovedBackNeverHoldsTheQueueLongerThanTheCap() {
        val now = 1_700_000_000_000L
        queue = RequestQueue(context) { now }
        queue.enqueue(event(1))
        queue.flush(FakeSender { ApiResult.RetryAfter(60) })

        val sender = FakeSender()
        val result = RequestQueue(context) { now - 2 * 3_600_000L }.flush(sender)
        assertFalse(result.retryLater)
        assertEquals(1, sender.sent.size)
    }

    @Test
    fun aPlainRetryAfterARateLimitDoesNotExtendTheWait() {
        var now = 1_700_000_000_000L
        queue = RequestQueue(context) { now }
        queue.enqueue(event(1))
        queue.flush(FakeSender { ApiResult.RetryAfter(10) })
        now += 10_000
        assertNull(queue.flush(FakeSender { ApiResult.Retry }).retryAfterMillis)
        now += 1
        val sender = FakeSender()
        assertFalse(queue.flush(sender).retryLater)
        assertEquals(1, sender.sent.size)
    }

    @Test
    fun dropRemovesTheRequest() {
        queue.enqueue(register(1))
        val result = queue.flush(FakeSender { ApiResult.Drop })
        assertEquals(1, result.dropped)
        assertFalse(result.retryLater)
        assertTrue(queue.pending().isEmpty())
    }

    @Test
    fun sixHundredEventsKeepTheNewestFiveHundred() {
        (1..600).forEach { queue.enqueue(event(it)) }
        val pending = queue.pending().filterIsInstance<QueuedRequest.Event>()
        assertEquals(500, pending.size)
        assertEquals(UUID(0, 101), pending.first().deliveryId)
        assertEquals(UUID(0, 600), pending.last().deliveryId)
    }

    @Test
    fun eventsGoOutInOrderInBatchesOfFifty() {
        (1..120).forEach { queue.enqueue(event(it)) }
        val sender = FakeSender()
        val result = queue.flush(sender)
        assertEquals(listOf(50, 50, 20), sender.sent.map { it.body.getJSONArray("events").length() })
        assertTrue(sender.sent.all { it.path == "events" && it.identity == null })
        val first = sender.sent.first().body.getJSONArray("events").getJSONObject(0)
        assertEquals(setOf("installationId", "type", "deliveryId", "at"), first.keys().asSequence().toSet())
        assertEquals("00000000-0000-0000-0000-000000000001", first.getString("deliveryId"))
        assertEquals("2023-11-14T22:13:20.001Z", first.getString("at"))
        assertEquals(120, result.sent)
        assertTrue(queue.pending().isEmpty())
    }

    @Test
    fun deviceWritesGoBeforeEventsAndLogoutHasItsOwnPath() {
        queue.enqueue(event(1))
        queue.enqueue(register(1))
        queue.enqueue(QueuedRequest.Logout(installationId, 2))
        val sender = FakeSender()
        queue.flush(sender)
        // The logout (seq 2) replaced the older register.
        assertEquals(
            listOf("devices/0f8fad5b-d9cb-469f-a165-70867728950e/logout", "events"),
            sender.sent.map { it.path },
        )
        assertEquals(JSONObject().put("seq", 2L).toString(), sender.sent.first().body.toString())
        assertNull(sender.sent.first().identity)
    }

    @Test
    fun textFieldsAreClampedToTheBackendMaxima() {
        val long = state().copy(
            appVersion = "a".repeat(40),
            sdkVersion = "s".repeat(40),
            osVersion = "o".repeat(40),
            locale = "l".repeat(40),
            timezone = "t".repeat(70),
        )
        assertTrue(queue.enqueue(register(1, long)))
        val sender = FakeSender()
        queue.flush(sender)
        val body = sender.sent.single().body
        assertEquals(32, body.getString("appVersion").length)
        assertEquals(32, body.getString("sdkVersion").length)
        assertEquals(32, body.getString("osVersion").length)
        assertEquals(35, body.getString("locale").length)
        assertEquals(64, body.getString("timezone").length)
    }

    @Test
    fun clampNeverSplitsASurrogatePair() {
        val value = "a".repeat(31) + "😀" // 33 UTF-16 units
        assertEquals("a".repeat(31), RequestQueue.clamp(value, 32))
    }

    @Test
    fun anOverLongCustomerIdIsRefusedNotTruncated() {
        assertFalse(queue.enqueue(register(1, state().copy(customerId = "c".repeat(256)))))
        assertTrue(queue.pending().isEmpty())
        assertTrue(queue.enqueue(register(2, state().copy(customerId = "c".repeat(255)))))
    }

    @Test
    fun aBlankCustomerIdIsSentAsNone() {
        queue.enqueue(register(1, state().copy(customerId = "  ")))
        val sender = FakeSender()
        queue.flush(sender)
        assertFalse(sender.sent.single().body.has("customerId"))
    }

    @Test
    fun aRegisterWithoutTokenOrWithAnUnknownTokenTypeIsRefused() {
        assertFalse(queue.enqueue(register(1, state().copy(token = null))))
        assertFalse(queue.enqueue(register(1, state().copy(tokenType = "apns"))))
        assertTrue(queue.enqueue(register(1, state().copy(tokenType = "fid"))))
    }

    @Test
    fun aCorruptQueueFileStartsEmpty() {
        File(context.noBackupFilesDir, RequestQueue.FILE_NAME).apply { parentFile?.mkdirs(); writeText("[oops") }
        assertTrue(queue.pending().isEmpty())
        assertTrue(queue.enqueue(event(1)))
        assertEquals(1, queue.pending().size)
    }

    @Test
    fun okAnswersAreReportedForDeviceWrites() {
        queue.enqueue(register(4))
        val answers = mutableListOf<Pair<QueuedRequest, JSONObject?>>()
        queue.flush(
            FakeSender { ApiResult.Ok(JSONObject("""{"identity":"x","seq":9}""")) },
            onAnswer = { request, body -> answers += request to body },
        )
        assertEquals(9L, answers.single().second?.getLong("seq"))
        assertEquals(4L, (answers.single().first as QueuedRequest.Register).seq)
    }

    private fun queueFile() = File(context.noBackupFilesDir, RequestQueue.FILE_NAME)

    @Test
    fun anUnreadableQueueFileIsNeverOverwrittenByEnqueue() {
        queue.enqueue(event(1))
        val before = queueFile().readText()
        assertTrue(queueFile().setReadable(false))
        try {
            assertFalse(queue.enqueue(event(2)))
        } finally {
            queueFile().setReadable(true)
        }
        assertEquals(before, queueFile().readText())
    }

    @Test
    fun anUnreadableQueueFileMakesFlushRetryLaterWithoutSending() {
        queue.enqueue(event(1))
        assertTrue(queueFile().setReadable(false))
        val sender = FakeSender()
        val result = try {
            queue.flush(sender)
        } finally {
            queueFile().setReadable(true)
        }
        assertTrue(result.retryLater)
        assertTrue(sender.sent.isEmpty())
        assertEquals(1, queue.pending().size)
    }

    @Test
    fun aNewerRegisterEnqueuedWhileTheOlderIsInFlightIsSentNextAndOnlyItIsAnswered() {
        queue.enqueue(register(1, state(appVersion = "1.0")))
        val answers = mutableListOf<Long>()
        var calls = 0
        val sender = FakeSender {
            calls++
            if (calls == 1) assertTrue(queue.enqueue(register(2, state(appVersion = "2.0"))))
            ApiResult.Ok(JSONObject().put("identity", "x").put("seq", calls.toLong()))
        }
        val result = queue.flush(sender, onAnswer = { request, _ -> answers += (request as QueuedRequest.Register).seq })
        assertEquals(listOf(1L, 2L), sender.sent.map { it.body.getLong("seq") })
        assertEquals("2.0", sender.sent.last().body.getString("appVersion"))
        // seq 1 was replaced in the file while in flight: its answer is not reported.
        assertEquals(listOf(2L), answers)
        assertEquals(2, result.sent)
        assertTrue(queue.pending().isEmpty())
    }

    @Test
    fun aDeviceWriteReplacedByALogoutWhileInFlightIsNotAnswered() {
        queue.enqueue(register(1))
        val answers = mutableListOf<QueuedRequest>()
        var calls = 0
        val sender = FakeSender {
            calls++
            if (calls == 1) assertTrue(queue.enqueue(QueuedRequest.Logout(installationId, 2)))
            ApiResult.Ok(JSONObject().put("seq", calls.toLong()))
        }
        queue.flush(sender, onAnswer = { request, _ -> answers += request })
        assertEquals(listOf("devices", "devices/0f8fad5b-d9cb-469f-a165-70867728950e/logout"), sender.sent.map { it.path })
        assertEquals(listOf<QueuedRequest>(QueuedRequest.Logout(installationId, 2)), answers)
    }

    @Test
    fun eventsTrimmedWhileTheirBatchIsInFlightLoseNothingBeyondTheCap() {
        (1..500).forEach { queue.enqueue(event(it)) }
        var calls = 0
        val sender = FakeSender {
            calls++
            // 30 more while the first batch (1..50) is in flight: the cap trims 1..30,
            // which are exactly the in-flight ones, so all 530 still go out once.
            if (calls == 1) (501..530).forEach { queue.enqueue(event(it)) }
            ApiResult.Ok(null)
        }
        val result = queue.flush(sender)
        val delivered = sender.sent.flatMap { sent ->
            val events = sent.body.getJSONArray("events")
            (0 until events.length()).map { UUID.fromString(events.getJSONObject(it).getString("deliveryId")) }
        }
        assertEquals((1..530).map { UUID(0, it.toLong()) }, delivered)
        assertTrue(sender.sent.all { it.body.getJSONArray("events").length() <= 50 })
        assertEquals(530, result.sent)
        assertTrue(queue.pending().isEmpty())
    }

    @Test
    fun aRegisterBelowAQueuedLogoutIsRefusedAndOneAboveItIsQueuedAfterIt() {
        assertTrue(queue.enqueue(QueuedRequest.Logout(installationId, 5)))
        assertFalse(queue.enqueue(register(3)))
        assertFalse(queue.enqueue(register(5)))
        assertTrue(queue.enqueue(register(6)))
        val sender = FakeSender()
        queue.flush(sender)
        assertEquals(listOf(5L, 6L), sender.sent.map { it.body.getLong("seq") })
    }

    @Test
    fun aRegisterBelowALogoutInFlightIsRefused() {
        queue.enqueue(QueuedRequest.Logout(installationId, 5))
        var refused: Boolean? = null
        val sender = FakeSender {
            if (refused == null) refused = !queue.enqueue(register(4))
            ApiResult.Ok(null)
        }
        queue.flush(sender)
        assertEquals(true, refused)
        assertEquals(1, sender.sent.size)
        assertTrue(queue.pending().isEmpty())
    }

    @Test
    fun holdingDeviceWritesSendsOnlyEvents() {
        queue.enqueue(QueuedRequest.Logout(installationId, 1))
        queue.enqueue(register(2))
        queue.enqueue(event(1))
        val sender = FakeSender()

        val result = queue.flush(sender, holdDeviceWrites = true)

        assertEquals(listOf("events"), sender.sent.map { it.path })
        assertTrue(result.heldDeviceWrites)
        assertFalse(result.retryLater)
        assertEquals(listOf(QueuedRequest.Logout(installationId, 1), register(2)), queue.pending())
    }

    @Test
    fun aDroppedDeviceWriteIsReported() {
        queue.enqueue(QueuedRequest.Logout(installationId, 1))
        val dropped = mutableListOf<QueuedRequest>()
        queue.flush(FakeSender { ApiResult.Drop }, onDropped = { dropped += it })
        assertEquals(listOf<QueuedRequest>(QueuedRequest.Logout(installationId, 1)), dropped)
    }

    @Test
    fun theResyncFlagSurvivesTheQueueFile() {
        queue.enqueue(QueuedRequest.Register(installationId, 4, state(), isResync = true))
        assertEquals(true, (RequestQueue(context).pending().single() as QueuedRequest.Register).isResync)
        File(context.noBackupFilesDir, RequestQueue.FILE_NAME).delete()
        queue.enqueue(QueuedRequest.Logout(installationId, 5, isResync = true))
        assertEquals(true, (RequestQueue(context).pending().single() as QueuedRequest.Logout).isResync)
    }
}
