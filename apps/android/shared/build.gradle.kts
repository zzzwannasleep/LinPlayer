plugins {
    id("com.android.library")
    kotlin("plugin.compose")
    kotlin("plugin.serialization")
}

val repoRoot = rootDir.parentFile.parentFile
val cargoVersion = Regex("""^version\s*=\s*"([^"]+)"""", RegexOption.MULTILINE)
    .find(File(repoRoot, "apps/windows-slint/Cargo.toml").readText())
    ?.groupValues?.get(1)?.trim() ?: "2.0.0"
val lpVersion = ((findProperty("lp.version") as String?)?.takeIf { it.isNotBlank() }
    ?: System.getenv("LP_VERSION")?.takeIf { it.isNotBlank() }
    ?: cargoVersion).trim()
val lpVersionLiteral = lpVersion.replace("\\", "\\\\").replace("\"", "\\\"")

// 生成的 Kotlin 绑定(bindings/kotlin/Commands.g.kt)拉进来编。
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
    namespace = "xyz.linplayer.shared"
    compileSdk = 37

    defaultConfig {
        minSdk = 24
        buildConfigField("String", "SENTRY_DSN", "\"${System.getenv("SENTRY_DSN") ?: ""}\"")
        buildConfigField("String", "VERSION_NAME", "\"$lpVersionLiteral\"")
        buildConfigField("String", "APP_VARIANT", "\"\"")
        consumerProguardFiles("proguard-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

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

androidComponents {
    onVariants { variant ->
        variant.sources.kotlin?.addStaticSourceDirectory(bindingsDir.absolutePath)
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.08.00")
    api(composeBom)
    testImplementation(composeBom)

    api("androidx.compose.ui:ui")
    api("androidx.compose.ui:ui-tooling-preview")
    api("androidx.compose.foundation:foundation")
    api("androidx.compose.material3:material3")
    api("androidx.compose.material3:material3-window-size-class")
    debugImplementation("androidx.compose.ui:ui-tooling")

    api("androidx.core:core-ktx:1.19.0")
    api("androidx.core:core-splashscreen:1.2.0")
    api("androidx.activity:activity-compose:1.13.0")
    api("androidx.navigation:navigation-compose:2.10.0")
    api("androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
    api("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.0")
    api("androidx.media:media:1.8.0")
    api("androidx.work:work-runtime-ktx:2.10.1")
    api("androidx.media3:media3-exoplayer:1.11.0")
    api("io.sentry:sentry-android-core:8.57.0")
    api("io.sentry:sentry-android-ndk:8.57.0")
    api("androidx.window:window:1.5.1")
    api("androidx.profileinstaller:profileinstaller:1.4.1")

    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
    api("io.coil-kt.coil3:coil-compose:3.6.2")
    api("io.coil-kt.coil3:coil-network-okhttp:3.6.2")
    implementation("dev.chrisbanes.haze:haze:2.2.0")
    implementation("dev.chrisbanes.haze:haze-blur:2.2.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.17")
    testImplementation("androidx.test.ext:junit:1.3.0")
    testImplementation("androidx.compose.ui:ui-test-junit4")
}
