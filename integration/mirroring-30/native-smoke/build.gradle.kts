plugins {
    id("com.android.application") version "8.6.1"
    id("org.jetbrains.kotlin.android") version "2.0.21"
}

android {
    namespace = "io.github.davidrotner.masach.diag.nativesmoke"
    compileSdk = 34

    defaultConfig {
        applicationId = "io.github.davidrotner.masach.diag.nativesmoke"
        minSdk = 28
        targetSdk = 34
        versionCode = 2
        versionName = "0.2.0-diag"

        ndk {
            // Diagnostic targets the untested 32-bit ARM TV ABI only.
            abiFilters += listOf("armeabi-v7a")
        }
    }

    // Deliberately no release signingConfig or production keys: test-only debug build.
    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    sourceSets {
        getByName("main") {
            // Read-only reuse of the shared no-WebRTC receiver guard source.
            // No app build/manifest/source is modified.
            java.srcDir("../../../app/src/main/java/io/github/davidrotner/masach/remote/mirroring")
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
        resources {
            excludes += setOf("/META-INF/{AL2.0,LGPL2.1}")
        }
    }
}

dependencies {
    // Same pinned Maven Central artifact as trial/mirror-receiver.
    // checksum pinned in gradle/verification-metadata.xml
    // (AAR SHA-256 a7fce0bd117e52e7dcf5f89a8a706ff4b7c03fb54f496fb404a03f87b215e343).
    implementation("io.github.webrtc-sdk:android:150.7871.10")
}
