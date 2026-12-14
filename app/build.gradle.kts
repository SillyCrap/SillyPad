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
    testOptions {
        unitTests.isIncludeAndroidResources = true
        // BuddyRenderTest draws the buddies to PNGs; only when asked: ./gradlew testDebugUnitTest -PbuddyFrames
        unitTests.all {
            if (project.hasProperty("buddyFrames")) it.systemProperty("buddyFrames", "1")
            if (project.hasProperty("screenE2E")) it.systemProperty("screenE2E", "1")
            // the app against the real Python bridge (second screen, co-op controllers): -PbridgeE2E runs them all
            if (project.hasProperty("bridgeE2E")) { it.systemProperty("screenE2E", "1"); it.systemProperty("bridgeE2E", "1") }
            System.getenv("ROBOLECTRIC_REPO")?.let { url -> it.systemProperty("robolectric.dependency.repo.url", url) }
        }
    }
    namespace = "com.sillypad"
    compileSdk = 36
    defaultConfig {
        // Unique ID on Google Play (can't change after the first upload).
        applicationId = "io.github.sillycrap.sillypad"
        minSdk = 28          // BluetoothHidDevice requires Android 9+
        targetSdk = 36       // Google Play requires Android 16 (API 36) for new apps and updates
        versionCode = 11
        versionName = "2.2.0"
        // Phones are ARM; x86_64 is only for emulators. (Keeps the 3D engine's native code smaller.)
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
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
            manifestPlaceholders["appLabel"] = "SillyPad"
        }
        debug {
            manifestPlaceholders["appLabel"] = "SillyPad"
        }
        // A test build that installs next to the real SillyPad (its own app id and name), for trying new things.
        create("preview") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".preview"
            versionNameSuffix = "-preview"
            manifestPlaceholders["appLabel"] = "SillyPad Preview"
            matchingFallbacks += listOf("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    // QR codes for sharing layouts: zxing core makes them, zxing-android-embedded scans them.
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    // 3D pets in Pet World: Google's Filament renderer and its glTF loader (animated models)
    implementation("com.google.android.filament:filament-android:1.75.1")
    implementation("com.google.android.filament:gltfio-android:1.75.1")
}
