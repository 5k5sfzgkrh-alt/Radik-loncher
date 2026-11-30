plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.lighttv.launcher"
    compileSdk = 35

    defaultConfig {
        // Separate package so it installs alongside older Radiq builds.
        applicationId = "com.radik.launcher.tv"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "Radik 0.1.0"
    }

    buildTypes {
        debug {
            // Intentionally independent app identity; does not replace the old launcher.
        }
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
