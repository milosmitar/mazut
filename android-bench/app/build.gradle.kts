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

// QNN (Qualcomm NPU/GPU) postoji samo u posebnom AAR-u, i to kasni za glavnim
// (1.29 vs 1.32). Zato je prekidac, a ne zamena: `-Pqnn` (bench.sh: BENCH_QNN=1).
// Bez njega CPU brojevi ostaju na istoj verziji ORT-a kao aplikacija.
val qnn = project.hasProperty("qnn")

android.packaging {
    // QNN HTP backend ucitava *Skel.so sa diska u DSP; iz nekompresovanog APK-a
    // ih ne nalazi. Zato se .so fajlovi raspakuju pri instalaciji.
    if (qnn) jniLibs.useLegacyPackaging = true
}

dependencies {
    if (qnn) implementation("com.microsoft.onnxruntime:onnxruntime-android-qnn:1.29.0")
    else implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")
}
