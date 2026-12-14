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
        // Floor is Android 9: the engine client rides hand-rolled sockets + RFC 6455
        // and Ktor CIO — no java.net.http.HttpClient anywhere.
        minSdk = 28
        targetSdk = 35
        versionCode = 2
        versionName = System.getenv("EC0_RELEASE_VERSION")?.removePrefix("v")?.takeIf { it.isNotBlank() } ?: "0.1.0-alpha"
        // Strip ~80 unused AndroidX language packs to shrink APK resources cleanly.
        resourceConfigurations += listOf("en")
    }

    // Stable debug keystore for PR/CI dev installs; production tag releases read
    // real signing credentials from CI secrets (`EC0_RELEASE_KEYSTORE_*`).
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
            if (prodSigning != null) {
                signingConfig = prodSigning
            } else {
                if (System.getenv("EC0_REQUIRE_RELEASE_SIGNING") == "true") {
                    error(
                        "EC0_REQUIRE_RELEASE_SIGNING=true but EC0_RELEASE_KEYSTORE_* env vars are missing; refusing to sign production release with debug keystore.",
                    )
                }
                // PR / dev CI fallback so `adb install -r` stays stable across PR runs.
                signingConfig = signingConfigs.getByName("debug")
            }
        }
    }

    flavorDimensions += "distribution"
    productFlavors {
        // Full direct / F-Droid APK: includes SMS Inbox Continuity & All-Files VFS access.
        create("direct") {
            dimension = "distribution"
            buildConfigField("boolean", "ENABLE_SMS_CONTINUITY", "true")
            buildConfigField("boolean", "ENABLE_ALL_FILES_STORAGE", "true")
            buildConfigField("String", "DISTRIBUTION_CHANNEL", "\"direct\"")
        }
        // Google Play AAB: strips restricted READ_SMS, SEND_SMS, and MANAGE_EXTERNAL_STORAGE
        // permissions via src/play/AndroidManifest.xml so Play policy review passes cleanly.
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
        // AGP 8.7.3 lint crashes (IncompatibleClassChangeError in
        // NonNullableMutableLiveDataDetector) against material3 1.10.0-alpha.
        abortOnError = false
        checkReleaseBuilds = false
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    packaging {
        resources {
            excludes += listOf(
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
                "META-INF/BC1024KE.*",
                "META-INF/BC2048KE.*",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/AL2.0",
                "META-INF/LGPL2.1",
                "META-INF/*.version",
                "META-INF/proguard/**",
                "META-INF/maven/**",
                "DebugProbesKt.bin",
                "kotlin-tooling-metadata.json",
                "google/protobuf/**",
                "**/*.proto",
                "native/**",
                "org/fusesource/jansi/**",
                "org/bouncycastle/pqc/crypto/picnic/**",
                "META-INF/native-image/**",
            )
        }
    }
}

kotlin {
    jvmToolchain(17)
}

// AGP 8.7.3 lint analyzer crashes against material3-alpha; unit tests remain the quality gate.
tasks.configureEach { if (name.startsWith("lint")) enabled = false }

dependencies {
    implementation(project(":core"))
    implementation(project(":ui")) // shared full-suite UI (Compose Multiplatform)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.androidx.lifecycle.runtime)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.datastore.preferences.core)
    // In-app QR scanner (CameraX analysis + zxing-core decode)
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.zxing.core)
    // Android receiver (LocalSend v2 over Ktor CIO)
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.cio)
    // Quiet SLF4J 2.x NOP provider so Ktor doesn't emit stderr noise on Android logcat
    implementation(libs.slf4j.nop)

    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.coroutines.core)
}
