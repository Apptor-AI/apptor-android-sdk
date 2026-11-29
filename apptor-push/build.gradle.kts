import com.vanniktech.maven.publish.AndroidSingleVariantLibrary
import com.vanniktech.maven.publish.JavadocJar
import com.vanniktech.maven.publish.SourcesJar

plugins {
    id("com.android.library")
    id("org.jetbrains.dokka")
    id("com.vanniktech.maven.publish")
}

android {
    namespace = "com.apptorai.push"
    compileSdk = 36

    defaultConfig {
        minSdk = 23
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    compileOnly("com.google.firebase:firebase-messaging:25.0.1")
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.work:work-runtime-ktx:2.11.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("androidx.test:core-ktx:1.7.0")
    testImplementation("androidx.work:work-testing:2.11.0")
    testImplementation("com.google.firebase:firebase-messaging:25.0.1")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}

// Maven coordinates com.apptor-ai:apptor-push:<VERSION_NAME> (VERSION_NAME is in gradle.properties).
// Credentials and the signing key are never in the repo: they come from the Gradle
// properties mavenCentralUsername / mavenCentralPassword / signingInMemoryKey /
// signingInMemoryKeyPassword, normally passed as ORG_GRADLE_PROJECT_<name> env vars.
mavenPublishing {
    configure(
        AndroidSingleVariantLibrary(
            javadocJar = JavadocJar.Dokka("dokkaGeneratePublicationHtml"),
            sourcesJar = SourcesJar.Sources(),
            variant = "release",
        ),
    )
    coordinates("com.apptor-ai", "apptor-push", providers.gradleProperty("VERSION_NAME").get())

    publishToMavenCentral(automaticRelease = false)
    // Sign only when a key is supplied, so publishToMavenLocal works without one.
    // Maven Central rejects unsigned uploads, so the release workflow always passes it.
    if (providers.gradleProperty("signingInMemoryKey").isPresent) {
        signAllPublications()
    }

    pom {
        name.set("Apptor Push for Android")
        description.set(
            "Registers an Android app's devices with Apptor push notifications, draws the " +
                "notifications Apptor sends and reports their receipt and taps.",
        )
        url.set("https://github.com/Apptor-AI/apptor-android-sdk")
        inceptionYear.set("2026")
        licenses {
            license {
                name.set("MIT License")
                url.set("https://opensource.org/licenses/MIT")
                distribution.set("repo")
            }
        }
        developers {
            developer {
                id.set("apptor")
                name.set("Apptor")
                url.set("https://github.com/Apptor-AI")
            }
        }
        scm {
            url.set("https://github.com/Apptor-AI/apptor-android-sdk")
            connection.set("scm:git:https://github.com/Apptor-AI/apptor-android-sdk.git")
            developerConnection.set("scm:git:ssh://git@github.com/Apptor-AI/apptor-android-sdk.git")
        }
    }
}
