import java.io.File

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "io.omaremote.android"
    compileSdk = 36
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "io.omaremote.android"
        minSdk = 28
        targetSdk = 36
        versionCode = 83
        versionName = "0.4.77-preview-dev"
        testInstrumentationRunner = if (providers.gradleProperty("omaremoteShortcutUiTest").orNull == "true")
            "io.omaremote.android.ShortcutUiInstrumentation" else if (providers.gradleProperty("omaremoteResizeUiTest").orNull == "true")
            "io.omaremote.android.ResizeUiInstrumentation" else if (providers.gradleProperty("omaremoteBrandingTest").orNull == "true")
            "io.omaremote.android.BrandingInstrumentation" else "io.omaremote.android.InputSmokeInstrumentation"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    buildTypes {
        getByName("release") {
            isDebuggable = false
            isJniDebuggable = false
        }
    }
}

dependencies {
    // Pinned native WebRTC: hardware video decoding and secure real-time
    // transport. Receive-only desktop sessions need no camera/mic permission.
    implementation("io.github.webrtc-sdk:android:150.7871.04")
    testImplementation("junit:junit:4.13.2")
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    androidTestImplementation(composeBom)
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
}

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    val testHost = providers.environmentVariable("OMAREMOTE_TEST_HOST")
    inputs.property("rustHostIntegrationEnabled", testHost.isPresent)
    if (testHost.isPresent) {
        inputs.file(testHost.get()).withPathSensitivity(org.gradle.api.tasks.PathSensitivity.ABSOLUTE)
        val toolsDirectory = File(testHost.get()).parentFile.parentFile.parentFile.parentFile.resolve("tools")
        inputs.files(toolsDirectory.resolve("system-fixture.py"), toolsDirectory.resolve("auth-fixture.py"))
            .withPathSensitivity(org.gradle.api.tasks.PathSensitivity.ABSOLUTE)
    }
}
