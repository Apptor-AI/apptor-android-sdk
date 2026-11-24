package com.apptorai.push.internal

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import com.apptorai.push.Apptor

/**
 * The target of every Apptor notification's content intent. Not exported,
 * translucent, no UI, never in recents or history; it finishes in
 * [onCreate].
 *
 * A tap: `opened` is queued and a flush scheduled first (off the main
 * thread, at most once per delivery), then the app's
 * `ApptorOptions.urlHandler` is offered the link (with a [NewTaskContext]
 * over the application context, never this activity). When there is no link, no
 * handler, or it returns false, the app's launcher activity is started with
 * the link as its data, [EXTRA_DELIVERY_ID] and a one-time [EXTRA_TAP_TOKEN]
 * (which `Apptor.handleNotificationIntent` checks). The SDK never opens a link
 * with `ACTION_VIEW` itself. It reads only its own extras, and a link is
 * handed out only when it parses as a URI with a scheme.
 *
 * Issuing the tap token is a small file write on the main thread (a
 * StrictMode disk violation, like `Apptor.handleNotificationIntent`'s read).
 */
internal class ApptorTapActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lastContext = applicationContext
        if (Apptor.runningEngine() == null) ApptorLog.adoptSavedLevel(applicationContext)
        try {
            if (savedInstanceState == null) onTap(intent)
        } catch (e: Exception) {
            ApptorLog.error("the push tap could not be handled", e)
        } finally {
            finish()
        }
    }

    private fun onTap(intent: Intent?) {
        val deliveryId = intent?.getStringExtra(EXTRA_DELIVERY_ID)
        val link = linkUri(intent?.getStringExtra(EXTRA_LINK))
        PushPayload.deliveryUuidOf(deliveryId)?.let { PushEvents.recordAsync(this, PushEvents.OPENED, it) }

        val handler = Apptor.runningEngine()?.options?.urlHandler
        if (link != null && handler != null) {
            val opened = try {
                handler.open(NewTaskContext(applicationContext), link)
            } catch (e: Exception) {
                ApptorLog.error("ApptorOptions.urlHandler threw; the app is opened instead", e)
                false
            }
            if (opened) return
        }
        launchApp(link, deliveryId)
    }

    private fun launchApp(link: Uri?, deliveryId: String?) {
        val launch = packageManager.getLaunchIntentForPackage(packageName)
        if (launch == null) {
            ApptorLog.warn("the app has no launcher activity; the push tap opened nothing")
            return
        }
        launch.data = link
        // NEW_TASK: started from outside the app's task. CLEAR_TOP + SINGLE_TOP: when the
        // app's task is alive, the launcher activity gets the intent in onNewIntent (with
        // or without a link) instead of the task merely coming to the front with nothing
        // delivered; activities above it in that task are finished.
        launch.addFlags(LAUNCH_FLAGS)
        val id = deliveryId ?: ""
        launch.putExtra(EXTRA_DELIVERY_ID, id)
        launch.putExtra(EXTRA_TAP_TOKEN, TapTokens.issue(this, id))
        try {
            startActivity(launch)
        } catch (e: ActivityNotFoundException) {
            ApptorLog.warn("the app's launcher activity could not be started")
        }
    }

    companion object {
        const val EXTRA_DELIVERY_ID = "com.apptorai.push.DELIVERY_ID"
        const val EXTRA_LINK = "com.apptorai.push.LINK"
        const val EXTRA_TAP_TOKEN = "com.apptorai.push.TAP_TOKEN"

        const val LAUNCH_FLAGS =
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP

        /** For `Apptor.handleNotificationIntent` (which takes no Context) when the SDK has not started. */
        @Volatile
        var lastContext: android.content.Context? = null

        /** Null unless [raw] parses as a URI with a scheme. */
        fun linkUri(raw: String?): Uri? {
            if (raw.isNullOrBlank()) return null
            val uri = try {
                Uri.parse(raw.trim())
            } catch (e: Exception) {
                return null
            }
            return uri.takeIf { !it.scheme.isNullOrEmpty() }
        }
    }
}
