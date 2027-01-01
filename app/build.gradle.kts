plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val universalAbi = providers.gradleProperty("neoUniversalAbi").orNull == "true"

android {
    namespace = "com.neoiptv.player"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.neoiptv.player"
        minSdk = 23
        targetSdk = 34
        versionCode = 29
        versionName = "5.6"
        manifestPlaceholders["neoLabel"] = "NEO IPTV"
        // One APK for 32-bit/64-bit ARM phones and TV boxes, no unused x86 libraries.
        // Optional universal build: gradle assembleDebug -PneoUniversalAbi=true
        if (!universalAbi) {
            ndk { abiFilters += listOf("armeabi-v7a", "arm64-v8a") }
        }
    }
    buildTypes {
        release { isMinifyEnabled = false }
    }
    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
        // Work around K2 internal compiler failures on Kotlin 2.0.21.
        languageVersion = "1.9"
    }
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.4")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.videolan.android:libvlc-all:3.7.0")
}
