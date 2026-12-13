pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "ec0"

// Experimental Rust+GPUI rewrite: Linux desktop is 100% Rust+GPUI (Cargo);
// Gradle builds ONLY the razor-thin native Android Jetpack Compose shell over libec0_core.so.
include(":android-app")
