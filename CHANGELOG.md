# Changelog

## 0.1.1 (2026-12-01)

- Initializing with a different app key or base URL than the last register (for example a build switched from the development key to the staging key) now registers the device at once. Before, the device registered with the new environment only when its state changed or after 24 hours, so that environment could not reach it until then. The SDK stores a SHA-256 of the key and URL, never the key. After this update every device registers once more on its next start.
- A queued flush that WorkManager had scheduled before the app started with another app key or base URL now sends with the newest ones (from the last `initialize`), not the ones it was scheduled with. Before, it could send the new environment's register with the old key.

## 0.1.0 (2026-11-29)

- First release: device registration, customer link, consent, logout.
- Notifications drawn by the SDK (title, body, optional image) with a `received` receipt, and tap reporting (`opened`) with link opening and `ApptorOptions.urlHandler`.
- `Apptor.handleMessage` and `Apptor.handleNotificationIntent` for routing next to another push provider.
- Offline request queue with ordered, idempotent writes and WorkManager retries.
- `sample/` app (second provider: OneSignal) and integration guide in `sample/README.md`.
- `Apptor.refreshPermission()`, and a re-check on every activity resume: a change of `osPushAllowed` (permission, app notifications, or the Apptor channel blocked) is registered at once.
- Java: static calls on `Apptor`, default arguments as overloads, `ApptorOptions.Builder`.
- `ApptorOptions.urlHandler` gets an application context whose activity starts open a new task; tap launches use `CLEAR_TOP | SINGLE_TOP` so a running app gets `onNewIntent`.
- The push API address is built in: every `ApptorEnvironment` uses the public gateway `https://apptor-apim.azure-api.net/push/v1`, which picks the environment from the app key's prefix, so `baseUrl` is no longer needed (it still overrides the gateway). `ApptorOptions.environment` is kept and has no effect.
- A `429` (the gateway's per app key and IP rate limit) or `503` with `Retry-After` keeps the request queued and sends nothing until the wait has passed (capped at an hour, also in a new process); without the header the WorkManager backoff applies. Neither is ever dropped.
- `logout()` with no customer set is a no-op. `LogLevel.NONE` silences every log line, also before `initialize` in a cold process.
- `Apptor.installationId()` (`@JvmStatic`): this install's lower-case installation id, the one registers carry and test pushes are sent to; `null` before `initialize`. Shown, with a copy button, in the sample app.
