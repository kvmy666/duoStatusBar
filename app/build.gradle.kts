import java.io.File
import java.util.Properties
import org.gradle.api.tasks.testing.Test

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.exists()) {
        keystorePropertiesFile.inputStream().use { load(it) }
    }
}

/**
 * Local secrets for the relay, never committed. The relay key is the designed client credential: it is
 * sent as `X-Duo-Key`, and the Worker holds the Telegram bot token as a server secret. The bot token
 * itself never enters the APK.
 *
 * The relay key is resolved from the environment first, then an untracked env file (this worktree's
 * `.env`, or the main worktree's `.env` when building from a linked worktree), then `local.properties`.
 */
fun loadEnvFile(file: File, target: Properties) {
    if (!file.exists() || !file.isFile) return
    runCatching {
        file.readLines().forEach { raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEach
            val at = line.indexOf('=')
            if (at <= 0) return@forEach
            target.setProperty(line.substring(0, at).trim(), line.substring(at + 1).trim())
        }
    }
}

/** The main worktree root when this is a linked worktree, else null. Every step is guarded. */
fun mainWorktreeRoot(): File? = runCatching {
    val dotGit = rootProject.file(".git")
    if (!dotGit.isFile) return@runCatching null
    val gitdirLine = dotGit.readLines().firstOrNull { it.startsWith("gitdir:") }
        ?: return@runCatching null
    val raw = File(gitdirLine.substringAfter("gitdir:").trim())
    // A linked worktree can record a relative gitdir; resolve it against this project before walking.
    val gitdir = if (raw.isAbsolute) raw else rootProject.projectDir.resolve(raw.path)
    // <main>/.git/worktrees/<name> -> three parents up is <main>.
    gitdir.parentFile?.parentFile?.parentFile
}.getOrNull()

/** A label safe to log: the path relative to the project, never the file contents. */
fun sourceLabel(file: File): String = runCatching {
    rootProject.projectDir.toPath().relativize(file.toPath()).toString()
}.getOrDefault(file.name)

// Load every existing candidate, in order: this worktree's .env, the main worktree's .env, then
// local.properties. Each property is resolved independently, so a worktree .env that only overrides
// the URL does not hide a key that lives in the main tree.
val envSources = buildList {
    val candidates = buildList {
        add(rootProject.file(".env"))
        mainWorktreeRoot()?.let { add(File(it, ".env")) }
    }
    candidates.filter { it.exists() }.forEach { file ->
        val properties = Properties().apply { loadEnvFile(file, this) }
        add(sourceLabel(file) to properties)
    }
}
val localProperties = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) runCatching { file.inputStream().use { load(it) } }
}

/** First non-blank value, trimmed: environment, then each env file in order, then local.properties. */
fun resolveSecret(name: String): Pair<String, String>? {
    System.getenv(name)?.trim()?.takeIf { it.isNotBlank() }?.let { return "env" to it }
    for ((label, properties) in envSources) {
        properties.getProperty(name)?.trim()?.takeIf { it.isNotBlank() }?.let { return label to it }
    }
    localProperties.getProperty(name)?.trim()?.takeIf { it.isNotBlank() }?.let {
        return "local.properties" to it
    }
    return null
}

val relayKeyEntry = resolveSecret("TELEGRAM_RELAY_KEY")
val relayKey = relayKeyEntry?.second ?: ""
val relayKeySource = relayKeyEntry?.first ?: ""
if (relayKey.isNotBlank()) {
    logger.lifecycle("telegram relay key: present (source=$relayKeySource)")
} else {
    logger.lifecycle("telegram relay key: missing (reports will show not configured)")
}

val relayUrl = resolveSecret("TELEGRAM_RELAY_URL")?.second ?: ""

/** Quote a value for a Kotlin string literal in the generated BuildConfig. */
fun kotlinStringLiteral(value: String): String =
    value.replace("\\", "\\\\").replace("\"", "\\\"")

android {
    namespace = "io.github.kvmy666.duostatusbar"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.kvmy666.duostatusbar"
        // Android 13 (API 33) is the floor. Every API the module uses above 33 is guarded
        // (`RECEIVER_EXPORTED`, `POST_NOTIFICATIONS`), and the view probes it depends on exist on 13 as
        // well. Support is best-effort: the ROM adapters were measured on 14+, so 13 attaches through the
        // AOSP path and reports through the diagnostic dump if anything is off. targetSdk stays 36.
        minSdk = 33
        targetSdk = 36
        versionCode = 157
        versionName = "2.2.2"
        // Telegram log delivery. The relay URL is public (the Worker enforces its own rate limit), so it
        // is baked into every build by default; `.env`/CI can still override it. The relay key is the
        // designed client credential: it is sent as `X-Duo-Key`, and the Worker holds the Telegram bot
        // token as a server secret. The bot token never enters the APK.
        buildConfigField(
            "String",
            "TELEGRAM_RELAY_URL",
            "\"${kotlinStringLiteral(relayUrl.ifBlank { "https://duo-log-relay.kvmy-duo-logs.workers.dev" })}\""
        )
        buildConfigField("String", "TELEGRAM_RELAY_KEY", "\"${kotlinStringLiteral(relayKey)}\"")
        ndk {
            abiFilters += "arm64-v8a"
        }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        create("release") {
            if (keystorePropertiesFile.exists()) {
                storeFile = file(keystoreProperties.getProperty("storeFile", "../keystore.jks"))
                storePassword = keystoreProperties.getProperty("storePassword", "")
                keyAlias = keystoreProperties.getProperty("keyAlias", "")
                keyPassword = keystoreProperties.getProperty("keyPassword", "")
            } else {
                storeFile = file(System.getenv("KEYSTORE_FILE") ?: "../keystore.jks")
                storePassword = System.getenv("KEYSTORE_PASSWORD") ?: ""
                keyAlias = System.getenv("KEY_ALIAS") ?: ""
                keyPassword = System.getenv("KEY_PASSWORD") ?: ""
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    /**
     * Rive ships a native library (librive.so). We keep it EXTRACTED on disk
     * (useLegacyPackaging) so that the module can hand a real file path to the
     * SystemUI process when it loads Rive inside SysUI (probe P-03).
     */
    packaging {
        jniLibs {
            useLegacyPackaging = true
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
        // Issue #4: the Shizuku shell UserService is an AIDL interface (see settings/IShellService.aidl).
        aidl = true
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
        }
    }
}

tasks.withType<Test>().configureEach {
    // Unit tests are 99% Robolectric; each worker owns its own JVM/sandbox.
    // 2 workers on a 4-core CI runner, 4 on a 16-core dev machine, never more than 4.
    // -PduoTestForks=1 is the low-memory gate (same suite, one fork); the default is unchanged.
    maxParallelForks = (providers.gradleProperty("duoTestForks").orNull?.toIntOrNull()?.coerceIn(1, 4))
        ?: (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
    maxHeapSize = "1536m"
    // A restored Test result means the tests did not run in this job. Keep compile/assemble
    // cacheable, but never let the build cache stand in for executing the suite.
    outputs.cacheIf { false }
}

dependencies {
    compileOnly(libs.xposed.api)
    // The API stays compile-only for the app, but Phase C2's host tests load classes that reference
    // Xposed types. C1 tests never install a real hook.
    testImplementation(libs.xposed.api)

    implementation(libs.rive.android)
    // Issue #4: optional Shizuku support, used only to hide the stock status-bar icons via the secure
    // `icon_blacklist` setting when the LSPosed view-hiding is not enough. The module itself never
    // depends on Shizuku, so a device without it behaves exactly as before.
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)
    // Update checks: a background worker polls GitHub releases and notifies, so a user does not have to
    // hunt for new versions. No server of our own, so it is a periodic poll.
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.material)
    implementation(libs.appcompat)
    implementation(platform(libs.compose.bom))
    implementation(libs.backdrop)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.extended)
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.runtime.compose)
    debugImplementation(libs.compose.ui.tooling)
    debugImplementation(libs.compose.ui.test.manifest)

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.compose.ui.test.junit4)

    // R31b fix 3: the real-shape layout-pass harness runs the actual parent widgets under Robolectric.
    // The cached version is used (2.0.1) so the harness does not need a new download.
    testImplementation("androidx.constraintlayout:constraintlayout:2.0.1")

    // The same harness on the emulator. Cached versions are used because the requested 1.6.2/1.2.1
    // artifacts are not present in the local Gradle cache.
    androidTestImplementation("androidx.constraintlayout:constraintlayout:2.0.1")
    androidTestImplementation("androidx.test:runner:1.5.2")
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
    // The harness loads the v3 gate/hold classes, whose method signatures reference the Xposed API even
    // though this test never installs a hook. The app keeps it compile-only; the emulator test APK needs
    // the stub types on the classpath.
    androidTestImplementation(libs.xposed.api)
}
