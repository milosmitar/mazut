plugins {
    id("com.android.application") version "8.12.0" apply false
    id("org.jetbrains.kotlin.android") version "2.2.10" apply false
    // Od Kotlina 2.0 Compose compiler dolazi kroz ovaj plugin, ne kroz
    // composeOptions/kotlinCompilerExtensionVersion.
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.10" apply false
}
