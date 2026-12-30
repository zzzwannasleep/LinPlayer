import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
}

val repoRoot = rootDir.parentFile.parentFile
val cargoVersion = Regex("""^version\s*=\s*"([^"]+)"""", RegexOption.MULTILINE)
    .find(File(repoRoot, "apps/windows-slint/Cargo.toml").readText())
    ?.groupValues?.get(1)?.trim() ?: "2.0.0"
val lpVersion = ((findProperty("lp.version") as String?)?.takeIf { it.isNotBlank() }
    ?: System.getenv("LP_VERSION")?.takeIf { it.isNotBlank() }
    ?: cargoVersion).trim()
val lpVersionLiteral = lpVersion.replace("\\", "\\\\").replace("\"", "\\\"")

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

// Sync generated Kotlin bindings from repo root bindings/kotlin/Commands.g.kt
val bindingsDir = layout.buildDirectory.dir("generated/bindings").get().asFile
val syncBindings = tasks.register<Copy>("syncCoreBindings") {
    from(File(repoRoot, "bindings/kotlin")) { include("Commands.g.kt") }
    into(bindingsDir)
}
tasks.matching {
    (it.name.startsWith("compile") && it.name.endsWith("Kotlin")) ||
        (it.name.startsWith("extract") && it.name.endsWith("Annotations"))
}.configureEach { dependsOn(syncBindings) }

android {
    namespace = "xyz.linplayer.tvlegacy"
    compileSdk = 35

    defaultConfig {
        applicationId = "xyz.linplayer.app.tvlegacy"
        minSdk = 21
        targetSdk = 35
        versionName = lpVersion
        versionCode = lpVersionCode
        buildConfigField("String", "VERSION_NAME", "\"$lpVersionLiteral\"")
        buildConfigField("String", "APP_VARIANT", "\"tvlegacy\"")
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
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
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

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources.excludes += setOf("/META-INF/{AL2.0,LGPL2.1}")
    }

    splits {
        abi {
            isEnable = true
            reset()
            include(*((findProperty("lp.abis") as String?) ?: "armeabi-v7a").split(",").toTypedArray())
            isUniversalApk = false
        }
    }

    sourceSets {
        getByName("main") {
            java.srcDir(bindingsDir)
        }
    }

    testOptions.unitTests {
        isReturnDefaultValues = true
    }

    lint {
        abortOnError = false
    }
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.4")

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.fragment:fragment-ktx:1.8.5")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.constraintlayout:constraintlayout:2.2.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.leanback:leanback:1.0.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.github.bumptech.glide:glide:4.16.0")
    implementation("com.github.bumptech.glide:okhttp3-integration:4.16.0")

    implementation("androidx.media3:media3-exoplayer:1.5.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.5.1")
    implementation("androidx.media3:media3-exoplayer-dash:1.5.1")
    implementation("androidx.media3:media3-datasource-okhttp:1.5.1")
    implementation("androidx.media3:media3-ui:1.5.1")
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:1.5.0+1")

    implementation("com.google.zxing:core:3.5.3")

    testImplementation("junit:junit:4.13.2")
}
