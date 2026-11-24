package com.apptorai.push.internal

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
class PushPayloadTest {
    private val did = "6f1c2a3e-1111-4222-8333-944455556666"

    private fun apptor(change: JSONObject.() -> Unit = {}): Map<String, String> {
        val json = JSONObject()
            .put("v", 1).put("sid", "send-1").put("did", did)
            .put("title", "Hello").put("body", "World")
        json.change()
        return mapOf("apptor" to json.toString())
    }

    @Test
    fun parsesAFullPayload() {
        val data = apptor {
            put("image", "https://cdn.example.com/a.png")
            put("link", "myapp://offer/1")
            put("data", JSONObject().put("k", "v").put("n", 3))
        }
        val payload = PushPayload.parse(data)!!
        assertEquals("send-1", payload.sendId)
        assertEquals(did, payload.deliveryId)
        assertEquals(UUID.fromString(did), payload.deliveryUUID)
        assertEquals("Hello", payload.title)
        assertEquals("World", payload.body)
        assertEquals("https://cdn.example.com/a.png", payload.image)
        assertEquals("myapp://offer/1", payload.link)
        assertEquals(mapOf("k" to "v"), payload.data) // only string values
    }

    @Test
    fun imageLinkAndDataAreOptional() {
        val payload = PushPayload.parse(apptor())!!
        assertNull(payload.image)
        assertNull(payload.link)
        assertEquals(emptyMap<String, String>(), payload.data)
    }

    @Test
    fun aDeliveryIdThatIsNotAUuidStillParsesButHasNoUuid() {
        val payload = PushPayload.parse(apptor { put("did", "not-a-uuid") })!!
        assertNull(payload.deliveryUUID)
    }

    @Test
    fun versionMustBeTheNumberOne() {
        assertNull(PushPayload.parse(apptor { put("v", 2) }))
        assertNull(PushPayload.parse(apptor { put("v", true) }))
        assertNull(PushPayload.parse(apptor { put("v", "1") }))
        assertNull(PushPayload.parse(apptor { remove("v") }))
    }

    @Test
    fun sidDidTitleAndBodyAreRequiredNonEmptyStrings() {
        for (key in listOf("sid", "did", "title", "body")) {
            assertNull(key, PushPayload.parse(apptor { remove(key) }))
            assertNull(key, PushPayload.parse(apptor { put(key, "") }))
            assertNull(key, PushPayload.parse(apptor { put(key, 5) }))
        }
    }

    @Test
    fun notApptorDataIsNull() {
        // An SFMC-shaped message: no `apptor` key.
        assertNull(PushPayload.parse(mapOf("_sid" to "SFMC", "_m" to "abc", "alert" to "Hi")))
        assertNull(PushPayload.parse(mapOf("apptor" to "not json")))
        assertNull(PushPayload.parse(mapOf("apptor" to "[1]")))
        assertNull(PushPayload.parse(emptyMap()))
    }

    @Test
    fun blankOptionalStringsReadAsAbsent() {
        val payload = PushPayload.parse(apptor { put("image", ""); put("link", "") })!!
        assertNull(payload.image)
        assertNull(payload.link)
    }
}
