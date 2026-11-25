plugins {
    id("com.android.library") version "9.5.2" apply false
    id("com.android.application") version "9.5.2" apply false
    // Only applied by :sample, and only when sample/google-services.json exists.
    id("com.google.gms.google-services") version "4.4.4" apply false
    // Publishing of :apptor-push to Maven Central (Central Portal). See RELEASING.md.
    id("com.vanniktech.maven.publish") version "0.37.0" apply false
    id("org.jetbrains.dokka") version "2.3.0" apply false
}
