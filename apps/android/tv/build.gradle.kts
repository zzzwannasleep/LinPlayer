import java.util.Properties

plugins {
    id("com.android.application")
    kotlin("plugin.compose")
    kotlin("plugin.serialization")
    id("io.github.takahirom.roborazzi")
}

val repoRoot = rootDir.parentFile.parentFile
val lpVersion = Regex("""^version\s*=\s*"([^"]+)"""", RegexOption.MULTILINE)
    .find(File(repoRoot, "apps/windows-slint/Cargo.toml").readText())
    ?.groupValues?.get(1)?.trim() ?: "2.0.0"

val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val hasKeystore = keystoreProps.getProperty("storeFile") != null

android {
    namespace = "xyz.linplayer.app.tv"
    compileSdk = 37

    defaultConfig {
        applicationId = "xyz.linplayer.app"
        minSdk = 24
        targetSdk = 36
        versionName = lpVersion
        buildConfigField("String", "SENTRY_DSN", "\"${System.getenv("SENTRY_DSN") ?: ""}\"")
        versionCode = lpVersion.split("-")[0].split(".").let {
            it.getOrElse(0) { "0" }.toInt() * 10000 +
                it.getOrElse(1) { "0" }.toInt() * 100 +
                it.getOrElse(2) { "0" }.toInt()
        }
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
            signingConfig = if (hasKeystore) signingConfigs.getByName("release")
                            else signingConfigs.getByName("debug")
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
