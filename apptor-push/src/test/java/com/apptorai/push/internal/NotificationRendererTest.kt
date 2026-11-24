package com.apptorai.push.internal

import android.Manifest
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.graphics.Bitmap
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import com.apptorai.push.ApptorOptions
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.io.ByteArrayInputStream

@RunWith(RobolectricTestRunner::class)
class NotificationRendererTest {
    private lateinit var context: Context
    private lateinit var manager: NotificationManager
    private val fetched = mutableListOf<String>()
    private val did = "6f1c2a3e-1111-4222-8333-944455556666"

    private fun payload(image: String? = null, link: String? = null) =
        PushPayload("send-1", did, "Hello", "World", image, link, emptyMap())

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        manager = context.getSystemService(NotificationManager::class.java)
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        NotificationRenderer.isMainThread = { false }
        NotificationRenderer.imageFetcher = ImageFetcher { url -> fetched += url; null }
    }

    @After
    fun tearDown() {
        NotificationRenderer.resetForTesting()
    }

    private fun posted() = shadowOf(manager).allNotifications

    @Test
    fun postsOnTheOptionsChannelCreatingIt() {
        assertTrue(NotificationRenderer.show(context, payload(), ApptorOptions()))

        val channel = manager.getNotificationChannel("promotions")
        assertNotNull(channel)
        assertEquals("Promotions", channel.name)
        val notification = posted().single()
        assertEquals("promotions", notification.channelId)
        assertEquals("Hello", notification.extras.getString(NotificationCompat.EXTRA_TITLE))
        assertEquals("World", notification.extras.getCharSequence(NotificationCompat.EXTRA_TEXT).toString())
        assertNotNull(shadowOf(manager).getNotification(NotificationRenderer.TAG, did.hashCode()))
    }

    @Test
    fun usesACustomChannel() {
        NotificationRenderer.show(context, payload(), ApptorOptions(notificationChannelId = "deals", notificationChannelName = "Deals"))
        assertEquals("Deals", manager.getNotificationChannel("deals").name)
        assertEquals("deals", posted().single().channelId)
    }

    @Test
    fun theSameDeliveryReplacesItsNotification() {
        NotificationRenderer.show(context, payload(), ApptorOptions())
        NotificationRenderer.show(context, payload(), ApptorOptions())
        assertEquals(1, posted().size)
    }

    @Test
    fun theContentIntentOpensTheTapActivityWithTheDeliveryAndLink() {
        NotificationRenderer.show(context, payload(link = "myapp://offer/1"), ApptorOptions())
        val pending = shadowOf(posted().single().contentIntent)
        assertTrue(pending.isActivityIntent)
        assertEquals(did.hashCode(), pending.requestCode)
        assertTrue(pending.flags and PendingIntent.FLAG_IMMUTABLE != 0)
        assertTrue(pending.flags and PendingIntent.FLAG_UPDATE_CURRENT != 0)
        val intent = pending.savedIntent
        assertEquals(ApptorTapActivity::class.java.name, intent.component!!.className)
        assertEquals(did, intent.getStringExtra(ApptorTapActivity.EXTRA_DELIVERY_ID))
        assertEquals("myapp://offer/1", intent.getStringExtra(ApptorTapActivity.EXTRA_LINK))
    }

    @Test
    fun anImageThatFailsIsDroppedAndTheNotificationStillPosts() {
        NotificationRenderer.show(context, payload(image = "https://cdn.example.com/a.png"), ApptorOptions())
        assertEquals(listOf("https://cdn.example.com/a.png"), fetched)
        val notification = posted().single()
        assertNull(notification.extras.get(NotificationCompat.EXTRA_PICTURE))
    }

    @Test
    fun aFetchedImageIsShownAsABigPicture() {
        NotificationRenderer.imageFetcher = ImageFetcher { Bitmap.createBitmap(10, 10, Bitmap.Config.ARGB_8888) }
        NotificationRenderer.show(context, payload(image = "https://cdn.example.com/a.png"), ApptorOptions())
        assertNotNull(posted().single().extras.get(NotificationCompat.EXTRA_PICTURE))
    }

    @Test
    fun onTheMainThreadNoImageIsFetched() {
        NotificationRenderer.isMainThread = { true }
        assertTrue(NotificationRenderer.show(context, payload(image = "https://cdn.example.com/a.png"), ApptorOptions()))
        assertTrue(fetched.isEmpty())
        assertEquals(1, posted().size)
    }

    @Test
    fun nothingIsDrawnWhenNotificationsAreOff() {
        shadowOf(manager).setNotificationsEnabled(false)
        assertFalse(NotificationRenderer.show(context, payload(), ApptorOptions()))
        assertTrue(posted().isEmpty())
    }

    @Test
    fun nothingIsDrawnWithoutThePostNotificationsPermission() {
        shadowOf(context as Application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertFalse(NotificationRenderer.osPushAllowed(context, "promotions"))
        assertFalse(NotificationRenderer.show(context, payload(), ApptorOptions()))
        assertTrue(posted().isEmpty())
    }

    @Test
    fun nothingIsDrawnWhenTheChannelIsBlocked() {
        manager.createNotificationChannel(NotificationChannel("promotions", "Promotions", NotificationManager.IMPORTANCE_NONE))
        assertFalse(NotificationRenderer.show(context, payload(), ApptorOptions()))
        assertTrue(posted().isEmpty())
    }

    // ---- The image rules ----

    @Test
    fun onlyHttpsImagesAreFetched() {
        assertTrue(HttpsImageFetcher.isAllowedUrl("https://cdn.example.com/a.png"))
        assertTrue(HttpsImageFetcher.isAllowedUrl("HTTPS://cdn.example.com/a.png"))
        assertFalse(HttpsImageFetcher.isAllowedUrl("http://cdn.example.com/a.png"))
        assertFalse(HttpsImageFetcher.isAllowedUrl("file:///sdcard/a.png"))
        assertFalse(HttpsImageFetcher.isAllowedUrl("content://x/a.png"))
        assertFalse(HttpsImageFetcher.isAllowedUrl("not a url"))
        assertFalse(HttpsImageFetcher.isAllowedUrl("https://"))
        // The fetcher itself refuses without touching the network.
        assertNull(HttpsImageFetcher.fetch("http://127.0.0.1:1/a.png"))
    }

    @Test
    fun onlyJpegPngAndGifContentTypes() {
        assertTrue(HttpsImageFetcher.isAllowedContentType("image/jpeg"))
        assertTrue(HttpsImageFetcher.isAllowedContentType("image/png; charset=binary"))
        assertTrue(HttpsImageFetcher.isAllowedContentType("IMAGE/GIF"))
        assertFalse(HttpsImageFetcher.isAllowedContentType("image/webp"))
        assertFalse(HttpsImageFetcher.isAllowedContentType("image/svg+xml"))
        assertFalse(HttpsImageFetcher.isAllowedContentType("text/html"))
        assertFalse(HttpsImageFetcher.isAllowedContentType(null))
        assertTrue(HttpsImageFetcher.isAllowedDecodedType("image/jpeg"))
        assertFalse(HttpsImageFetcher.isAllowedDecodedType("image/webp"))
        assertFalse(HttpsImageFetcher.isAllowedDecodedType(null))
    }

    @Test
    fun aDownloadOverTheCapIsAbandoned() {
        assertEquals(10, HttpsImageFetcher.readCapped(ByteArrayInputStream(ByteArray(10)), 10)!!.size)
        assertNull(HttpsImageFetcher.readCapped(ByteArrayInputStream(ByteArray(11)), 10))
        assertEquals(10 * 1024 * 1024, HttpsImageFetcher.MAX_BYTES)
        assertEquals(10_000L, HttpsImageFetcher.TIMEOUT_MILLIS)
    }

    @Test
    fun imagesAreScaledToAtMost1024OnTheLongestSide() {
        assertEquals(1024 to 512, HttpsImageFetcher.scaledSize(4096, 2048, 1024))
        assertEquals(256 to 1024, HttpsImageFetcher.scaledSize(1000, 4000, 1024))
        assertEquals(800 to 600, HttpsImageFetcher.scaledSize(800, 600, 1024))
        assertEquals(1 to 1024, HttpsImageFetcher.scaledSize(1, 5000, 1024))
    }
}
