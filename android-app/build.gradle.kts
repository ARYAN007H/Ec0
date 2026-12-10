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
        versionName = "1.0.0"
        // Strip ~80 unused AndroidX language packs to shrink APK resources cleanly.
        resourceConfigurations += listOf("en")
    }

    // Stable debug keystore committed to the repo: every CI runner signs
    // identically, so `adb install -r` updates work across runs without
    // INSTALL_FAILED_UPDATE_INCOMPATIBLE.
    signingConfigs {
        getByName("debug") {
            storeFile = rootProject.file("android-app/debug.keystore")
            storePassword = "ec0debugpass"
            keyAlias = "ec0debug"
            keyPassword = "ec0debugpass"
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
            // Use the stable repo signing key by default so CI release APKs install
            // cleanly over previous builds via `adb install -r`.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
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
    implementation(project(":core")) {
        // Android never invokes desktop O+ Synergy gRPC stubs — drop ~10 MB of grpc/protobuf/guava.
        exclude(group = "io.grpc")
        exclude(group = "com.google.protobuf")
        exclude(module = "synergy-proto")
    }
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

    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.coroutines.core)
}
