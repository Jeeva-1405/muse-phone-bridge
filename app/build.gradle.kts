plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.framecape.musebridge"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.framecape.musebridge"
        minSdk = 26
        targetSdk = 34
        versionCode = 2
        versionName = "0.2.0"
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
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.core:core-ktx:1.13.1")
    // Tiny embedded HTTP server — the phone-side of the bridge.
    // 2.3.1 is the latest release on Maven Central (2.3.2 does not exist).
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    // Encrypted storage for the bridge token (falls back to plain prefs
    // if the keystore is unavailable — see TokenStore.kt).
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
}
