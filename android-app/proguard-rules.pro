# ec0 Android R8 / ProGuard shrinking rules
# Preserves post-quantum ML-KEM-768, kotlinx.serialization, Ktor CIO, CameraX,
# BiometricPrompt, and clean crash stack traces while stripping unused Material
# icons (~35 MB) and unused BouncyCastle providers (~7 MB).

-keepattributes SourceFile,LineNumberTable,Signature,InnerClasses,EnclosingMethod,*Annotation*
-renamesourcefileattribute SourceFile

# Kotlinx Serialization (protocol v2 packets, pairing QR payloads, settings)
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class ec0.**$$serializer { *; }
-keepclassmembers class ec0.** {
    *** Companion;
}
-keepclasseswithmembers class ec0.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-if @kotlinx.serialization.Serializable class **
-keepclassmembers class <1> {
    static <1>$Companion Companion;
}
-if @kotlinx.serialization.Serializable class **
-keepclasseswithmembers class <1>$Companion {
    kotlinx.serialization.KSerializer serializer(...);
}

# Hybrid Rust Core JNI Bridge (`libec0_core.so`)
-keep class ec0.core.engine.nativebridge.RustCoreBridge { *; }

# Post-Quantum NIST FIPS 203 ML-KEM-768 + lightweight Ed25519/X25519/ChaCha20-Poly1305 fallbacks
-keep,includedescriptorclasses class org.bouncycastle.pqc.crypto.mlkem.** { *; }
-keep,includedescriptorclasses class org.bouncycastle.crypto.params.Ed25519* { *; }
-keep,includedescriptorclasses class org.bouncycastle.crypto.params.X25519* { *; }
-keep,includedescriptorclasses class org.bouncycastle.crypto.signers.Ed25519* { *; }
-keep,includedescriptorclasses class org.bouncycastle.crypto.agreement.X25519* { *; }
-keep,includedescriptorclasses class org.bouncycastle.crypto.modes.ChaCha20Poly1305 { *; }
-keep,includedescriptorclasses class org.bouncycastle.math.ec.rfc7748.** { *; }
-keep,includedescriptorclasses class org.bouncycastle.math.ec.rfc8032.** { *; }
-dontwarn org.bouncycastle.**

# Ktor CIO HTTP client/server + ServiceLoader providers
-keep class io.ktor.client.engine.cio.** { *; }
-keep class io.ktor.server.cio.** { *; }
-keep class io.ktor.client.HttpClientEngineContainer { *; }
-keep class * implements io.ktor.client.HttpClientEngineContainer { *; }
-dontwarn io.ktor.**
-dontwarn java.lang.management.**
-dontwarn org.slf4j.**
-dontwarn org.jetbrains.annotations.**

# Coroutines Android main dispatcher
-keep class kotlinx.coroutines.android.** { *; }
-keep class kotlinx.coroutines.internal.MainDispatcherFactory { *; }
-keep class * implements kotlinx.coroutines.internal.MainDispatcherFactory { *; }

# CameraX + ZXing QR Scanner
-keep class androidx.camera.** { *; }
-keep class com.google.zxing.** { *; }

# Desktop-only / excluded gRPC & JDK classes referenced in shared :core jar
-dontwarn java.awt.**
-dontwarn javax.swing.**
-dontwarn com.sun.net.httpserver.**
-dontwarn com.oplus.linker.synergy.**
-dontwarn io.grpc.**
-dontwarn com.google.protobuf.**
-dontwarn javax.annotation.**
-dontwarn com.google.errorprone.**
-dontwarn sun.misc.Unsafe
-dontwarn java.lang.invoke.VarHandle

# Preserve Kotlin/Java enum metadata (values()/valueOf()) for serialization, settings & JNI
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
-keep enum ec0.** { *; }

# SLF4J 2.x ServiceLoader provider (NOP logger used by Ktor CIO) & Ktor config loader SPI
-keep class org.slf4j.spi.SLF4JServiceProvider { *; }
-keep class * implements org.slf4j.spi.SLF4JServiceProvider { public <init>(); *; }
-keep class io.ktor.server.config.** { *; }
-keep class * implements io.ktor.server.config.ConfigLoader { public <init>(); *; }
