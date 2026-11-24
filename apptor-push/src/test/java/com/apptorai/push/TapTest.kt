package com.apptorai.push

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.apptorai.push.internal.ApptorTapActivity
import com.apptorai.push.internal.EngineDependencies
import com.apptorai.push.internal.EngineStore
import com.apptorai.push.internal.Installation
import com.apptorai.push.internal.NotificationRenderer
import com.apptorai.push.internal.PushEvents
import com.apptorai.push.internal.QueuedRequest
import com.apptorai.push.internal.ReceiveConfig
import com.apptorai.push.internal.RecentDeliveries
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
import org.robolectric.Shadows.shadowOf
import java.io.File

/** Receiving (handleMessage), drawing, and tapping, end to end through the public API. */
@RunWith(RobolectricTestRunner::class)
class TapTest {
    private lateinit var context: Context
    private lateinit var manager: NotificationManager
    private lateinit var server: MockWebServer
    private val sentEvents = mutableListOf<JSONObject>()
    private val did = "6f1c2a3e-1111-4222-8333-944455556666"
    private val otherDid = "0a1b2c3d-1111-4222-8333-944455556666"
    private val opened = mutableListOf<Uri>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        manager = context.getSystemService(NotificationManager::class.java)
        listOf(Installation.FILE_NAME, RequestQueue.FILE_NAME, EngineStore.FILE_NAME, ReceiveConfig.FILE_NAME, RecentDeliveries.FILE_NAME, com.apptorai.push.internal.TapTokens.FILE_NAME)
            .forEach { File(context.noBackupFilesDir, it).delete() }
        Apptor.resetForTesting()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = JSONObject(request.body.clone().readUtf8().ifEmpty { "{}" })
                if (request.path!!.endsWith("/events")) {
                    val events = body.getJSONArray("events")
                    synchronized(sentEvents) { (0 until events.length()).forEach { sentEvents += events.getJSONObject(it) } }
                    return MockResponse().setResponseCode(204)
                }
                return MockResponse().setResponseCode(200).setBody(JSONObject().put("seq", body.optLong("seq")).toString())
            }
        }
        server.start()
        Apptor.testDependencies = EngineDependencies(flushExecutor = SerialExecutor("apptor-test-flush"))
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(context.packageName)
        shadowOf(context.packageManager).addResolveInfoForIntent(
            launcher,
            ResolveInfo().apply {
                activityInfo = ActivityInfo().apply {
                    packageName = context.packageName
                    name = "com.example.MainActivity"
                }
            },
        )
    }

    @After
    fun tearDown() {
        idle()
        Apptor.resetForTesting()
        NotificationRenderer.resetForTesting()
        server.shutdown()
    }

    private fun init(urlHandler: ApptorUrlHandler? = null, channelId: String = "promotions") {
        Apptor.initialize(
            context,
            "app-key",
            ApptorOptions(baseUrl = server.url("/push/v1").toString(), urlHandler = urlHandler, notificationChannelId = channelId),
        )
        idle()
    }

    private fun idle() {
        repeat(3) {
            PushEvents.executor.drain()
            Apptor.awaitIdleForTesting()
        }
    }

    private fun payload(deliveryId: String = did, link: String? = null, image: String? = null, v: Int = 1): String =
        JSONObject().put("v", v).put("sid", "send-1").put("did", deliveryId).put("title", "Hello").put("body", "World")
            .putOpt("link", link).putOpt("image", image).toString()

    private fun message(data: Map<String, String>) = RemoteMessage.Builder("to@gcm").setData(data).build()

    /** Every event, sent or still queued, as "type:deliveryId". */
    private fun events(): List<String> {
        val sent = synchronized(sentEvents) { sentEvents.map { "${it.getString("type")}:${it.getString("deliveryId")}" } }
        val queued = RequestQueue(context).pending().filterIsInstance<QueuedRequest.Event>().map { "${it.type}:${it.deliveryId}" }
        return sent + queued
    }

    private fun posted() = shadowOf(manager).allNotifications

    private fun tap(): ApptorTapActivity {
        val intent = shadowOf(posted().single().contentIntent).savedIntent
        val activity = Robolectric.buildActivity(ApptorTapActivity::class.java, intent).create().get()
        idle()
        return activity
    }

    // ---- The brief's cases ----

    @Test
    fun anSfmcMessageIsNotHandledAndNothingIsQueued() {
        init()
        val sfmc = message(mapOf("_sid" to "SFMC", "_m" to "abc", "alert" to "Hi"))
        assertFalse(Apptor.isApptorMessage(sfmc))
        assertFalse(Apptor.handleMessage(context, sfmc))
        idle()
        assertTrue(events().isEmpty())
        assertTrue(posted().isEmpty())
        assertFalse(File(context.noBackupFilesDir, RecentDeliveries.FILE_NAME).exists())
    }

    @Test
    fun aValidPayloadPostsOneNotificationOnPromotionsAndReportsReceived() {
        init()
        assertTrue(Apptor.handleMessage(context, message(mapOf("apptor" to payload()))))
        idle()
        assertEquals("promotions", posted().single().channelId)
        assertEquals(listOf("received:$did"), events())
    }

    @Test
    fun anUnreachableImageStillPostsTheNotificationWithoutAnImage() {
        init()
        var handled = false
        // From a background thread, as FirebaseMessagingService calls it, so the image is really fetched.
        val thread = Thread { handled = Apptor.handleMessage(context, message(mapOf("apptor" to payload(image = "https://127.0.0.1:1/a.png")))) }
        thread.start()
        thread.join(20_000)
        idle()
        assertTrue(handled)
        assertNull(posted().single().extras.get("android.picture"))
        assertEquals(listOf("received:$did"), events())
    }

    @Test
    fun tappingQueuesOpenedAndStartsTheLauncherWithTheLink() {
        init()
        Apptor.handleMessage(context, message(mapOf("apptor" to payload(link = "myapp://offer/1"))))
        idle()
        val activity = tap()

        assertTrue(activity.isFinishing)
        assertEquals(listOf("received:$did", "opened:$did"), events())
        val started = shadowOf(activity).nextStartedActivity
        assertEquals("com.example.MainActivity", started.component!!.className)
        assertEquals(Uri.parse("myapp://offer/1"), started.data)
        assertLaunchFlags(started)
        assertNull(shadowOf(activity).nextStartedActivity) // never an ACTION_VIEW of its own
    }

    /** NEW_TASK, and CLEAR_TOP + SINGLE_TOP so a live task's launcher activity gets onNewIntent. */
    private fun assertLaunchFlags(started: Intent) {
        assertTrue(started.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertTrue(started.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP != 0)
        assertTrue(started.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP != 0)
    }

    @Test
    fun aVersionTwoPayloadIsNotHandled() {
        init()
        val v2 = message(mapOf("apptor" to payload(v = 2)))
        assertFalse(Apptor.isApptorMessage(v2))
        assertFalse(Apptor.handleMessage(context, v2))
        idle()
        assertTrue(events().isEmpty())
        assertTrue(posted().isEmpty())
    }

    // ---- Receiving ----

    @Test
    fun isApptorMessageNeedsTheRequiredFields() {
        assertTrue(Apptor.isApptorMessage(message(mapOf("apptor" to payload()))))
        assertFalse(Apptor.isApptorMessage(message(mapOf("apptor" to """{"v":1,"sid":"s","did":"d","title":"t"}"""))))
        assertFalse(Apptor.isApptorMessage(message(mapOf("apptor" to "not json"))))
        assertFalse(Apptor.isApptorMessage(message(mapOf())))
    }

    @Test
    fun aRedeliveredMessageReplacesItsNotificationAndIsReportedOnce() {
        init()
        Apptor.handleMessage(context, message(mapOf("apptor" to payload())))
        Apptor.handleMessage(context, message(mapOf("apptor" to payload())))
        Apptor.handleMessage(context, message(mapOf("apptor" to payload(deliveryId = otherDid))))
        idle()
        assertEquals(2, posted().size)
        assertEquals(listOf("received:$did", "received:$otherDid"), events())
    }

    @Test
    fun theRecentDeliveriesAreBounded() {
        val max = RecentDeliveries.MAX
        assertTrue(max >= 300) // drawn, received and opened for each of the last 100 deliveries
        repeat(max + 50) { RecentDeliveries.markIfNew(context, "received:$it") }
        assertFalse(RecentDeliveries.markIfNew(context, "received:${max + 49}"))
        assertTrue(RecentDeliveries.markIfNew(context, "received:0")) // forgotten
        assertEquals(max, RecentDeliveries.size(context))
    }

    @Test
    fun aRedeliveryAfterTheNotificationWasDismissedIsNotDrawnAgain() {
        init()
        Apptor.handleMessage(context, message(mapOf("apptor" to payload())))
        idle()
        manager.cancelAll()
        assertTrue(Apptor.handleMessage(context, message(mapOf("apptor" to payload()))))
        idle()
        assertTrue(posted().isEmpty())
        assertEquals(listOf("received:$did"), events())
    }

    @Test
    fun aRedeliveryOfANonUuidDeliveryIsNotDrawnAgain() {
        init()
        Apptor.handleMessage(context, message(mapOf("apptor" to payload(deliveryId = "d-1"))))
        manager.cancelAll()
        Apptor.handleMessage(context, message(mapOf("apptor" to payload(deliveryId = "d-1"))))
        idle()
        assertTrue(posted().isEmpty())
    }

    @Test
    fun aFailingReceiptNeverEscapesHandleMessageAndTheNotificationIsStillDrawn() {
        init()
        PushEvents.recordHook = { throw IllegalStateException("WorkManager is not initialized") }
        try {
            assertTrue(Apptor.handleMessage(context, message(mapOf("apptor" to payload()))))
            // Off the main thread too (the synchronous path).
            var handled = false
            val thread = Thread { handled = Apptor.handleMessage(context, message(mapOf("apptor" to payload(deliveryId = otherDid)))) }
            thread.start()
            thread.join(20_000)
            assertTrue(handled)
            idle()
            assertEquals(2, posted().size)
        } finally {
            PushEvents.recordHook = null
        }
    }

    @Test
    fun aFetchedImageIsDrawnAsABigPicture() {
        init()
        NotificationRenderer.imageFetcher = com.apptorai.push.internal.ImageFetcher { android.graphics.Bitmap.createBitmap(8, 8, android.graphics.Bitmap.Config.ARGB_8888) }
        val thread = Thread { Apptor.handleMessage(context, message(mapOf("apptor" to payload(image = "https://cdn.example.com/a.png")))) }
        thread.start()
        thread.join(20_000)
        idle()
        assertTrue(posted().single().extras.get("android.picture") is android.graphics.Bitmap)
    }

    @Test
    fun whenTheOsBlocksNotificationsNothingIsDrawnButReceivedIsReported() {
        init()
        shadowOf(manager).setNotificationsEnabled(false)
        assertTrue(Apptor.handleMessage(context, message(mapOf("apptor" to payload()))))
        idle()
        assertTrue(posted().isEmpty())
        assertEquals(listOf("received:$did"), events())
    }

    @Test
    fun aDeliveryIdThatIsNotAUuidIsDrawnButNotReported() {
        init()
        assertTrue(Apptor.handleMessage(context, message(mapOf("apptor" to payload(deliveryId = "d-1")))))
        idle()
        assertEquals(1, posted().size)
        assertTrue(events().isEmpty())
    }

    @Test
    fun beforeInitializeItUsesTheLastInitializedChannelAndQueuesTheReceipt() {
        init(channelId = "deals")
        Apptor.resetForTesting() // a new process: FCM started it, initialize has not run

        assertTrue(Apptor.handleMessage(context, message(mapOf("apptor" to payload()))))
        idle()
        assertEquals("deals", posted().single().channelId)
        val queued = RequestQueue(context).pending().filterIsInstance<QueuedRequest.Event>()
        assertEquals(listOf("received"), queued.map { it.type })
        assertEquals(Installation.id(context), queued.single().installationId)
    }

    @Test
    fun beforeAnyInitializeItUsesTheDefaultChannel() {
        assertTrue(Apptor.handleMessage(context, message(mapOf("apptor" to payload()))))
        idle()
        assertEquals("promotions", posted().single().channelId)
        assertEquals(listOf("received:$did"), events())
    }

    // ---- Tapping ----

    @Test
    fun aUrlHandlerThatOpensTheLinkKeepsTheLauncherClosed() {
        init(urlHandler = { _, url -> opened += url; true })
        Apptor.handleMessage(context, message(mapOf("apptor" to payload(link = "https://shop.example.com/p/1"))))
        idle()
        val activity = tap()
        assertEquals(listOf(Uri.parse("https://shop.example.com/p/1")), opened)
        assertNull(shadowOf(activity).nextStartedActivity)
        assertEquals(listOf("received:$did", "opened:$did"), events())
    }

    @Test
    fun aUrlHandlerThatDeclinesFallsBackToTheLauncher() {
        init(urlHandler = { _, url -> opened += url; false })
        Apptor.handleMessage(context, message(mapOf("apptor" to payload(link = "myapp://offer/1"))))
        idle()
        val activity = tap()
        assertEquals(1, opened.size)
        assertEquals(Uri.parse("myapp://offer/1"), shadowOf(activity).nextStartedActivity.data)
    }

    @Test
    fun noLinkJustLaunchesTheApp() {
        init(urlHandler = { _, url -> opened += url; true })
        Apptor.handleMessage(context, message(mapOf("apptor" to payload())))
        idle()
        val activity = tap()
        assertTrue(opened.isEmpty())
        val started = shadowOf(activity).nextStartedActivity
        assertEquals("com.example.MainActivity", started.component!!.className)
        assertNull(started.data)
        assertLaunchFlags(started)
    }

    @Test
    fun theUrlHandlerGetsAnApplicationContextThatStartsActivitiesInANewTask() {
        var given: Context? = null
        init(urlHandler = { handlerContext, url ->
            given = handlerContext
            handlerContext.startActivity(Intent(Intent.ACTION_VIEW, url))
            true
        })
        Apptor.handleMessage(context, message(mapOf("apptor" to payload(link = "myapp://offer/1"))))
        idle()
        val activity = tap()

        assertFalse(given is android.app.Activity)
        assertEquals(context, given!!.applicationContext)
        assertTrue(activity.isFinishing)
        val started = shadowOf(context as Application).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, started.action)
        assertEquals(Uri.parse("myapp://offer/1"), started.data)
        assertTrue(started.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
    }

    @Test
    fun aLinkWithoutASchemeIsNotHandedOut() {
        init(urlHandler = { _, url -> opened += url; true })
        Apptor.handleMessage(context, message(mapOf("apptor" to payload(link = "offer/1"))))
        idle()
        val activity = tap()
        assertTrue(opened.isEmpty())
        assertNull(shadowOf(activity).nextStartedActivity.data)
    }

    @Test
    fun aSecondTapOfTheSameDeliveryIsNotReportedAgain() {
        init()
        Apptor.handleMessage(context, message(mapOf("apptor" to payload())))
        idle()
        tap()
        tap()
        assertEquals(listOf("received:$did", "opened:$did"), events())
    }

    @Test
    fun aTapBeforeInitializeIsQueued() {
        Apptor.handleMessage(context, message(mapOf("apptor" to payload())))
        idle()
        val activity = tap()
        assertTrue(activity.isFinishing)
        assertEquals(listOf("received:$did", "opened:$did"), events())
        assertEquals("com.example.MainActivity", shadowOf(activity).nextStartedActivity.component!!.className)
    }

    // ---- handleNotificationIntent ----

    @Test
    fun handleNotificationIntentRecognisesTheLaunchATapStartedWithoutReportingAgain() {
        init()
        Apptor.handleMessage(context, message(mapOf("apptor" to payload(link = "myapp://offer/1"))))
        idle()
        val launch = shadowOf(tap()).nextStartedActivity
        assertTrue(Apptor.handleNotificationIntent(launch))
        assertFalse(Apptor.handleNotificationIntent(launch)) // its one-time token is spent
        idle()
        assertEquals(listOf("received:$did", "opened:$did"), events())
    }

    @Test
    fun aForgedLaunchIntentIsNotAnApptorTap() {
        init()
        Apptor.handleMessage(context, message(mapOf("apptor" to payload(link = "myapp://offer/1"))))
        idle()
        val forged = listOf(
            Intent().putExtra(ApptorTapActivity.EXTRA_DELIVERY_ID, did).setData(Uri.parse("myapp://evil")),
            Intent().putExtra(ApptorTapActivity.EXTRA_DELIVERY_ID, did).putExtra(ApptorTapActivity.EXTRA_TAP_TOKEN, "guess"),
        )
        forged.forEach { assertFalse(Apptor.handleNotificationIntent(it)) }
        // A real tap's token does not validate a forged intent for another delivery.
        val launch = shadowOf(tap()).nextStartedActivity
        val stolen = Intent().putExtra(ApptorTapActivity.EXTRA_DELIVERY_ID, otherDid)
            .putExtra(ApptorTapActivity.EXTRA_TAP_TOKEN, launch.getStringExtra(ApptorTapActivity.EXTRA_TAP_TOKEN))
        assertFalse(Apptor.handleNotificationIntent(stolen))
        idle()
        assertEquals(listOf("received:$did", "opened:$did"), events())
    }

    @Test
    fun handleNotificationIntentIgnoresOtherIntents() {
        init()
        assertFalse(Apptor.handleNotificationIntent(null))
        assertFalse(Apptor.handleNotificationIntent(Intent()))
        assertFalse(Apptor.handleNotificationIntent(Intent(Intent.ACTION_VIEW, Uri.parse("myapp://x")).putExtra("_sid", "SFMC")))
        assertFalse(Apptor.handleNotificationIntent(Intent().putExtra("apptor", payload(v = 2))))
        idle()
        assertTrue(events().isEmpty())
        assertFalse(File(context.noBackupFilesDir, RecentDeliveries.FILE_NAME).exists())
    }

    @Test
    fun handleNotificationIntentReportsATapOnANotificationTheSystemDrewOnce() {
        init()
        // FCM drew it (a notification message), so the launcher got the data as extras.
        val intent = Intent().putExtra("apptor", payload())
        assertTrue(Apptor.handleNotificationIntent(intent))
        assertTrue(Apptor.handleNotificationIntent(intent))
        idle()
        assertEquals(listOf("opened:$did"), events())
    }
}
