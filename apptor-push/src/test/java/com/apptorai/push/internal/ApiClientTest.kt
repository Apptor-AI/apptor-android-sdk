package com.apptorai.push.internal

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ApiClientTest {
    private lateinit var server: MockWebServer
    private lateinit var client: ApiClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = ApiClient(server.url("/push/v1/").toString(), "app-key-1")
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun postsJsonWithTheAppKeyAndIdentityHeaders() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"identity":"t","seq":5}"""))
        val result = client.post("devices", JSONObject().put("seq", 5), "ident-1")

        val ok = result as ApiResult.Ok
        assertEquals(5L, ok.body?.getLong("seq"))
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/push/v1/devices", request.path)
        assertEquals("app-key-1", request.getHeader("X-Apptor-App-Key"))
        assertEquals("ident-1", request.getHeader("X-Apptor-Identity"))
        assertTrue(request.getHeader("Content-Type")!!.startsWith("application/json"))
        assertNull(request.getHeader("Authorization"))
        assertEquals("""{"seq":5}""", request.body.readUtf8())
    }

    @Test
    fun noIdentityHeaderWithoutAnIdentity() {
        server.enqueue(MockResponse().setResponseCode(204))
        val result = client.post("events", JSONObject(), null)
        assertEquals(ApiResult.Ok(null), result)
        assertNull(server.takeRequest().getHeader("X-Apptor-Identity"))
    }

    @Test
    fun statusCodesMapToRetryOrDrop() {
        val cases = mapOf(
            400 to ApiResult.Drop, 401 to ApiResult.Drop, 413 to ApiResult.Drop,
            403 to ApiResult.Retry, 404 to ApiResult.Retry, 408 to ApiResult.Retry, 409 to ApiResult.Retry,
            429 to ApiResult.Retry, 500 to ApiResult.Retry, 503 to ApiResult.Retry,
        )
        for ((status, expected) in cases) {
            server.enqueue(MockResponse().setResponseCode(status).setBody("{}"))
            assertEquals("status $status", expected, client.post("devices", JSONObject(), null))
        }
    }

    @Test
    fun tooManyRequestsWithRetryAfterSecondsCarriesTheWait() {
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "120"))
        assertEquals(ApiResult.RetryAfter(120), client.post("events", JSONObject(), null))
    }

    @Test
    fun serviceUnavailableWithRetryAfterCarriesTheWaitToo() {
        server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "30"))
        assertEquals(ApiResult.RetryAfter(30), client.post("events", JSONObject(), null))
    }

    @Test
    fun aRetryAfterOverAnHourIsCappedAtAnHour() {
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "86400"))
        assertEquals(ApiResult.RetryAfter(3600), client.post("events", JSONObject(), null))
    }

    @Test
    fun tooManyRequestsWithoutAUsableRetryAfterIsAPlainRetry() {
        for (header in listOf(null, "soon", "-5", "0", "")) {
            val response = MockResponse().setResponseCode(429)
            if (header != null) response.setHeader("Retry-After", header)
            server.enqueue(response)
            assertEquals("Retry-After '$header'", ApiResult.Retry, client.post("events", JSONObject(), null))
        }
    }

    @Test
    fun retryAfterIsReadAsSecondsOrAnHttpDate() {
        val now = 1_445_412_000_000L // Wed, 21 Oct 2015 07:20:00 GMT
        assertEquals(480L, ApiClient.retryAfterSeconds("Wed, 21 Oct 2015 07:28:00 GMT", now))
        assertEquals(15L, ApiClient.retryAfterSeconds(" 15 ", now))
        assertNull("a date in the past", ApiClient.retryAfterSeconds("Wed, 21 Oct 2015 07:00:00 GMT", now))
        assertNull(ApiClient.retryAfterSeconds("1.5", now))
        assertNull(ApiClient.retryAfterSeconds(null, now))
    }

    @Test
    fun aRetryAfterOnAnotherStatusIsIgnored() {
        server.enqueue(MockResponse().setResponseCode(500).setHeader("Retry-After", "60"))
        assertEquals(ApiResult.Retry, client.post("events", JSONObject(), null))
        server.enqueue(MockResponse().setResponseCode(400).setHeader("Retry-After", "60"))
        assertEquals(ApiResult.Drop, client.post("events", JSONObject(), null))
    }

    @Test
    fun aNetworkFailureIsRetry() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        assertEquals(ApiResult.Retry, client.post("devices", JSONObject(), null))
    }

    @Test
    fun anUnreachableServerIsRetry() {
        server.shutdown()
        assertEquals(ApiResult.Retry, client.post("devices", JSONObject(), null))
    }

    @Test
    fun timeoutsAreFifteenSeconds() {
        assertEquals(15_000, ApiClient.TIMEOUT_MS)
    }

    @Test
    fun anUnparseableOkBodyIsOkWithoutABody() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("not json"))
        assertEquals(ApiResult.Ok(null), client.post("devices", JSONObject(), null))
    }
}
