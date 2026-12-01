plugins {
    id("com.android.application")
}

// The Firebase config is the developer's own and is never committed. Without
// it the app still builds and launches; it just cannot get a push token.
if (file("google-services.json").exists()) {
    apply(plugin = "com.google.gms.google-services")
}

android {
    namespace = "com.apptorai.push.sample"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.apptorai.push.sample"
        minSdk = 23
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.1"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":apptor-push"))
    // The app owns its Firebase dependency; the library only compiles against it.
    implementation("com.google.firebase:firebase-messaging:25.0.1")
    // The second push provider. Sample only: the Apptor library never depends on it.
    implementation("com.onesignal:OneSignal:5.11.0")
    implementation("androidx.core:core-ktx:1.17.0")
}
