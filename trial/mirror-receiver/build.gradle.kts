plugins {
    id("com.android.application") version "8.6.1"
    id("org.jetbrains.kotlin.android") version "2.0.21"
}

val trialHostProperty = providers.gradleProperty("masachTrialHost")
val trialLanIpProperty = providers.gradleProperty("masachTrialLanIp")
if (trialHostProperty.isPresent != trialLanIpProperty.isPresent) {
    throw GradleException("masachTrialHost and masachTrialLanIp must be provided together")
}

val trialHostRaw: String? = if (trialHostProperty.isPresent) trialHostProperty.get() else null
val trialLanIpRaw: String? = if (trialLanIpProperty.isPresent) trialLanIpProperty.get() else null

fun validateTrialLanHost(raw: String): String {
    val hostPattern = Regex(
        """^(?=.{1,253}$)[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+$""",
    )
    if (raw.any { it.code < 0x21 || it.code > 0x7E } || !hostPattern.matches(raw)) {
        throw GradleException("masachTrialHost must be an exact DNS hostname without scheme, port, path or IP")
    }
    val host = raw.lowercase()
    val labels = host.split('.')
    if (host == "localhost" || labels.size < 2 || labels.last().all { it.isDigit() }) {
        throw GradleException("masachTrialHost must be an exact DNS hostname without scheme, port, path or IP")
    }
    return host
}

fun validateTrialLanIp(raw: String) {
    val octetPattern = Regex("""^(?:0|[1-9][0-9]{0,2})$""")
    val parts = raw.split('.')
    if (parts.size != 4 || parts.any { !octetPattern.matches(it) }) {
        throw GradleException("masachTrialLanIp must be a single RFC1918 IPv4 address")
    }
    val octets = parts.map { it.toInt() }
    val isRfc1918 = octets.all { it in 0..255 } && (
        octets[0] == 10 ||
            (octets[0] == 172 && octets[1] in 16..31) ||
            (octets[0] == 192 && octets[1] == 168)
        )
    if (!isRfc1918) {
        throw GradleException("masachTrialLanIp must be a single RFC1918 IPv4 address")
    }
}

val trialLanHost: String? = trialHostRaw?.let {
    val host = validateTrialLanHost(it)
    validateTrialLanIp(trialLanIpRaw!!)
    host
}
val trialLanIp: String? = if (trialLanHost != null) trialLanIpRaw else null
val trialLanRouteEnabled = trialLanHost != null

android {
    namespace = "io.github.davidrotner.masach.trial.mirroring"
    compileSdk = 34

    defaultConfig {
        applicationId = "io.github.davidrotner.masach.trial"
        minSdk = 28
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0-trial"

        buildConfigField("boolean", "MASACH_TRIAL_LAN_ROUTE_ENABLED", trialLanRouteEnabled.toString())
        buildConfigField("String", "MASACH_TRIAL_HOST", "\"${trialLanHost ?: ""}\"")
        buildConfigField("String", "MASACH_TRIAL_LAN_IP", "\"${trialLanIp ?: ""}\"")
        buildConfigField("int", "MASACH_TRIAL_LAN_PORT", "8454")

        ndk {
            // Trial targets only the two documented TV ARM ABIs.
            abiFilters += listOf("armeabi-v7a", "arm64-v8a")
        }
    }

    // Deliberately no release signingConfig: this trial APK is never production-signed.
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

    buildFeatures {
        buildConfig = true
    }

    sourceSets {
        getByName("main") {
            // Narrow source reuse: no-WebRTC receiver guard and pairing lifecycle only.
            java.srcDir("../../app/src/main/java/io/github/davidrotner/masach/remote/mirroring")
            java.srcDir("../../app/src/main/java/io/github/davidrotner/masach/remote/pairing")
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

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    // Exact Maven Central artifact, checksum pinned in gradle/verification-metadata.xml
    // (AAR SHA-256 a7fce0bd117e52e7dcf5f89a8a706ff4b7c03fb54f496fb404a03f87b215e343).
    implementation("io.github.webrtc-sdk:android:150.7871.10")
    // Strict opt-in host route uses OkHttp's custom Dns while preserving
    // hostname SNI, platform trust and mTLS. Same maintained 4.x patch as :app.
    implementation("com.squareup.okhttp3:okhttp:4.12.1")

    testImplementation("junit:junit:4.13.2")
}
