# Apptor Push for Android

Kotlin library (`apptor-push`) that registers an Android app's devices with Apptor push notifications, draws the notifications Apptor sends and reports their receipt and taps. Android 6.0+ (minSdk 23), MIT licensed. Pre-release 0.1.1: the API may still change.

The SDK declares no `FirebaseMessagingService` and never asks Firebase for a token, so it sits next to your own Firebase setup and any other push provider. You pass it the token and the messages.

## Install

From Maven Central (`mavenCentral()` in your repositories):

```kotlin
dependencies {
    implementation("com.apptor-ai:apptor-push:0.1.1")
    // Your app provides Firebase Cloud Messaging; the SDK does not pull it in.
    implementation("com.google.firebase:firebase-messaging:<your version>")
}
```

The library only compiles against `firebase-messaging`; your app brings it and its `google-services.json`. The library is built and tested against `firebase-messaging` 25.0.1, which keeps the minSdk 23 floor (26.x requires minSdk 24, so an app on 26.x needs minSdk 24 itself). Your app needs no extra R8/ProGuard rules for the SDK (see `apptor-push/consumer-rules.pro`). To build against a local checkout instead, use `implementation(project(":apptor-push"))`, or run `./gradlew :apptor-push:publishToMavenLocal` and add `mavenLocal()`.

## Initialize

From `Application.onCreate`:

```kotlin
Apptor.initialize(this, "YOUR_APP_KEY")
Apptor.setCustomer("customer-123")
Apptor.setPushConsent(true)   // off until you call this
```

The SDK talks to the public push gateway, `https://apptor-apim.azure-api.net/push/v1`, the same address for every environment: the gateway picks dev, staging or production from the app key's prefix (`pk.<env>.…`), so use the app key of the environment you want. `ApptorOptions.environment` is kept for compatibility and changes nothing. Set `ApptorOptions.baseUrl` (including its `push/v1` prefix) only to reach another server, such as a backend on your machine.

The gateway rate-limits per app key and IP address. A `429 Too Many Requests` (or a `503`) never loses a request: it stays queued, nothing is sent until its `Retry-After` has passed (at most an hour), and WorkManager retries with exponential backoff from 30 s.

## Identity token: required for customers to receive pushes

**Under the backend's default app setting (identity mode `required`), pass an `authHandler`, or no customer ever receives a push.** A register whose identity token is missing or invalid never links the device to the customer (the backend answers `identity: "anonymous"` and the SDK logs a warning), and Apptor sends only to identity-verified devices. Only an app whose identity mode is set to `off` in Apptor works without one.

```kotlin
ApptorOptions(
    authHandler = { customerId -> myBackend.apptorIdentityToken(customerId) },   // background thread, up to 10 s
)
```

The token is minted by **your own backend**, never in the app (the signing key must not ship in an APK). It is a JWT:

- signed with `ES256` (P-256) or `RS256`, with a private key whose public key is configured on your Apptor push app (up to two, for rotation; an optional `kid` header picks one). No other algorithm is accepted.
- `sub`: the customer id your `authHandler` receives (the `setCustomer` value, trimmed).
- `aud`: your app key id, the first 12 characters of the random part of the app key (`pk.<env>.<tenant>.<random>`); a string, or an array containing it.
- `iat` and `exp`, in seconds, with `exp` at most 3600 s after `iat` (60 s of clock skew is allowed).
- no `tenant` claim: a token carrying one is rejected (the tenant comes from the app key).

The SDK asks for the token right before each register that carries a customer is sent, so a short-lived token is fine. It is never stored or logged.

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

## Find this install's id (for test pushes)

A test push is sent to one installation id. Read it after `Apptor.initialize` with `Apptor.installationId()` (Java: the same static call): the lower-case UUID the SDK registers the device with (`installationId` on every register). It stays the same for the life of the install and is not copied to a new phone by Auto Backup. It returns `null` before `initialize`, or if the id cannot be read; it reads a small file on the calling thread. The sample app shows it with a copy button.

```kotlin
Log.d("Apptor", "installation id: ${Apptor.installationId()}")
```

## Android 13+ notification permission

The SDK never asks for `POST_NOTIFICATIONS`; your app must declare it and request it at a suitable moment (API 33+). Without it nothing is drawn, and the device is registered with `osPushAllowed = false`; Apptor sends only to devices registered with `osPushAllowed = true`. The SDK re-checks on every activity resume and registers again when the answer changed (so a grant from the permission dialog is picked up); call `Apptor.refreshPermission()` from `onRequestPermissionsResult` to send it at once. `osPushAllowed` follows the same rule as drawing: app notifications on, the permission (API 33+), and the Apptor channel (`promotions` by default) not blocked.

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
| `osPushAllowed` | whether the OS currently lets the app show notifications on the Apptor channel |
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
- `apptor-receive-config.json`: the API address, app key, notification channel and log level, so a push that starts the process before `initialize` can be drawn and reported (and logs at your level).
- `apptor-recent-deliveries.json`: delivery ids of recent pushes, to draw and report each once.
- `apptor-tap-tokens.json`: one-time tokens that recognise a tap.
- `com.apptorai.push.rate_limit` (shared preferences): the time before which nothing is sent, after the API answered with a `Retry-After`.

The app key and API address are also in the work request WorkManager keeps for retrying delivery. Log output (tag `ApptorPush`) never contains the push token, identity token or app key, and `LogLevel.NONE` silences all of it.

## Licence

MIT, see [LICENSE](LICENSE).
