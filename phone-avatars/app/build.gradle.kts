plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.skiiwa.crewassistant"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.skiiwa.crewassistant"
        minSdk = 28
        targetSdk = 34
        versionCode = 12
        versionName = "0.1.11"
    }

    buildTypes {
        release {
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
}

dependencies {
    // Offline continuous speech (wake word + transcription). Apache-2.0, no license key. Ships arm64-v8a, armeabi-v7a, x86, x86_64.
    implementation("com.alphacephei:vosk-android:0.3.47@aar")
    implementation("net.java.dev.jna:jna:5.13.0@aar")
}
