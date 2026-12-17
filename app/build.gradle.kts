import java.util.Properties
import java.util.concurrent.TimeUnit
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Deterministic per-variant asset generated at build time (never checked in).
// The checker contract requires exact six keys, UTF-8 JSON <= 4096 bytes.
abstract class GenerateBuildMetadataTask : DefaultTask() {
    @get:Input
    abstract val schema: Property<Int>

    @get:Input
    abstract val packageName: Property<String>

    @get:Input
    abstract val versionName: Property<String>

    @get:Input
    abstract val versionCode: Property<Int>

    @get:Input
    abstract val channel: Property<String>

    @get:Input
    abstract val revision: Property<String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    private fun jsonString(value: String): String = buildString {
        append('"')
        for (char in value) {
            when (char) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (char < ' ') {
                    append("\\u").append(char.code.toString(16).padStart(4, '0'))
                } else {
                    append(char)
                }
            }
        }
        append('"')
    }

    @TaskAction
    fun generate() {
        // AGP treats this output directory as the assets root, so write the
        // asset-relative path masach/build-metadata.json (packaged under assets/).
        // Clear stale generated output so path/schema changes cannot leave extras.
        val root = outputDir.get().asFile
        root.deleteRecursively()
        val assetDir = root.resolve("masach")
        assetDir.mkdirs()
        val json = buildString {
            append("{\n")
            append("  \"schema\": ").append(schema.get()).append(",\n")
            append("  \"package\": ").append(jsonString(packageName.get())).append(",\n")
            append("  \"versionName\": ").append(jsonString(versionName.get())).append(",\n")
            append("  \"versionCode\": ").append(versionCode.get()).append(",\n")
            append("  \"channel\": ").append(jsonString(channel.get())).append(",\n")
            append("  \"revision\": ").append(jsonString(revision.get())).append("\n")
            append("}\n")
        }
        assetDir.resolve("build-metadata.json").writeText(json, Charsets.UTF_8)
    }
}

// Single source of truth for the release identity. R2 requires SemVer names
// and a strictly increasing Android versionCode for every distributed APK,
// including prereleases. 1.1.0 / 2 is the provisional 1.1 candidate: public
// GitHub has no releases or tags and the local devices run code 1, but the
// owner still has to confirm no higher code was distributed elsewhere before
// publication.
val appVersionName = "1.2.1"
val appVersionCode = 4
val releaseChannel = "stable"
val debugChannel = "debug"

val semVerRegex = Regex("""^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)(?:-[0-9A-Za-z.-]+)?(?:\+[0-9A-Za-z.-]+)?$""")
val channelRegex = Regex("""^[a-z][a-z0-9-]*$""")
val gitRevisionRegex = Regex("""^[0-9a-f]{40}$""")

// Optional build-time LAN route for the private NUC hub. Disabled by default;
// when both properties are supplied, only the exact hub hostname resolves to
// the single RFC1918 LAN address so TVs on the home LAN can reach the hub.
val hubLanHostProperty = providers.gradleProperty("masachHubHost")
val hubLanIpProperty = providers.gradleProperty("masachHubLanIp")
if (hubLanHostProperty.isPresent != hubLanIpProperty.isPresent) {
    throw GradleException("masachHubHost and masachHubLanIp must be provided together")
}
fun validateHubLanHost(raw: String): String {
    val hostPattern = Regex(
        """^(?=.{1,253}$)[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+$""",
    )
    if (raw.any { it.code < 0x21 || it.code > 0x7E } || !hostPattern.matches(raw)) {
        throw GradleException("masachHubHost must be an exact DNS hostname without scheme, port, path or IP")
    }
    val host = raw.lowercase()
    val labels = host.split('.')
    if (host == "localhost" || labels.size < 2 || labels.last().all { it.isDigit() }) {
        throw GradleException("masachHubHost must be an exact DNS hostname without scheme, port, path or IP")
    }
    return host
}
fun validateHubLanIp(raw: String) {
    val octetPattern = Regex("""^(?:0|[1-9][0-9]{0,2})$""")
    val parts = raw.split('.')
    if (parts.size != 4 || parts.any { !octetPattern.matches(it) }) {
        throw GradleException("masachHubLanIp must be a single RFC1918 IPv4 address")
    }
    val octets = parts.map { it.toInt() }
    val isRfc1918 = octets.all { it in 0..255 } && (
        octets[0] == 10 ||
            (octets[0] == 172 && octets[1] in 16..31) ||
            (octets[0] == 192 && octets[1] == 168)
        )
    if (!isRfc1918) {
        throw GradleException("masachHubLanIp must be a single RFC1918 IPv4 address")
    }
}
val hubLanHost: String? = hubLanHostProperty.orNull?.let {
    val host = validateHubLanHost(it)
    validateHubLanIp(hubLanIpProperty.get())
    host
}
val hubLanIp: String? = if (hubLanHost != null) hubLanIpProperty.get() else null
val hubLanRouteEnabled = hubLanHost != null

fun requireValidVersionName(name: String) {
    require(semVerRegex.matches(name)) { "Invalid SemVer versionName: $name" }
}

fun requireValidVersionCode(code: Int) {
    require(code in 1..2_100_000_000) { "Invalid Android versionCode: $code" }
}

fun requireValidChannel(channel: String) {
    require(channelRegex.matches(channel)) { "Invalid release channel: $channel" }
}

fun buildConfigString(value: String): String =
    "\"${value.replace("\\", "\\\\").replace("\"", "\\\"")}\""

fun runGit(args: List<String>, timeoutSeconds: Long = 10L): Pair<Int, String>? {
    val process = try {
        ProcessBuilder(listOf("git") + args)
            .directory(rootProject.projectDir)
            .redirectErrorStream(true)
            .start()
    } catch (_: Exception) {
        return null
    }
    val output = StringBuilder()
    return try {
        val reader = Thread {
            try {
                process.inputStream.bufferedReader(Charsets.UTF_8).use { input ->
                    val buffer = CharArray(4096)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        synchronized(output) {
                            if (output.length < 65536) {
                                output.append(buffer, 0, minOf(count, 65536 - output.length))
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // Process failure or forced shutdown is handled by exit status/timeout below.
            }
        }
        reader.isDaemon = true
        reader.start()
        if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            process.descendants().forEach { it.destroyForcibly() }
            process.destroyForcibly()
            process.waitFor(2L, TimeUnit.SECONDS)
            null
        } else {
            reader.join(2000L)
            process.exitValue() to synchronized(output) { output.toString() }
        }
    } catch (_: Exception) {
        process.descendants().forEach { runCatching { it.destroyForcibly() } }
        process.destroyForcibly()
        null
    } finally {
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
        runCatching { process.outputStream.close() }
    }
}

fun resolveGitRevision(): String {
    val fallback = "unknown"
    if (!rootProject.file(".git").exists()) return fallback

    val status = runGit(listOf("status", "--porcelain", "--untracked-files=normal", "--ignore-submodules=none"))
        ?: return fallback
    if (status.first != 0 || status.second.isNotEmpty()) return fallback

    val revision = runGit(listOf("rev-parse", "--verify", "HEAD"))
        ?: return fallback
    if (revision.first != 0) return fallback
    val output = revision.second.trim()
    return if (gitRevisionRegex.matches(output)) output else fallback
}

requireValidVersionName(appVersionName)
requireValidVersionCode(appVersionCode)
requireValidChannel(releaseChannel)
requireValidChannel(debugChannel)
val gitRevision = resolveGitRevision()

// Local release signing. keystore.properties is gitignored; without it the
// release build stays unsigned (CI-safe).
val keystoreFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystoreFile.exists()) keystoreFile.inputStream().use { load(it) }
}
val hasLocalKeystore = keystoreFile.exists()

androidComponents {
    onVariants { variant ->
        val variantChannel = when (variant.name) {
            "release" -> releaseChannel
            "debug" -> debugChannel
            else -> throw GradleException("Unsupported variant for build metadata: ${variant.name}")
        }
        val taskSuffix = variant.name.replaceFirstChar { it.uppercaseChar() }
        val generateBuildMetadata = tasks.register<GenerateBuildMetadataTask>(
            "generate${taskSuffix}BuildMetadata"
        ) {
            schema.set(1)
            packageName.set("io.github.davidrotner.masach")
            versionName.set(appVersionName)
            versionCode.set(appVersionCode)
            channel.set(variantChannel)
            revision.set(gitRevision)
        }
        variant.sources.assets?.addGeneratedSourceDirectory(
            generateBuildMetadata,
            GenerateBuildMetadataTask::outputDir
        )
    }
}

android {
    namespace = "io.github.davidrotner.masach"
    compileSdk = 34

    defaultConfig {
        applicationId = "io.github.davidrotner.masach"
        minSdk = 28
        targetSdk = 34
        versionCode = appVersionCode
        versionName = appVersionName
        buildConfigField("String", "GIT_REVISION", buildConfigString(gitRevision))
        buildConfigField("boolean", "MASACH_HUB_LAN_ROUTE_ENABLED", hubLanRouteEnabled.toString())
        buildConfigField("String", "MASACH_HUB_LAN_HOST", buildConfigString(hubLanHost ?: ""))
        buildConfigField("String", "MASACH_HUB_LAN_IP", buildConfigString(hubLanIp ?: ""))
        buildConfigField("int", "MASACH_HUB_LAN_PORT", "8454")
    }

    signingConfigs {
        if (hasLocalKeystore) {
            create("local") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            if (hasLocalKeystore) signingConfig = signingConfigs.getByName("local")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            buildConfigField("String", "RELEASE_CHANNEL", buildConfigString(releaseChannel))
        }
        debug {
            applicationIdSuffix = ".debug"
            isMinifyEnabled = false
            buildConfigField("String", "RELEASE_CHANNEL", buildConfigString(debugChannel))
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
        compose = true
        buildConfig = true
    }

    packaging {
        resources.excludes += setOf("/META-INF/{AL2.0,LGPL2.1}")
    }

    androidResources {
        // Wallpapers are already compressed JPEGs; keep them out of the aapt crunch path.
        noCompress += "jpg"
    }
}

// The Git revision is resolved from the working tree at configuration time.
// Never let Gradle reuse a cached BuildConfig after the tree becomes clean/dirty.
tasks.configureEach {
    if (name.endsWith("BuildConfig")) {
        outputs.upToDateWhen { false }
        outputs.cacheIf { false }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")

    implementation(platform("androidx.compose:compose-bom:2024.06.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")

    // OkHttp 4.12.1 is the maintained 4.x patch (compromised eMudhra intermediate
    // certificate block); its JVM-8 compatibility matches minSdk 28.
    implementation("com.squareup.okhttp3:okhttp:4.12.1")
    // Media3 1.4.1 is the latest 1.4.x patch; 1.5.x requires compileSdk 35.
    // All Media3 modules must stay on the same version.
    val media3Version = "1.4.1"
    implementation("androidx.media3:media3-exoplayer:$media3Version")
    implementation("androidx.media3:media3-exoplayer-hls:$media3Version")
    implementation("androidx.media3:media3-ui:$media3Version")

    testImplementation("junit:junit:4.13.2")
}
