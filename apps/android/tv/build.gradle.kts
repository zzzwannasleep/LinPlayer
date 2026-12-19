import java.util.Properties

plugins {
    id("com.android.application")
    kotlin("plugin.compose")
    kotlin("plugin.serialization")
    id("io.github.takahirom.roborazzi")
}

val repoRoot = rootDir.parentFile.parentFile
val cargoVersion = Regex("""^version\s*=\s*"([^"]+)"""", RegexOption.MULTILINE)
    .find(File(repoRoot, "apps/windows-slint/Cargo.toml").readText())
    ?.groupValues?.get(1)?.trim() ?: "2.0.0"
val lpVersion = ((findProperty("lp.version") as String?)?.takeIf { it.isNotBlank() }
    ?: System.getenv("LP_VERSION")?.takeIf { it.isNotBlank() }
    ?: cargoVersion).trim()

fun computeVersionCode(ver: String): Int {
    val clean = ver.trim().removePrefix("v").removePrefix("V").substringBefore("+")
    val core = clean.substringBefore("-").split(".")
    val major = core.getOrElse(0) { "0" }.toIntOrNull() ?: 0
    val minor = core.getOrElse(1) { "0" }.toIntOrNull() ?: 0
    val patch = core.getOrElse(2) { "0" }.toIntOrNull() ?: 0
    val rest = if ("-" in clean) clean.substringAfter("-") else ""
    val buildMatch = Regex("""(?:^|-)build(\d+)(?:-|$)""").find(rest)
    val tail = when {
        buildMatch != null -> buildMatch.groupValues[1].toIntOrNull()?.coerceIn(0, 9999) ?: 0
        rest.isEmpty() -> 9999
        else -> 0
    }
    val code = major.toLong() * 100_000_000L + minor.toLong() * 1_000_000L + patch.toLong() * 10_000L + tail.toLong()
    require(code in 1L..Int.MAX_VALUE.toLong()) { "LP_VERSION_CODE out of Android Int range: $code (version=$ver)" }
    return code.toInt()
}

val lpVersionCode = ((findProperty("lp.versionCode") as String?)?.toIntOrNull()?.takeIf { it > 0 }
    ?: System.getenv("LP_VERSION_CODE")?.toIntOrNull()?.takeIf { it > 0 }
    ?: computeVersionCode(lpVersion))

val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val keystoreFile = keystoreProps.getProperty("storeFile")
    ?.takeIf { it.isNotBlank() }
    ?.let { rootProject.file(it) }
val hasKeystore = keystoreFile != null && keystoreFile.exists()
val isCi = System.getenv("CI") == "true"
val requireReleaseSigning = (findProperty("lp.requireReleaseSigning") as String?)?.toBooleanStrictOrNull() == true
val allowDebugSigning = (findProperty("lp.allowDebugSigning") as String?)?.toBooleanStrictOrNull() == true
val isReleaseTaskRequested = gradle.startParameter.taskNames.any {
    it.contains("Release", ignoreCase = true) || it.contains("bundle", ignoreCase = true)
}

if (!hasKeystore && (requireReleaseSigning || (isCi && isReleaseTaskRequested))) {
    throw GradleException(
        "Missing release keystore (apps/android/keystore.properties): refusing to fall back to debug signing. " +
            "Configure ANDROID_KEYSTORE_BASE64 / keystore.properties for release builds."
    )
}

android {
    namespace = "xyz.linplayer.app.tv"
    compileSdk = 37

    defaultConfig {
        applicationId = "xyz.linplayer.app"
        minSdk = 24
        targetSdk = 36
        versionName = lpVersion
        buildConfigField("String", "SENTRY_DSN", "\"${System.getenv("SENTRY_DSN") ?: ""}\"")
        buildConfigField("String", "APP_VARIANT", "\"tv\"")
        versionCode = lpVersionCode
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (hasKeystore) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = when {
                hasKeystore -> signingConfigs.getByName("release")
                allowDebugSigning && !isCi && !requireReleaseSigning -> signingConfigs.getByName("debug")
                else -> null
            }
        }
        debug {
            applicationIdSuffix = ".debug"
            isMinifyEnabled = false
        }
    }

    packaging {
        jniLibs {
            // 开启 .so 压缩减小 APK 下载体积
            useLegacyPackaging = true
        }
        resources.excludes += setOf("/META-INF/{AL2.0,LGPL2.1}")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    splits {
        abi {
            isEnable = true
            reset()
            include(*((findProperty("lp.abis") as String?) ?: "armeabi-v7a").split(",").toTypedArray())
            isUniversalApk = false
        }
    }

    buildFeatures { compose = true; buildConfig = true }

    testOptions.unitTests {
        isIncludeAndroidResources = true
        isReturnDefaultValues = true
        all {
            it.jvmArgs(
                "--add-exports=java.base/jdk.internal.access=ALL-UNNAMED",
                "--add-opens=java.base/jdk.internal.access=ALL-UNNAMED",
                "--add-opens=java.base/java.io=ALL-UNNAMED",
            )
        }
    }
    lint { abortOnError = false }
}

tasks.matching {
    it.name.contains("Release", ignoreCase = true) &&
        (it.name.startsWith("assemble") || it.name.startsWith("bundle") || it.name.startsWith("package"))
}.configureEach {
    doFirst {
        if (!hasKeystore && (requireReleaseSigning || isCi)) {
            throw GradleException(
                "Missing release keystore (apps/android/keystore.properties): refusing to fall back to debug signing."
            )
        }
    }
}

dependencies {
    implementation(project(":shared"))

    implementation("androidx.tv:tv-material:1.1.0")
    implementation("com.google.zxing:core:3.5.3")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.17")
    testImplementation("io.github.takahirom.roborazzi:roborazzi:1.74.0")
    testImplementation("io.github.takahirom.roborazzi:roborazzi-compose:1.74.0")
    testImplementation("androidx.test.ext:junit:1.3.0")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
