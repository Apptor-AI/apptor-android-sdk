# Two providers on one device: results

**Status: not run yet.** This needs a real Android 14+ phone, the Firebase project, and an Apptor app registered against the dev backend (Task 2.4 steps 2-4). Nothing below has been observed.

## Setup

- Phone / Android version: _
- Sample build (commit): _
- Apptor environment / app: _
- OneSignal app id: _
- Both providers use the same Firebase project and FCM sender: _

## Results

For each cell record: **shown** (notification appeared), and for Apptor pushes also `received_at` set and, after a tap, `opened_at` set (`push_deliveries`, `status = 'accepted'`).

| App state | Provider | Shown? | received_at? | opened_at after tap? | Notes |
|---|---|---|---|---|---|
| Foreground | Apptor | | | | |
| Foreground | OneSignal | | n/a | n/a | |
| Background | Apptor | | | | |
| Background | OneSignal | | n/a | n/a | |
| Swiped away | Apptor | | | | |
| Swiped away | OneSignal | | n/a | n/a | |

Extra check, tap while the app is already running (foreground and background), once with no link and once with a link. The SDK starts the launcher activity with `NEW_TASK | CLEAR_TOP | SINGLE_TOP` (asserted in `TapTest`), so the existing launcher activity should get `onNewIntent`, with anything above it in the task closed, rather than the task merely coming to the front with nothing delivered. Does the sample show "Opened from an Apptor notification (no link)" for the first, and route the link for the second? Result: _

Also record: with the OneSignal push, did Apptor queue anything (it must not)?

## Pass gate

In all three states, every OneSignal push shows and every Apptor push shows with `received_at` set. Any miss blocks Stage 5.

**Verdict: not run yet.**
