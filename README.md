# Apptor Push for Android

Kotlin library (`apptor-push`) that registers an Android app's devices with Apptor push notifications, draws the notifications Apptor sends and reports their receipt and taps. Android 6.0+ (minSdk 23), MIT licensed. Pre-release 0.1.0: the API may still change.

The SDK declares no `FirebaseMessagingService` and never asks Firebase for a token, so it sits next to your own Firebase setup and any other push provider. You pass it the token and the messages.

## Install

```kotlin
dependencies {
    implementation("com.apptor-ai:apptor-push:0.1.0")   // not published yet
    implementation("com.google.firebase:firebase-messaging:<your version>")
}
```

The library only compiles against `firebase-messaging`; your app brings it and its `google-services.json`. The library is built and tested against `firebase-messaging` 25.0.1, which keeps the minSdk 23 floor (26.x requires minSdk 24, so an app on 26.x needs minSdk 24 itself). Until a release is published, use the module directly: `implementation(project(":apptor-push"))`.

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
import com.apptorai.push.Apptor
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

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

Every request carries your app key (`X-Apptor-App-Key`) and, when you provide one through `ApptorOptions.authHandler`, a signed identity token for the customer (`X-Apptor-Identity`). Nothing is sent before `Apptor.initialize`. Registration is not sent until a push token exists, but a `logout` request (installation id and `seq` only) is sent even if no token was ever set, and receipts and taps are sent for pushes you handle.

**Device registration** (when the device state changes, and at least every 24 hours while the app is used):

| Field | Source |
|---|---|
| `installationId` | a random per-install UUID the SDK generates and keeps in the app's no-backup storage; not a hardware or advertising id. New after a reinstall or clearing app data; NOT cleared by `logout`. While a customer is set, Apptor links it to the customer id server-side |
| `seq` | a counter, per install, that rises with every register and logout so the server can ignore stale writes |
| `platform` | the constant `android` |
| `token`, `tokenType` | the push token you pass to `setPushToken` (`fcm_token` or `fid`) |
| `customerId` | what you pass to `setCustomer`; omitted after `logout` |
| `pushConsent` | what you pass to `setPushConsent` (default false) |
| `osPushAllowed` | whether the OS currently lets the app show notifications |
| `appVersion` | your app's version name |
| `sdkVersion` | this library's version |
| `osVersion` | the Android release (`Build.VERSION.RELEASE`) |
| `locale`, `timezone` | the device language tag and time-zone id |

**Logout** sends the installation id and `seq`, even when no token was ever set. **Events** (`received` when a push is delivered, `opened` when its notification is tapped) send the installation id, the delivery id from the push, the event type and a timestamp.

**Not collected:** advertising id, location, contacts, device model or hardware identifiers, IP address beyond what any network request exposes, or anything about other apps. When a push carries an image the SDK downloads it from the https address in the push.

Stored on the device, all in the app's no-backup storage (`noBackupFilesDir`), never backed up:

- `apptor-installation.json`: the installation id and the `seq` counter.
- `apptor-state.json`: the push token and its type, the customer id, the consent flag, the last registration sent (app, SDK and OS versions, locale, timezone, notification-allowed flag), and the pending-logout state.
- `apptor-queue.json`: requests not yet delivered (registers, logouts, events), which can hold the same values as above.
- `apptor-receive-config.json`: the API address, app key and notification channel, so a push that starts the process before `initialize` can be drawn and reported.
- `apptor-recent-deliveries.json`: delivery ids of recent pushes, to draw and report each once.
- `apptor-tap-tokens.json`: one-time tokens that recognise a tap.

The app key and API address are also in the work request WorkManager keeps for retrying delivery. Log output (tag `ApptorPush`) never contains the push token or identity token.

## Licence

MIT, see [LICENSE](LICENSE).
