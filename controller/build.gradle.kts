plugins {
    alias(libs.plugins.android.application)
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(17))
    }
}

// The tablet app: finds the booth on the Wi-Fi and shows its web app.
android {
    compileSdk = 37
    buildToolsVersion = "37.0.0"
    namespace = "com.georgevm.photobooth.controller"

    defaultConfig {
        applicationId = "com.georgevm.janky_photobooth.controller"
        minSdk = 30
        // 37 would need a runtime permission for the local network
        targetSdk = 36
        versionCode = 2
        versionName = "2"
    }

    androidResources {
        localeFilters += listOf("en")
    }
}

dependencies {
    implementation(libs.androidx.core.ktx) // FileProvider, for sharing photos
}
