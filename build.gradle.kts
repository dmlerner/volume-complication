// Versions copied from devtools/wear/thermotile.
plugins {
    id("com.android.application") version "8.6.1" apply false
    id("org.jetbrains.kotlin.android") version "2.0.20" apply false
}

// Nothing generated may land in the Drive folder (Insync syncs it): ./run passes
// -PbuildRoot=~/.local/share/volume-complication/build; every module builds under it.
val buildRoot = providers.gradleProperty("buildRoot").orNull
    ?: error("Run Gradle through ./run (it sets -PbuildRoot outside Google Drive).")
allprojects {
    layout.buildDirectory.set(file(buildRoot).resolve("out/" + path.removePrefix(":").ifEmpty { "root" }))
}
