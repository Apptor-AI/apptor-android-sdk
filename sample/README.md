# Apptor Push for Android: integration guide

Android 6.0+ (minSdk 23), Kotlin or Java. The library is `apptor-push`; this folder is a working sample app that routes pushes to Apptor first and to a second provider (OneSignal) second.

Apptor never declares a `FirebaseMessagingService`, never asks Firebase for a token and never asks for the notification permission. Those belong to your app; you hand the SDK the token and the messages.

## 1. Install

```kotlin
// the app module's build.gradle.kts
implementation("com.apptor-ai:apptor-push:0.1.0")   // not published yet
implementation("com.google.firebase:firebase-messaging:<your version>")
```

The library compiles against `firebase-messaging` but does not bring it: your app owns the Firebase dependency and its `google-services.json`. The library is built and tested against `firebase-messaging` 25.0.1, which keeps the minSdk 23 floor; 26.x itself needs minSdk 24, so an app on 26.x needs minSdk 24.

Until the library is published, depend on the module: `implementation(project(":apptor-push"))`.

## 2. Initialize

Once, from `Application.onCreate`, so a process started by a notification tap is ready before any activity:

```kotlin
import android.app.Application
import com.apptorai.push.Apptor
import com.apptorai.push.ApptorOptions

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Apptor.initialize(
            this,
            appKey = "YOUR_APP_KEY",
            options = ApptorOptions(baseUrl = "https://<push api host>/push/v1"),
        )
    }
}
```

Set `baseUrl` explicitly for now: the per-environment addresses behind `ApptorOptions.environment` are not published yet, and without either the SDK logs an error and stays off. Calls made before `initialize` are logged and ignored.

## 3. Token

```kotlin
FirebaseMessaging.getInstance().token.addOnSuccessListener { Apptor.setPushToken(it) }
```

and in your service's `onNewToken` (below). `TokenType.FID` exists for when you only have a Firebase installation id.

## 4. Routing: Apptor first, second provider second

Declare your own service (the SDK has none) and let Apptor see each message first:

```kotlin
import com.apptorai.push.Apptor
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

class AppMessagingService : FirebaseMessagingService() {
    override fun onNewToken(token: String) {
        Apptor.setPushToken(token)
        // ...and any other provider that wants the token
    }

    override fun onMessageReceived(message: RemoteMessage) {
        if (Apptor.handleMessage(this, message)) return   // an Apptor push: drawn and reported
        // not Apptor's: hand it to your other provider(s) here
    }
}
```

```xml
<service android:name=".AppMessagingService" android:exported="false">
    <intent-filter>
        <action android:name="com.google.firebase.MESSAGING_EVENT" />
    </intent-filter>
</service>
```

`handleMessage` returns false, doing nothing, for any message that is not Apptor's. For an Apptor message it draws the notification (once per delivery) and reports its receipt. It may block up to about 10 seconds while the image downloads, so call it from the service thread FCM gives you, not the main thread.

### Two providers: what the sample verifies and what it does not

**Deliberate deviation:** the sample does not forward non-Apptor messages to OneSignal, although the plan's routing was "Apptor first, then OneSignal". OneSignal 5 offers no public call to receive a forwarded `RemoteMessage` or token (it registers its own broadcast receiver instead), so there is nothing correct to forward to.

OneSignal 5 declares no `FirebaseMessagingService`. The sample's merged manifest shows what it declares instead: a `com.onesignal.notifications.receivers.FCMBroadcastReceiver` registered at priority 999 on `com.google.android.c2dm.intent.RECEIVE`, next to Firebase's own `FirebaseInstanceIdReceiver`, which dispatches to your `FirebaseMessagingService`. OneSignal's receiver can abort the (ordered) broadcast; the class does call `abortBroadcast`. OneSignal also obtains and refreshes its own FCM registration and has no public call to hand it a token or a `RemoteMessage`. So:

- Your service's `onNewToken` gives the token to Apptor only; OneSignal does not need it.
- Your service's `onMessageReceived` is where Apptor pushes arrive. Whether a OneSignal push also reaches it depends on the abort above; do not forward a `RemoteMessage` to OneSignal, there is no API for that.
- Two providers on one FCM sender is the real-device question in [COEXISTENCE.md](COEXISTENCE.md), not yet run. Treat the description above as read from the manifest and bytecode, not from observed behaviour.

## 5. Customer, logout, consent

```kotlin
Apptor.setCustomer("customer-123")   // your own id for the signed-in user, at most 255 characters
Apptor.logout()                      // unlinks the customer; the device stays registered, its consent kept
Apptor.setPushConsent(true)          // off until you call this
```

Consent defaults to off. Persist the user's choice yourself and call `setPushConsent` at launch; the sample keeps it in `SharedPreferences`. To prove who the customer is, pass an `authHandler` in `ApptorOptions` returning a signed identity token for the id (called on a background thread, up to 10 s).

## 6. Android 13+ permission

The SDK does not ask. Request it yourself, at a moment that makes sense to the user:

```kotlin
if (Build.VERSION.SDK_INT >= 33 &&
    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
}
```

Declare `<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />` in your manifest. Without the permission the SDK draws nothing and registers the device with `osPushAllowed = false`.

## 7. Notification icon and colour

Apptor draws with the same meta-data FCM reads, so one declaration serves both. Use a white-on-transparent vector or PNG:

```xml
<meta-data android:name="com.google.firebase.messaging.default_notification_icon"
           android:resource="@drawable/ic_stat_notify" />
<meta-data android:name="com.google.firebase.messaging.default_notification_color"
           android:resource="@color/notification_accent" />
```

Without it the SDK falls back to the app icon, which many devices render as a grey square. The channel is `ApptorOptions.notificationChannelId` (default `promotions`).

## 8. Taps

Tapping an Apptor notification opens a hidden SDK activity that reports the tap, offers the link to `ApptorOptions.urlHandler` and otherwise starts your launcher activity with the link as `intent.data`. Recognise it in that activity:

```kotlin
import android.content.Intent
import android.os.Bundle
import com.apptorai.push.Apptor

// in your launcher activity:
override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    if (savedInstanceState == null) route(intent)      // fresh launch only
}

override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    route(intent)
}

private fun route(intent: Intent) {
    if (!Apptor.handleNotificationIntent(intent)) return
    val link = intent.data ?: return
    if (isOneOfMyLinks(link)) open(link)               // isOneOfMyLinks and open are YOUR code: validate, then navigate
}
```

- `handleNotificationIntent` is true **once per tap**, not once per call: call it on a fresh launch and from `onNewIntent`, never on a recreate such as rotation.
- A `true` result does **not** make `intent.data` trusted. Your launcher activity is exported, so any app can send it an intent. Check scheme, host and path against what you expect before acting, exactly as for any deep link. The sample accepts only `https` links on `example.com`.

## Run the sample

```
./gradlew :sample:assembleDebug
```

It builds and launches without Firebase. For real pushes put your own `google-services.json` in `sample/` (git-ignored; the Google services plugin is only applied when the file exists), then fill the app key, base URL and customer id on the screen and press Initialize. Enter an optional OneSignal app id to start the second provider.
