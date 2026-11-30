plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.u1bridge.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.u1bridge.app"
        minSdk = 29
        targetSdk = 37
        versionCode = 3
        versionName = "0.1.2"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Sideloaded personal app: sign release builds with the local debug key so they install
            // over debug builds. Release matters for speed: Android runs debuggable apps' code far
            // slower, which made preparing large painted models take minutes instead of seconds.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    // The phone slicing engine (engine/ in the repo) is an executable shipped as
    // lib/arm64-v8a/libu1slice.so. Android only runs app binaries from the extracted native-library
    // directory, so native libraries must be extracted at install (legacy packaging), and never
    // stripped again by the build (it is already stripped).
    packaging {
        jniLibs {
            useLegacyPackaging = true
            keepDebugSymbols += "**/libu1slice.so"
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.all {
            it.jvmArgs("-XX:-OmitStackTraceInFastThrow")
            // Optional real-model tests: U1_TEST_MODELS=/path/to/models ./gradlew testDebugUnitTest
            System.getenv("U1_TEST_MODELS")?.let { dir -> it.systemProperty("u1.models", dir) }
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.webkit)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons)
    debugImplementation(libs.compose.ui.tooling)

    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}

// Snapmaker's U1 profiles aren't in the repo (no licence to redistribute them in source form); the
// app needs them in assets. Fail early with the fix rather than building an app that can't slice.
val checkProfiles by tasks.registering {
    val marker = layout.projectDirectory.file("src/main/assets/engine/resources/profiles/Snapmaker.json")
    doLast {
        if (!marker.asFile.exists()) throw GradleException(
            "Snapmaker U1 profiles missing. Run: engine/scripts/fetch_profiles.sh (downloads the official Snapmaker Orca 2.4.2 release).")
    }
}
tasks.named("preBuild") { dependsOn(checkProfiles) }
