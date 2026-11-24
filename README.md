# Apptor Push for Android

Kotlin library (`apptor-push`) that registers an Android app's devices with Apptor push notifications, draws the notifications Apptor sends and reports their receipt and taps. Android 6.0+ (minSdk 23), MIT licensed. Pre-release 0.1.0: the API may still change.

The SDK declares no `FirebaseMessagingService` and never asks Firebase for a token, so it sits next to your own Firebase setup and any other push provider. You pass it the token and the messages.

## Install

```kotlin
dependencies {
    implementation("com.apptorai:apptor-push:0.1.0")   // coordinates provisional until the first release
    implementation("com.google.firebase:firebase-messaging:<your version>")
}
```

The library only compiles against `firebase-messaging`; your app brings it and its `google-services.json`. (`firebase-messaging` 26.x requires minSdk 24; 25.x supports 23.) Until a release is published, use the module directly: `implementation(project(":apptor-push"))`.

## Initialize

From `Application.onCreate`:

```kotlin
Apptor.initialize(this, "YOUR_APP_KEY", ApptorOptions(baseUrl = "https://<push api host>/push/v1"))
Apptor.setCustomer("customer-123")
Apptor.setPushConsent(true)   // off until you call this
```

Set `baseUrl` for now: the built-in environment addresses are not published yet.

## Route messages and the token

```kotlin
class AppMessagingService : FirebaseMessagingService() {
    override fun onNewToken(token: String) = Apptor.setPushToken(token)

    override fun onMessageReceived(message: RemoteMessage) {
        if (Apptor.handleMessage(this, message)) return   // Apptor's push: drawn and reported
        // anything else: your other provider
    }
}
```

Declare the service for `com.google.firebase.MESSAGING_EVENT`, and call `Apptor.handleNotificationIntent(intent)` from your launcher activity on a fresh launch and in `onNewIntent` (true once per tap; validate `intent.data` before routing). The full guide, with the manifest entries, a notification icon, logout and a working two-provider sample, is in [sample/README.md](sample/README.md).

## Android 13+ notification permission

The SDK never asks for `POST_NOTIFICATIONS`; your app must declare it and request it at a suitable moment (API 33+). Without it nothing is drawn, and the device is registered with `osPushAllowed = false`.

## Privacy: what the SDK collects and sends

Every request carries your app key (`X-Apptor-App-Key`) and, when you provide one through `ApptorOptions.authHandler`, a signed identity token for the customer (`X-Apptor-Identity`). Nothing is sent before `Apptor.initialize`, and nothing without a push token.

**Device registration** (when the device state changes, and at least every 24 hours while the app is used):

| Field | Source |
|---|---|
| `installationId` | random UUID the SDK generates and keeps in the app's no-backup storage; not a hardware or advertising id |
| `platform` | the constant `android` |
| `token`, `tokenType` | the push token you pass to `setPushToken` (`fcm_token` or `fid`) |
| `customerId` | what you pass to `setCustomer`; omitted after `logout` |
| `pushConsent` | what you pass to `setPushConsent` (default false) |
| `osPushAllowed` | whether the OS currently lets the app show notifications |
| `appVersion` | your app's version name |
| `sdkVersion` | this library's version |
| `osVersion` | the Android release (`Build.VERSION.RELEASE`) |
| `locale`, `timezone` | the device language tag and time-zone id |

**Logout** sends the installation id. **Events** (`received` when a push is delivered, `opened` when its notification is tapped) send the installation id, the delivery id from the push, the event type and a timestamp.

**Not collected:** advertising id, location, contacts, device model or hardware identifiers, IP address beyond what any network request exposes, or anything about other apps. When a push carries an image the SDK downloads it from the https address in the push.

Stored on the device (no-backup storage): the installation id and its counter, the queue of unsent requests, the last settings needed to draw a push, and short lists of recent delivery ids and one-time tap tokens. Log output (tag `ApptorPush`) never contains the push token or identity token.

## Licence

MIT, see [LICENSE](LICENSE).
