plugins {
    alias(libs.plugins.android.application)
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(17))
    }
}

// The tablet app: finds the booth on the Wi-Fi and shows its web app. No dependencies.
android {
    compileSdk = 37
    buildToolsVersion = "37.0.0"
    namespace = "com.georgevm.photobooth.controller"

    defaultConfig {
        applicationId = "com.georgevm.janky_photobooth.controller"
        minSdk = 30
        // 37 would need a runtime permission for the local network
        targetSdk = 36
        versionCode = 3
        versionName = "3"
    }

    androidResources {
        localeFilters += listOf("en")
    }
}
