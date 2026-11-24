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
