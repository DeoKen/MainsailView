plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// The "Build APK" workflow passes its run number, so every release is newer than the last.
// Builds made elsewhere are number 1 and don't update themselves (see Updater.kt).
val buildNumber = providers.gradleProperty("buildNumber").orNull?.toInt() ?: 1

android {
    namespace = "io.github.deoken.mainsailview"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.deoken.mainsailview"
        minSdk = 26
        targetSdk = 35
        versionCode = buildNumber
        versionName = "0.3.$buildNumber"
    }

    buildFeatures {
        buildConfig = true
    }

    // A fixed, committed debug key so every CI build installs over the previous one
    // instead of requiring an uninstall (which would wipe printer settings).
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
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
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("androidx.preference:preference-ktx:1.2.1")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.lifecycle:lifecycle-process:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.window:window:1.3.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.android.material:material:1.12.0")
}
