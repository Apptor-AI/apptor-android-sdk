package com.apptorai.push.sample

import android.util.Log
import com.apptorai.push.Apptor
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/**
 * The app's single FirebaseMessagingService: Apptor first, everything else after.
 *
 * OneSignal 5 declares no FirebaseMessagingService of its own (see README,
 * "Two providers"), so there is nothing to forward a message to: a push that
 * is not Apptor's is simply not this service's business. OneSignal receives
 * its own pushes through its manifest-declared receiver and reads its own
 * token itself.
 */
class SampleMessagingService : FirebaseMessagingService() {
    override fun onNewToken(token: String) {
        Apptor.setPushToken(token)
        // OneSignal obtains and refreshes its own FCM registration; it has no public setter to hand a token to.
    }

    override fun onMessageReceived(message: RemoteMessage) {
        if (Apptor.handleMessage(this, message)) return
        Log.d("ApptorSample", "not an Apptor push (from ${message.from}); left to the other provider")
    }
}
