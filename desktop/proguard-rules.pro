# ec0 Linux Desktop ProGuard shrinking rules (Compose Multiplatform)
# Strips ~35 MB of unused material-icons-extended + ~8 MB of unused bcprov
# while preserving every runtime-reflected class cleanly.

-keepattributes SourceFile,LineNumberTable,Signature,InnerClasses,EnclosingMethod,*Annotation*

# Entry point
-keep class ec0.desktop.MainKt {
    public static void main(java.lang.String[]);
}

# Preserve enum values()/valueOf(String) across ProGuard optimization (required by TrustLevel,
# TransferState, kotlinx.serialization enums, and reflection-based enum lookups — fixes BUG-01).
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
-keep enum ec0.** { *; }

# Kotlinx Serialization (protocol models, settings, PQ handshake payloads)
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

# Post-Quantum NIST FIPS 203 ML-KEM-768 (keep only ML-KEM lightweight engine)
-keep,includedescriptorclasses class org.bouncycastle.pqc.crypto.mlkem.** { *; }
-dontwarn org.bouncycastle.**

# Compose Desktop / Skiko / AWT / Coroutines Swing dispatcher
-keep class org.jetbrains.skia.** { *; }
-keep class org.jetbrains.skiko.** { *; }
-keep class kotlinx.coroutines.swing.** { *; }
-keep class kotlinx.coroutines.internal.MainDispatcherFactory { *; }
-keep class * implements kotlinx.coroutines.internal.MainDispatcherFactory { *; }
-dontwarn org.jetbrains.skiko.**
-dontwarn org.jetbrains.skia.**
-dontwarn androidx.compose.**

# Ktor CIO + ServiceLoader providers
-keep class io.ktor.client.engine.cio.** { *; }
-keep class io.ktor.server.cio.** { *; }
-keep class io.ktor.client.HttpClientEngineContainer { *; }
-keep class * implements io.ktor.client.HttpClientEngineContainer { *; }
-dontwarn io.ktor.**
-dontwarn org.slf4j.**
-dontwarn org.jetbrains.annotations.**
-dontwarn com.oplus.linker.synergy.**
-dontwarn io.grpc.**
-dontwarn com.google.protobuf.**
-dontwarn javax.annotation.**
-dontwarn com.google.errorprone.**
-dontwarn sun.misc.Unsafe
-dontwarn java.lang.invoke.VarHandle
-dontwarn kotlin.Metadata
-dontwarn kotlin.reflect.**
