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
        // and Ktor CIO — no java.net.http.HttpClient anywhere (the old API-34 floor
        // was stale). Samsung A03 (API 33) and the A5x (35) both supported.
        minSdk = 28
        targetSdk = 35
        versionCode = 2
        versionName = "1.0.0"
        // Ship English only: the app has no localized resource sets, and this
        // strips ~80 unused AndroidX language packs from the APK.
        resourceConfigurations += listOf("en")
    }

    // Stable debug keystore committed to the repo: every CI runner signs
    // identically, so `adb install -r` updates work across runs (a fresh
    // runner-generated debug key would break every update with
    // INSTALL_FAILED_UPDATE_INCOMPATIBLE). Debug-only — release signing
    // stays separate and is NOT in the repo.
    signingConfigs {
        getByName("debug") {
            storeFile = rootProject.file("android-app/debug.keystore")
            storePassword = "ec0debugpass"
            keyAlias = "ec0debug"
            keyPassword = "ec0debugpass"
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
        // CI speed/robustness over lint purity for v0.1.
        // AGP 8.7.3 lint crashes (IncompatibleClassChangeError in
        // NonNullableMutableLiveDataDetector) against the newer compose classpath that
        // material3 1.10.0-alpha pulls in — revisit lint when AGP is bumped.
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
            )
        }
    }
}

kotlin {
    jvmToolchain(17)
}

// Lint's analyzer crashes (not reports — crashes) against the material3-alpha classpath
// with AGP 8.7.3; the lint tool itself needs the next AGP bump. Same-commit unit tests
// remain the quality gate. Kill every lint* task (lint, lintAnalyze*, lintVital*, lintReport*).
tasks.configureEach { if (name.startsWith("lint")) enabled = false }

dependencies {
    implementation(project(":core")) {
        // Android never invokes the desktop-only O+ Synergy gRPC stubs —
        // drop the grpc/protobuf/guava weight from the APK.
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
    // Feature 2: in-app QR scanner (CameraX analysis + zxing-core decode)
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.zxing.core)
    // Android receiver (T14 contract over Ktor CIO — com.sun.net.httpserver is JVM-desktop only)
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.cio)

    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.coroutines.core)
}
