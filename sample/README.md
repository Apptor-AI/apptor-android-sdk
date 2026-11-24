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

From Java every call is static on `Apptor`, and `ApptorOptions.Builder` sets only what you need (the `ApptorOptions` constructor also has Java overloads, but they only cover leading arguments):

```java
import com.apptorai.push.Apptor;
import com.apptorai.push.ApptorOptions;

public class App extends Application {
    @Override public void onCreate() {
        super.onCreate();
        Apptor.initialize(this, "YOUR_APP_KEY", new ApptorOptions.Builder()
                .baseUrl("https://<push api host>/push/v1")
                .authHandler(customerId -> myBackend.apptorIdentityToken(customerId))   // see section 5
                .build());
    }
}

// elsewhere
Apptor.setPushToken(token);                 // TokenType.FCM_TOKEN unless you pass TokenType.FID
Apptor.setCustomer("customer-123");
Apptor.setPushConsent(true);
if (Apptor.handleMessage(this, message)) return;   // in onMessageReceived
```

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

Consent defaults to off. Persist the user's choice yourself and call `setPushConsent` at launch; the sample keeps it in `SharedPreferences`. `logout()` with no customer set does nothing.

**The identity token is required for customers to receive pushes, unless your Apptor app's identity mode is set to `off`.** Under the default (`required`) a register without a valid identity token never links the device to the customer (the backend answers `identity: "anonymous"`; the SDK logs a warning), and Apptor sends only to identity-verified devices. So pass an `authHandler` in `ApptorOptions`: it is called on a background thread right before each register that carries a customer is sent, may block up to 10 s, and returns the token or null.

The token is minted by **your own backend** (the app asks it, for the signed-in user); never sign it in the app. It is a JWT:

| Part | Rule |
|---|---|
| `alg` | `ES256` (P-256) or `RS256` only, signed with a private key whose public key is configured on your Apptor push app (up to two keys, for rotation; an optional `kid` header picks one) |
| `sub` | the customer id your `authHandler` receives (the `setCustomer` value, trimmed) |
| `aud` | your app key id: the first 12 characters of the random part of the app key `pk.<env>.<tenant>.<random>` (a string, or an array containing it) |
| `iat`, `exp` | seconds since the epoch; `exp` at most 3600 s after `iat`; 60 s clock skew allowed |
| `tenant` | must be absent: a token with a `tenant` claim is rejected |

The SDK never stores or logs the token, and asks again for every register, so a token that lives a few minutes is enough.

## 6. Android 13+ permission

The SDK does not ask. Request it yourself, at a moment that makes sense to the user:

```kotlin
if (Build.VERSION.SDK_INT >= 33 &&
    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
}
```

Declare `<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />` in your manifest. Without the permission the SDK draws nothing and registers the device with `osPushAllowed = false`, and Apptor does not send to it. The same holds when the user blocks the Apptor channel (`promotions` by default) or turns the app's notifications off.

The dialog only pauses your activity; the SDK re-checks on every activity resume and registers again only if the answer changed. To send it straight away, tell the SDK when the dialog answers:

```kotlin
override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
    super.onRequestPermissionsResult(requestCode, permissions, grantResults)
    Apptor.refreshPermission()   // a no-op when nothing changed
}
```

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

Tapping an Apptor notification opens a hidden SDK activity that reports the tap, offers the link to `ApptorOptions.urlHandler` and otherwise starts your launcher activity with the link as `intent.data`, with `FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_CLEAR_TOP | FLAG_ACTIVITY_SINGLE_TOP`: when your app is already running, the launcher activity gets the tap in `onNewIntent` (activities above it in its task are closed). If your launcher activity is a splash screen that finishes itself, a new instance is started instead, on top of your task.

`urlHandler` is called on the main thread with a `Context` that is your application context, not an activity; every `startActivity` through it adds `FLAG_ACTIVITY_NEW_TASK`, so what you start opens in your app's own task.

Recognise the tap in your launcher activity:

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
- For an Apptor tap it reads and rewrites a small file (the one-time tap token) on the calling thread, and the SDK's tap activity writes it when it issues the token: with StrictMode on you will see disk read/write warnings from the SDK on the main thread. Any other intent touches no file.
- A `true` result does **not** make `intent.data` trusted. Your launcher activity is exported, so any app can send it an intent. Check scheme, host and path against what you expect before acting, exactly as for any deep link. The sample accepts only `https` links on `example.com`.

## Run the sample

```
./gradlew :sample:assembleDebug
```

It builds and launches without Firebase. For real pushes put your own `google-services.json` in `sample/` (git-ignored; the Google services plugin is only applied when the file exists), then fill the app key, base URL and customer id on the screen and press Initialize. Enter an optional OneSignal app id to start the second provider.
