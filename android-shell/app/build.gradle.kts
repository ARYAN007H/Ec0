plugins {
    id("com.android.application")
}

android {
    namespace = "ec0.android"
    compileSdk = 34

    defaultConfig {
        applicationId = "ec0.android"
        minSdk = 28
        targetSdk = 34
        versionCode = 2
        versionName = "1.0.0-rust"
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        create("release") {
            storeFile = file("../debug.keystore")
            storePassword = System.getenv("EC0_KEYSTORE_PASSWORD") ?: "ec0debugpass"
            keyAlias = System.getenv("EC0_KEY_ALIAS") ?: "ec0debug"
            keyPassword = System.getenv("EC0_KEY_PASSWORD") ?: "ec0debugpass"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }
}
