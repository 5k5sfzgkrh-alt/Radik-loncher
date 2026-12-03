plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val releaseStoreFile = System.getenv("KEYSTORE_FILE")
val releaseStorePassword = System.getenv("KEYSTORE_PASSWORD") ?: ""
val releaseKeyAlias = System.getenv("KEY_ALIAS") ?: ""
val releaseKeyPassword = System.getenv("KEY_PASSWORD") ?: ""

android {
    namespace = "com.lighttv.launcher"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.radik.launcher.tv"
        minSdk = 26
        targetSdk = 34
        versionCode = 9
        versionName = "Radik 0.4.2"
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
            // Debug builds remain isolated and can coexist with stable Radik.
            applicationIdSuffix = ".assisdev"
        }
        release {
            // Install beside the user's stable app: the signing key was changed,
            // so this package must not pretend to be an in-place update.
            applicationIdSuffix = ".assis"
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
