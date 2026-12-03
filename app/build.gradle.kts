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
 * Local secrets from the git-ignored `.env`, or the environment (CI). The Telegram bot token is baked
 * into the APK so the "Collect full log" button can upload the file to the developer's chat in one tap;
 * it is a dedicated bot token that can be revoked, never a personal one.
 */
val localEnv = Properties().apply {
    val file = rootProject.file(".env")
    if (file.exists()) {
        file.readLines()
            .filter { it.contains("=") && !it.trimStart().startsWith("#") }
            .forEach { line ->
                val at = line.indexOf('=')
                setProperty(line.substring(0, at).trim(), line.substring(at + 1).trim())
            }
    }
}

fun secret(name: String): String = System.getenv(name) ?: localEnv.getProperty(name) ?: ""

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
        versionCode = 123
        versionName = "2.2.0"
        // Telegram log delivery. Prefer the relay URL (Worker holds the bot token, so no secret is in the
        // APK); otherwise fall back to the direct bot token; otherwise the button opens the share sheet.
        // The relay URL is public (the Worker enforces its own rate limit), so it is baked into every
        // build by default; `.env`/CI can still override it. Without this, a CI-built APK has no URL and
        // the report button silently falls back to the share sheet.
        buildConfigField(
            "String",
            "TELEGRAM_RELAY_URL",
            "\"${secret("TELEGRAM_RELAY_URL").ifBlank { "https://duo-log-relay.kvmy-duo-logs.workers.dev" }}\""
        )
        buildConfigField("String", "TELEGRAM_BOT_TOKEN", "\"${secret("TELEGRAM_BOT_TOKEN")}\"")
        buildConfigField("String", "TELEGRAM_RELAY_KEY", "\"${secret("TELEGRAM_RELAY_KEY")}\"")
        buildConfigField("String", "TELEGRAM_CHAT_ID", "\"${secret("TELEGRAM_CHAT_ID")}\"")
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
    maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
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
