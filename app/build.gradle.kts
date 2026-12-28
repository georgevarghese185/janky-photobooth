import groovy.json.JsonSlurper
import java.io.FileInputStream
import java.net.URI
import java.util.Properties

val keystorePropertiesFile = rootProject.file("keystore.properties")
val useKeystoreProperties = keystorePropertiesFile.canRead()
val keystoreProperties = Properties()
if (useKeystoreProperties) {
    keystoreProperties.load(FileInputStream(keystorePropertiesFile))
}

plugins {
    alias(libs.plugins.android.application)
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(17))
    }
}

android {
    if (useKeystoreProperties) {
        signingConfigs {
            create("release") {
                storeFile = rootProject.file(keystoreProperties["storeFile"]!!)
                storePassword = keystoreProperties["storePassword"] as String
                keyAlias = keystoreProperties["keyAlias"] as String
                keyPassword = keystoreProperties["keyPassword"] as String
                enableV4Signing = true
            }

            create("play") {
                storeFile = rootProject.file(keystoreProperties["storeFile"]!!)
                storePassword = keystoreProperties["storePassword"] as String
                keyAlias = keystoreProperties["uploadKeyAlias"] as String
                keyPassword = keystoreProperties["uploadKeyPassword"] as String
            }
        }
    }

    compileSdk = 37
    buildToolsVersion = "37.0.0"
    ndkVersion = "30.0.16248370"

    namespace = "app.grapheneos.camera"

    defaultConfig {
        applicationId = "com.georgevm.janky_photobooth"
        minSdk = 29
        targetSdk = 37
        versionCode = 95
        versionName = versionCode.toString()
        buildConfigField("String", "DEFAULT_PICKUP_ORIGIN", "\"\"")
        buildConfigField("String", "DEFAULT_DRIVE_CLIENT_ID", "\"\"")
        // shown to the host; the tablet reloads its page when it changes
        buildConfigField("String", "BOOTH_VERSION", "\"26\"")
        buildConfigField("String", "DEFAULT_DRIVE_CLIENT_SECRET", "\"\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        getByName("release") {
            isShrinkResources = true
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (useKeystoreProperties) {
                signingConfig = signingConfigs.getByName("release")
            }
            resValue("string", "app_name", "Janky Photobooth")
        }

        getByName("debug") {
            // Test pickup alongside a working booth without replacing its data or signing key.
            val pickupTest = providers.gradleProperty("pickupTest").isPresent
            applicationIdSuffix = if (pickupTest) ".pickup" else ".dev"
            resValue("string", "app_name", if (pickupTest) "Booth Pickup Test" else "Janky Photobooth d")
            // Only the side-by-side rehearsal app may default to a specific guest server.
            if (pickupTest) {
                providers.gradleProperty("pickupOrigin").orNull?.let { origin ->
                    val url = URI.create(origin)
                    require(origin.length <= 255 && url.scheme == "https" && !url.host.isNullOrEmpty() &&
                        origin == "https://" + url.host) { "pickupOrigin must be an HTTPS hostname without a path" }
                    buildConfigField("String", "DEFAULT_PICKUP_ORIGIN", "\"${origin}\"")
                }
                // Google's client file, kept outside the repo. It ends up in the APK: keep that private.
                providers.gradleProperty("driveClient").orNull?.let { path ->
                    val json = JsonSlurper().parse(rootProject.file(path)) as Map<*, *>
                    val client = json["installed"] as? Map<*, *> ?: json
                    for ((field, key) in listOf(
                        "DEFAULT_DRIVE_CLIENT_ID" to "client_id", "DEFAULT_DRIVE_CLIENT_SECRET" to "client_secret",
                    )) {
                        val value = client[key] as? String
                        require(!value.isNullOrEmpty() && value.all { it.isLetterOrDigit() || it in "-_." }) {
                            "driveClient has no usable $key"
                        }
                        buildConfigField("String", field, "\"$value\"")
                    }
                }
            }
            // Android runs debuggable apps much slower, which shows when a filter is put on a photo.
            if (pickupTest) isDebuggable = false
        }

        create("play") {
            initWith(getByName("release"))
            applicationIdSuffix = ".play"
            if (useKeystoreProperties) {
                signingConfig = signingConfigs.getByName("play")
            }
        }
    }

    // The booth test build isn't debuggable, and would otherwise be linted like a release every time.
    if (providers.gradleProperty("pickupTest").isPresent) lint { checkReleaseBuilds = false }

    buildFeatures {
        viewBinding = true
        buildConfig = true
        resValues = true
    }

    androidResources {
        localeFilters += listOf("en")
        noCompress += "task" // MediaPipe maps the face model straight from the APK
    }
}

dependencies {
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.core.ktx)

    implementation(libs.bundles.camerax)

    implementation(libs.zxing.core)
    implementation(libs.nanohttpd)
    implementation(libs.mediapipe.tasks.vision)

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
    androidTestImplementation(libs.androidx.test.core.ktx)
    androidTestImplementation(libs.androidx.test.ext.junit.ktx)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.test.runner)
}
