import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Home Assistant settings. The token is never committed: it is read from the file named by
// ha.tokenFile in local.properties (default ~/.config/volume-complication/ha_token) and baked into the APK.
val localProps = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}
fun prop(key: String, default: String) = localProps.getProperty(key) ?: default
val haTokenFile = file(prop("ha.tokenFile", System.getProperty("user.home") + "/.config/volume-complication/ha_token"))
val haToken = if (haTokenFile.exists()) haTokenFile.readText().trim() else ""
fun quoted(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

android {
    namespace = "com.wristvolume"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.wristvolume"
        minSdk = 33
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"

        // Tried in this order; whichever answered last is tried first next time.
        buildConfigField("String", "HA_URLS", quoted(prop(
            "ha.urls",
            "http://192.168.0.10:8123,https://example.ui.nabu.casa",
        )))
        buildConfigField("String", "HA_TOKEN", quoted(haToken))
        // name=entity pairs, comma separated; the first is the default target.
        buildConfigField("String", "TARGETS", quoted(prop("vol.targets", "soundbar/vol=media_player.soundbar")))
    }

    buildTypes {
        release {
            // Signed with the debug keystore via android.injected.signing.* in gradle.properties.
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        buildConfig = true
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.all { it.testLogging.showStandardStreams = true }
    }
}

tasks.named("preBuild") {
    doFirst {
        if (haToken.isEmpty()) throw GradleException("No Home Assistant token at $haTokenFile: run tools/mktoken.py (see README.md)")
    }
}

dependencies {
    implementation("androidx.wear.watchface:watchface-complications-data-source-ktx:1.2.1")
    implementation("androidx.wear.protolayout:protolayout:1.3.0")
    implementation("androidx.wear.tiles:tiles:1.5.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-guava:1.8.1") // brings Guava (ListenableFuture, SettableFuture)

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
