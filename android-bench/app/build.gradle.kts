plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.tarmi.mazutbench"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.tarmi.mazutbench"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"
        // Only arm64 matters: every phone we care about is arm64-v8a, and the
        // ORT .so files are large.
        ndk { abiFilters += "arm64-v8a" }
    }

    buildTypes {
        // The gate number must come from a release build. Debug Kotlin/ART is not
        // as catastrophic as Swift -Onone (see CLAUDE.md "profile in Release ONLY"),
        // but the inference is native anyway and debuggable=true costs real time.
        release {
            isMinifyEnabled = false
            isDebuggable = false
            signingConfig = signingConfigs.getByName("debug")   // so `installRelease` works
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin { jvmToolchain(17) }
}

dependencies {
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")
}
