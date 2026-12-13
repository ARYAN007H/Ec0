plugins {
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.kotlinAndroid)
    alias(libs.plugins.composeCompiler)
}

android {
    namespace = "ec0.android"
    compileSdk = 35

    defaultConfig {
        applicationId = "ec0.android"
        minSdk = 28
        targetSdk = 35
        versionCode = 3
        versionName = System.getenv("EC0_RELEASE_VERSION")?.removePrefix("v")?.takeIf { it.isNotBlank() } ?: "1.0.0-rust-exp"
        resourceConfigurations += listOf("en")
    }

    signingConfigs {
        getByName("debug") {
            storeFile = rootProject.file("android-app/debug.keystore")
            storePassword = "ec0debugpass"
            keyAlias = "ec0debug"
            keyPassword = "ec0debugpass"
        }
        val releaseStorePath = System.getenv("EC0_RELEASE_KEYSTORE_PATH")?.takeIf { it.isNotBlank() }
        val releaseStorePass = System.getenv("EC0_RELEASE_STORE_PASSWORD")?.takeIf { it.isNotBlank() }
        val releaseKeyAlias = System.getenv("EC0_RELEASE_KEY_ALIAS")?.takeIf { it.isNotBlank() }
        val releaseKeyPass = System.getenv("EC0_RELEASE_KEY_PASSWORD")?.takeIf { it.isNotBlank() }
        if (releaseStorePath != null && releaseStorePass != null && releaseKeyAlias != null && releaseKeyPass != null) {
            create("release") {
                storeFile = file(releaseStorePath)
                storePassword = releaseStorePass
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPass
            }
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            val prodSigning = signingConfigs.findByName("release")
            signingConfig = prodSigning ?: signingConfigs.getByName("debug")
        }
    }

    flavorDimensions += "distribution"
    productFlavors {
        create("direct") {
            dimension = "distribution"
            buildConfigField("boolean", "ENABLE_SMS_CONTINUITY", "true")
            buildConfigField("boolean", "ENABLE_ALL_FILES_STORAGE", "true")
            buildConfigField("String", "DISTRIBUTION_CHANNEL", "\"direct\"")
        }
        create("play") {
            dimension = "distribution"
            buildConfigField("boolean", "ENABLE_SMS_CONTINUITY", "false")
            buildConfigField("boolean", "ENABLE_ALL_FILES_STORAGE", "false")
            buildConfigField("String", "DISTRIBUTION_CHANNEL", "\"play\"")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    packaging {
        resources {
            excludes += listOf(
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/AL2.0",
                "META-INF/LGPL2.1",
                "META-INF/*.version",
                "META-INF/proguard/**",
                "DebugProbesKt.bin",
                "kotlin-tooling-metadata.json",
            )
        }
    }
}

kotlin {
    jvmToolchain(17)
}

tasks.configureEach { if (name.startsWith("lint")) enabled = false }

dependencies {
    // Pure native Android Jetpack Compose UI + CameraX QR scanner over Rust `libec0_core.so`.
    // Zero :core, zero :ui, zero BouncyCastle, zero Ktor, zero Protobuf/gRPC.
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime)
    implementation(libs.kotlinx.coroutines.android)

    // Real CameraX + ZXing QR pairing scanner & Continuity Camera
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.zxing.core)

    testImplementation(kotlin("test"))
    testImplementation("org.json:json:20240303")
}
