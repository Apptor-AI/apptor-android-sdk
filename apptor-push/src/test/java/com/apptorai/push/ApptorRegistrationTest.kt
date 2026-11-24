package com.apptorai.push

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import com.apptorai.push.internal.EngineDependencies
import com.apptorai.push.internal.EngineStore
import com.apptorai.push.internal.Installation
import com.apptorai.push.internal.RequestQueue
import com.apptorai.push.internal.SerialExecutor
import com.google.firebase.messaging.RemoteMessage
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLog
import java.io.File

@RunWith(RobolectricTestRunner::class)
class ApptorRegistrationTest {
    private data class Sent(val path: String, val body: JSONObject, val request: RecordedRequest)

    private lateinit var context: Context
    private lateinit var server: MockWebServer
    private val sent = mutableListOf<Sent>()
    private var now = 1_700_000_000_000L

    /** What the server answers a device write; by default it applies it and echoes its seq. */
    @Volatile
    private var answer: (Sent) -> MockResponse = { ok(it.body.optLong("seq"), "verified") }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        listOf(Installation.FILE_NAME, RequestQueue.FILE_NAME, EngineStore.FILE_NAME)
            .forEach { File(context.noBackupFilesDir, it).delete() }
        ShadowLog.reset()
        Apptor.resetForTesting()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val text = request.body.clone().readUtf8()
                val record = Sent(request.path!!.removePrefix("/push/v1/"), JSONObject(text.ifEmpty { "{}" }), request)
                synchronized(sent) { sent += record }
                return if (record.path == "events") MockResponse().setResponseCode(204) else answer(record)
            }
        }
        server.start()
        Apptor.testDependencies = EngineDependencies(
            clock = { now },
            authTimeoutMillis = 300,
            flushExecutor = SerialExecutor("apptor-test-flush"),
        )
    }

    @After
    fun tearDown() {
        Apptor.resetForTesting()
        server.shutdown()
    }

    private fun ok(seq: Long, identity: String) =
        MockResponse().setResponseCode(200).setBody(JSONObject().put("identity", identity).put("seq", seq).toString())

    private fun init(auth: ApptorAuthHandler? = null) {
        Apptor.initialize(context, "app-key", ApptorOptions(baseUrl = server.url("/push/v1").toString(), authHandler = auth))
        idle()
    }

    private fun idle() = Apptor.awaitIdleForTesting()

    private fun registers() = synchronized(sent) { sent.filter { it.path == "devices" } }

    private fun warnings(containing: String) =
        ShadowLog.getLogsForTag("ApptorPush").filter { it.type == Log.WARN && it.msg.contains(containing) }

    private fun errors(containing: String) =
        ShadowLog.getLogsForTag("ApptorPush").filter { it.type == Log.ERROR && it.msg.contains(containing) }

    // ---- The brief's cases ----

    @Test
    fun setCustomerWithAnAuthHandlerSendsTheIdentityHeaderAndNeverAuthorization() {
        init(auth = { customer -> if (customer == "C1") "jwt" else null })
        Apptor.setPushToken("tok")
        idle()
        Apptor.setCustomer("C1")
        idle()

        val withCustomer = registers().last()
        assertEquals("C1", withCustomer.body.getString("customerId"))
        assertEquals("jwt", withCustomer.request.getHeader("X-Apptor-Identity"))
        assertEquals("app-key", withCustomer.request.getHeader("X-Apptor-App-Key"))
        assertNull(withCustomer.request.getHeader("Authorization"))
        // The anonymous register before it asked for no identity.
        assertNull(registers().first().request.getHeader("X-Apptor-Identity"))
    }

    @Test
    fun withoutAnAuthHandlerNoIdentityHeaderIsSent() {
        init()
        Apptor.setPushToken("tok")
        Apptor.setCustomer("C1")
        idle()

        val last = registers().last()
        assertEquals("C1", last.body.getString("customerId"))
        assertNull(last.request.getHeader("X-Apptor-Identity"))
        assertNull(last.request.getHeader("Authorization"))
    }

    @Test
    fun theFirstRegisterBeforeSetPushConsentSendsPushConsentFalse() {
        init()
        Apptor.setPushToken("tok")
        idle()

        val only = registers().single()
        assertFalse(only.body.getBoolean("pushConsent"))
        assertEquals("tok", only.body.getString("token"))
        assertEquals("fcm_token", only.body.getString("tokenType"))
        assertEquals("android", only.body.getString("platform"))
        assertTrue(only.body.has("osPushAllowed"))
        assertEquals(Installation.id(context).toString(), only.body.getString("installationId"))
    }

    @Test
    fun setPushConsentFalseAfterTrueSendsFalseWithAHigherSeq() {
        init()
        // Idle between calls: registers queued together collapse into the newest.
        Apptor.setPushToken("tok")
        idle()
        Apptor.setPushConsent(true)
        idle()
        Apptor.setPushConsent(false)
        idle()

        val all = registers()
        assertEquals(listOf(false, true, false), all.map { it.body.getBoolean("pushConsent") })
        val seqs = all.map { it.body.getLong("seq") }
        assertEquals(seqs.sorted(), seqs)
        assertEquals(seqs.size, seqs.toSet().size)
    }

    @Test
    fun anUnchangedSetPushConsentSendsNothing() {
        init()
        Apptor.setPushToken("tok")
        Apptor.setPushConsent(false)
        idle()
        assertEquals(1, registers().size)
    }

    @Test
    fun twoIdenticalSetPushTokenCallsSendOneRequest() {
        init()
        Apptor.setPushToken("tok")
        idle()
        Apptor.setPushToken("tok")
        idle()
        assertEquals(1, registers().size)
    }

    @Test
    fun aFidTokenIsSentAsTokenTypeFid() {
        init()
        Apptor.setPushToken("fid-1", TokenType.FID)
        idle()
        assertEquals("fid", registers().single().body.getString("tokenType"))
    }

    @Test
    fun anAnonymousAnswerWithACustomerSetLogsOneWarning() {
        answer = { ok(it.body.optLong("seq"), "anonymous") }
        init()
        Apptor.setPushToken("tok") // anonymous with no customer: no warning
        idle()
        assertEquals(0, warnings("anonymous").size)

        Apptor.setCustomer("C1")
        idle()
        assertEquals(1, warnings("anonymous").size)
    }

    @Test
    fun logoutHitsTheLogoutPathWithTheNextSeqAndReRegistersAnonymouslyKeepingConsent() {
        init()
        Apptor.setPushToken("tok")
        Apptor.setPushConsent(true)
        Apptor.setCustomer("C1")
        idle()
        val lastRegisterSeq = registers().last().body.getLong("seq")

        Apptor.logout()
        idle()

        val id = Installation.id(context).toString()
        val logout = synchronized(sent) { sent.single { it.path.endsWith("/logout") } }
        assertEquals("devices/$id/logout", logout.path)
        assertEquals(lastRegisterSeq + 1, logout.body.getLong("seq"))
        assertNull(logout.request.getHeader("X-Apptor-Identity"))

        val after = registers().last()
        assertTrue(after.body.getLong("seq") > logout.body.getLong("seq"))
        assertFalse(after.body.has("customerId"))
        assertTrue(after.body.getBoolean("pushConsent"))
    }

    @Test
    fun callsBeforeInitializeSendNothingAndDoNotThrow() {
        Apptor.setCustomer("C1")
        Apptor.setPushConsent(true)
        Apptor.setPushToken("tok")
        Apptor.logout()
        Thread.sleep(100)
        assertEquals(0, server.requestCount)
        assertTrue(warnings("before Apptor.initialize").size >= 4)
    }

    // ---- Auth handler ----

    @Test
    fun anAuthHandlerThatTimesOutSendsWithoutIdentityAndWarns() {
        init(auth = { Thread.sleep(2_000); "late" })
        Apptor.setPushToken("tok")
        Apptor.setCustomer("C1")
        idle()

        val last = registers().last()
        assertEquals("C1", last.body.getString("customerId"))
        assertNull(last.request.getHeader("X-Apptor-Identity"))
        assertEquals(1, warnings("auth handler").size)
    }

    @Test
    fun anAuthHandlerThatThrowsSendsWithoutIdentityAndWarns() {
        init(auth = { throw IllegalStateException("boom") })
        Apptor.setPushToken("tok")
        Apptor.setCustomer("C1")
        idle()

        assertNull(registers().last().request.getHeader("X-Apptor-Identity"))
        assertEquals(1, warnings("auth handler").size)
    }

    @Test
    fun theAuthHandlerRunsOffTheMainThreadWhenTheRegisterIsSent() {
        val threads = mutableListOf<Thread>()
        init(auth = { synchronized(threads) { threads += Thread.currentThread() }; "jwt" })
        Apptor.setPushToken("tok")
        Apptor.setCustomer("C1")
        idle()
        assertEquals(1, threads.size)
        assertTrue(threads.single() != android.os.Looper.getMainLooper().thread)
    }

    // ---- Seq resync ----

    @Test
    fun anAnswerAboveTheSentSeqResendsOnceAboveIt() {
        answer = { if (it.body.getLong("seq") == 1L) ok(50, "verified") else ok(it.body.getLong("seq"), "verified") }
        init()
        Apptor.setPushToken("tok")
        idle()
        assertEquals(listOf(1L, 51L), registers().map { it.body.getLong("seq") })
        assertEquals(52L, Installation.nextSeq(context))
    }

    @Test
    fun anAnswerBelowTheSentSeqLowersTheCounterAndResendsOnce() {
        Installation.raiseSeqTo(context, 2_000)
        answer = { if (it.body.getLong("seq") == 2_001L) ok(5, "anonymous") else ok(it.body.getLong("seq"), "verified") }
        init()
        Apptor.setPushToken("tok")
        idle()
        assertEquals(listOf(2_001L, 6L), registers().map { it.body.getLong("seq") })
        assertEquals(7L, Installation.nextSeq(context))
    }

    @Test
    fun aMismatchIsResentAtMostOnce() {
        answer = { ok(50, "verified") } // never applies anything
        init()
        Apptor.setPushToken("tok")
        idle()
        assertEquals(listOf(1L, 51L), registers().map { it.body.getLong("seq") })
    }

    @Test
    fun aMismatchedLogoutAnswerResendsTheLogoutOnce() {
        answer = { ok(40, "anonymous") }
        init()
        Apptor.logout() // no token yet, so no register follows it
        idle()
        val logouts = synchronized(sent) { sent.filter { it.path.endsWith("/logout") }.map { it.body.getLong("seq") } }
        assertEquals(listOf(1L, 41L), logouts)
        assertTrue(registers().isEmpty())
    }

    @Test
    fun aStaleAnswerToAWriteANewerOneFollowedIsIgnored() {
        // The server stored 39 before this install: every write below it answers 39.
        var stored = 39L
        answer = { s ->
            val seq = s.body.getLong("seq")
            synchronized(this) { if (seq > stored) stored = seq; ok(stored, "verified") }
        }
        init()
        Apptor.setPushToken("tok") // 1 -> answers 39 -> resend 40, applied
        Apptor.setCustomer("C1")
        idle()
        val seqs = registers().map { it.body.getLong("seq") }
        assertEquals(seqs.sorted(), seqs)
        assertEquals("C1", registers().last().body.getString("customerId"))
        assertEquals(stored, registers().last().body.getLong("seq")) // the newest write was applied
    }

    // ---- Validation ----

    @Test
    fun aCustomerIdOver255IsIgnoredWithAnError() {
        init()
        Apptor.setPushToken("tok")
        Apptor.setCustomer("x".repeat(256))
        idle()
        assertEquals(1, registers().size)
        assertFalse(registers().single().body.has("customerId"))
        assertEquals(1, errors("255").size)
    }

    @Test
    fun initializeTwiceIsIgnored() {
        init()
        Apptor.initialize(context, "other", ApptorOptions(baseUrl = "https://elsewhere.example/push/v1"))
        Apptor.setPushToken("tok")
        idle()
        assertEquals("app-key", registers().single().request.getHeader("X-Apptor-App-Key"))
        assertEquals(1, warnings("initialize called again").size)
    }

    @Test
    fun withoutABaseUrlTheUnsetEnvironmentDisablesPushAndSendsNothing() {
        Apptor.initialize(context, "app-key", ApptorOptions(environment = ApptorEnvironment.STAGING))
        Apptor.setPushToken("tok")
        Thread.sleep(100)
        assertEquals(0, server.requestCount)
        assertEquals(1, errors("baseUrl").size)
    }

    // ---- 24 h re-send ----

    @Test
    fun foregroundReSendsAnUnchangedStateOnlyAfter24Hours() {
        init()
        Apptor.setPushToken("tok")
        idle()
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        idle()
        assertEquals(1, registers().size) // came to the foreground within 24 h

        activity.stop()
        now += 24 * 60 * 60 * 1000L
        activity.start()
        idle()
        assertEquals(listOf(1L, 2L), registers().map { it.body.getLong("seq") })
    }

    @Test
    fun initializeReSendsAnUnchangedStateOnlyAfter24Hours() {
        init()
        Apptor.setPushToken("tok")
        idle()

        restart()
        assertEquals(1, registers().size)

        now += 25 * 60 * 60 * 1000L
        restart()
        assertEquals(2, registers().size)
        assertEquals("tok", registers().last().body.getString("token"))
    }

    private fun restart() {
        val deps = Apptor.testDependencies
        Apptor.resetForTesting()
        Apptor.testDependencies = deps
        init()
    }

    // ---- Messages ----

    @Test
    fun isApptorMessageNeedsAnApptorPayloadWithVersionOne() {
        fun message(data: Map<String, String>) = RemoteMessage.Builder("to@gcm").setData(data).build()
        assertTrue(Apptor.isApptorMessage(message(mapOf("apptor" to """{"v":1,"deliveryId":"d"}"""))))
        assertFalse(Apptor.isApptorMessage(message(mapOf("apptor" to """{"v":2}"""))))
        assertFalse(Apptor.isApptorMessage(message(mapOf("apptor" to "not json"))))
        assertFalse(Apptor.isApptorMessage(message(mapOf("other" to """{"v":1}"""))))
        assertTrue(Apptor.handleMessage(context, message(mapOf("apptor" to """{"v":1}"""))))
        assertFalse(Apptor.handleMessage(context, message(mapOf())))
    }

    @Test
    fun handleNotificationIntentChecksTheApptorExtra() {
        assertFalse(Apptor.handleNotificationIntent(null))
        assertFalse(Apptor.handleNotificationIntent(Intent()))
        assertTrue(Apptor.handleNotificationIntent(Intent().putExtra("apptor", """{"v":1}""")))
    }

    // ---- Logout: confirmed, resent, forced re-register, durable ----

    private fun paths() = synchronized(sent) { sent.filter { it.path != "events" }.map { if (it.path.endsWith("/logout")) "logout" else "register" } }

    @Test
    fun aLogoutAnsweredWithALowerSeqIsResentBeforeTheRegisterFollows() {
        answer = { s -> if (s.path.endsWith("/logout")) ok(1, "anonymous") else ok(s.body.getLong("seq"), "verified") }
        init()
        Apptor.setPushToken("tok") // 1
        idle()
        Apptor.setCustomer("C1") // 2
        idle()
        Apptor.logout() // 3 -> answered 1 -> resent as 2 -> then the register
        idle()

        assertEquals(listOf("register", "register", "logout", "logout", "register"), paths())
        val logouts = synchronized(sent) { sent.filter { it.path.endsWith("/logout") }.map { it.body.getLong("seq") } }
        assertEquals(listOf(3L, 2L), logouts)
        val last = registers().last()
        assertFalse(last.body.has("customerId"))
        assertTrue(last.body.getLong("seq") > 2L)
    }

    @Test
    fun aLogoutWithNoCustomerIsStillFollowedByARegister() {
        init()
        Apptor.setPushToken("tok")
        idle()
        Apptor.logout()
        idle()
        Apptor.logout()
        idle()
        assertEquals(listOf("register", "logout", "register", "logout", "register"), paths())
        val seqs = synchronized(sent) { sent.map { it.body.getLong("seq") } }
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), seqs)
    }

    @Test
    fun aDroppedLogoutStillLetsTheRegisterFollow() {
        answer = { s -> if (s.path.endsWith("/logout")) MockResponse().setResponseCode(400) else ok(s.body.getLong("seq"), "verified") }
        init()
        Apptor.setPushToken("tok")
        idle()
        Apptor.logout()
        idle()
        assertEquals(listOf("register", "logout", "register"), paths())
    }

    @Test
    fun aLogoutThatCouldNotBeQueuedIsSentOnTheNextInitialize() {
        init()
        Apptor.setPushToken("tok")
        idle()
        Apptor.setCustomer("C1")
        idle()
        val queueFile = File(context.noBackupFilesDir, RequestQueue.FILE_NAME)
        queueFile.writeText("[]")
        queueFile.setReadable(false)
        Apptor.logout() // the queue cannot be read: nothing is queued
        idle()
        assertEquals(listOf("register", "register"), paths())

        queueFile.setReadable(true)
        restart()

        assertEquals(listOf("register", "register", "logout", "register"), paths())
        assertFalse(registers().last().body.has("customerId"))
    }

    @Test
    fun aLogoutWhoseAnswerWasLostIsSentAgainOnTheNextInitialize() {
        // The process died after the logout went out but before its answer was handled.
        init()
        Apptor.setPushToken("tok")
        idle()
        val store = EngineStore(context)
        Apptor.resetForTesting()
        store.save(store.load().copy(logoutInFlight = 99))
        Apptor.testDependencies = EngineDependencies(clock = { now }, authTimeoutMillis = 300, flushExecutor = SerialExecutor("f2"))
        init()
        assertEquals(listOf("register", "logout", "register"), paths())
    }

    // ---- Foreground ----

    @Test
    fun aRotationIsNotAForeground() {
        init()
        Apptor.setPushToken("tok")
        idle()
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        idle()
        now += 25 * 60 * 60 * 1000L
        activity.recreate()
        idle()
        assertEquals(1, registers().size)
    }
}
