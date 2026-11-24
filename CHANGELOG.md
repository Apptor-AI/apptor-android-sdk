# Changelog

## 0.1.0 (unreleased)

- First release: device registration, customer link, consent, logout.
- Notifications drawn by the SDK (title, body, optional image) with a `received` receipt, and tap reporting (`opened`) with link opening and `ApptorOptions.urlHandler`.
- `Apptor.handleMessage` and `Apptor.handleNotificationIntent` for routing next to another push provider.
- Offline request queue with ordered, idempotent writes and WorkManager retries.
- `sample/` app (second provider: OneSignal) and integration guide in `sample/README.md`.
