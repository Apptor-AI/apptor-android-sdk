package com.apptorai.push.sample

import android.app.Application
import android.util.Log
import com.apptorai.push.Apptor
import com.apptorai.push.ApptorOptions
import com.apptorai.push.LogLevel
import com.google.firebase.messaging.FirebaseMessaging
import com.onesignal.OneSignal

class SampleApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // A cold start from a notification tap must not lose the tap, so
        // initialize here, not in an activity, whenever a key was saved.
        val prefs = SamplePrefs(this)
        if (prefs.appKey.isNotBlank()) startApptor(this, prefs)
        if (prefs.oneSignalAppId.isNotBlank()) startOneSignal(this, prefs.oneSignalAppId)
    }

    companion object {
        /** True when the Firebase config (google-services.json) was compiled in. */
        fun firebaseConfigured(app: Application): Boolean =
            app.resources.getIdentifier("google_app_id", "string", app.packageName) != 0

        fun startApptor(app: Application, prefs: SamplePrefs) {
            Apptor.initialize(
                app,
                prefs.appKey.trim(),
                ApptorOptions(baseUrl = prefs.baseUrl.trim().ifEmpty { null }, logLevel = LogLevel.DEBUG),
            )
            Apptor.setPushConsent(prefs.consent)
            if (prefs.customerId.isNotBlank()) Apptor.setCustomer(prefs.customerId)
            if (!firebaseConfigured(app)) return
            try {
                // The app, not the SDK, asks Firebase for the token.
                FirebaseMessaging.getInstance().token.addOnSuccessListener { Apptor.setPushToken(it) }
            } catch (e: Exception) {
                Log.w("ApptorSample", "Firebase token unavailable", e)
            }
        }

        fun startOneSignal(app: Application, appId: String) {
            try {
                OneSignal.initWithContext(app, appId)
            } catch (e: Exception) {
                Log.w("ApptorSample", "OneSignal not started", e)
            }
        }
    }
}
