plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val releaseStoreFile = System.getenv("KEYSTORE_FILE")
val releaseStorePassword = System.getenv("KEYSTORE_PASSWORD") ?: ""
val releaseKeyAlias = System.getenv("KEY_ALIAS") ?: ""
val releaseKeyPassword = System.getenv("KEY_PASSWORD") ?: ""

android {
    // Release version and signing are verified by the CI workflow.
    namespace = "com.lighttv.launcher"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.radik.launcher.tv"
        minSdk = 26
        targetSdk = 34
        versionCode = 11
        versionName = "Radik 0.2.9 Voice"
    }

    signingConfigs {
        create("release") {
            storeFile = file(releaseStoreFile ?: "missing-release-keystore.jks")
            storePassword = releaseStorePassword
            keyAlias = releaseKeyAlias
            keyPassword = releaseKeyPassword
        }
    }

    buildTypes {
        debug {
            // Keep the assistant test APK installable beside the production launcher.
            applicationIdSuffix = ".assistantdev"
            versionNameSuffix = "-assistant-dev"
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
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
    implementation(project(":assistant-core"))
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("com.google.zxing:core:3.5.3")
}
