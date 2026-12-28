plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.tarmi.mazut"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.tarmi.mazut"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"
        // Instrumentisani testovi: jedini način da se pokreti (prevlačenje
        // petlje) provere sa adb-a — `input swipe` HyperOS odbija
        // (INJECT_EVENTS), a test sme da dodiruje svoju aplikaciju.
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Samo arm64: svaki telefon koji nas zanima je arm64-v8a, a ORT .so je velik.
        ndk { abiFilters += "arm64-v8a" }
        externalNativeBuild {
            cmake {
                // Release flags; razdvajanje je gotovo celo u native kodu, pa
                // debug build ovde zaista boli (CLAUDE.md: profile in Release).
                cppFlags += listOf("-O2", "-std=c++17")
                arguments += "-DANDROID_STL=c++_shared"
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1+"
        }
    }

    // Demo pesme (već razdvojene) su isti fajlovi kao u iOS aplikaciji.
    sourceSets["main"].assets.srcDir("../../Mazut/Demo")

    buildFeatures { compose = true; buildConfig = true }

    // Kao dve šeme na iOS-u: dev ima „Download songs“ i ikonicu sa TEST trakom i
    // nikad ne ide na Play; prod ide na Play. Isti applicationId, pa jedna
    // zamenjuje drugu i vide istu biblioteku. Razlike su samo u src/dev i src/prod.
    flavorDimensions += "channel"
    productFlavors {
        create("dev") { dimension = "channel"; isDefault = true }
        create("prod") { dimension = "channel" }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isDebuggable = false
            signingConfig = signingConfigs.getByName("debug")   // da `installRelease` radi
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin { jvmToolchain(17) }

    // Testovi na računaru (JVM): za sada samo poređenje ChordDetector-a sa iOS-om
    // (conversion/chords_parity.sh prosleđuje putanje kao -P svojstva). Bez njih
    // se test preskače. android.* klase se tu ne zovu, ali da slučajni `Log` ne
    // obori test, stubovi vraćaju podrazumevane vrednosti.
    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.all { test ->
            listOf("chordsStems", "chordsPrefix", "chordsExpected").forEach { k ->
                project.findProperty(k)?.let { test.systemProperty(k, it) }
            }
            test.testLogging { showStandardStreams = true }
        }
    }
}

dependencies {
    // Zavisnost je tu da bi libonnxruntime.so uslo u APK. Java API se NE koristi
    // (pipeline je u C++, pa je ORT pozvan kroz C++ API iz ort_inference.cpp).
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")

    val composeBom = platform("androidx.compose:compose-bom:2024.09.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.2")
    // Zamućivanje onoga što je iza donje trake (Compose nema „backdrop blur“).
    // 1.5.4 jer traži Compose 1.7.3; 1.6+ vuče Compose 1.8+. Na API < 31 nema
    // RenderEffect-a, pa Haze tamo crta samo providnu podlogu.
    implementation("dev.chrisbanes.haze:haze:1.5.4")

    testImplementation("junit:junit:4.13.2")
    // org.json iz android.jar je u JVM testovima prazan stub — prava implementacija.
    testImplementation("org.json:json:20240303")

    androidTestImplementation(composeBom)
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test:runner:1.6.2")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
