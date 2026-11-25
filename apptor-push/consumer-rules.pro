# Consumer R8/ProGuard rules for apptor-push, applied to every app that depends on it.
#
# Deliberately empty: the library needs no rules of its own.
# - No reflection and no serialization library: JSON is read and written by hand with
#   the platform's org.json.
# - ApptorTapActivity is kept by its manifest entry (AGP's generated rules).
# - QueueFlushWorker is kept, name and constructor, by WorkManager's own consumer rules,
#   so work enqueued by one app version still runs after an update.
# - firebase-messaging is compileOnly and supplied by the app, which keeps what it needs.
#
# Checked with R8 (minified sample release build): no missing-class warnings, and both
# classes above keep their names. Add a rule here only for a new reflective lookup.
