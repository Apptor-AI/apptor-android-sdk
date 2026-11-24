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
}
