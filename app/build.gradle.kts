import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Release signing: put your upload key's details in keystore.properties (never committed).
// See store/PUBLISHING.md. Without the file, release builds are simply unsigned.
val keystoreProps = Properties().apply {
    rootProject.file("keystore.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}

android {
    namespace = "com.sillypad"
    compileSdk = 36
    defaultConfig {
        // Unique ID on Google Play (can't change after the first upload).
        applicationId = "io.github.sillycrap.sillypad"
        minSdk = 28          // BluetoothHidDevice requires Android 9+
        targetSdk = 36       // Google Play requires Android 16 (API 36) for new apps and updates
        versionCode = 7
        versionName = "1.6.0"
    }
    signingConfigs {
        if (keystoreProps.isNotEmpty()) create("release") {
            storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
            storePassword = keystoreProps.getProperty("storePassword")
            keyAlias = keystoreProps.getProperty("keyAlias")
            keyPassword = keystoreProps.getProperty("keyPassword")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    // QR codes for sharing layouts: zxing core makes them, zxing-android-embedded scans them.
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
}
