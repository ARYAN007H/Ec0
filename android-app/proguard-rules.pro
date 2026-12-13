# ec0 Android Thin Rust-Backed Shell — R8 / ProGuard Rules
-keepattributes SourceFile,LineNumberTable,Signature,InnerClasses,EnclosingMethod,*Annotation*
-renamesourcefileattribute SourceFile

# Preserve JNI native bridge methods linked against libec0_core.so
-keep class ec0.android.Ec0NativeBridge { *; }

# Coroutines Android main dispatcher
-keep class kotlinx.coroutines.android.** { *; }
-keep class kotlinx.coroutines.internal.MainDispatcherFactory { *; }
-keep class * implements kotlinx.coroutines.internal.MainDispatcherFactory { *; }

# CameraX + ZXing QR Scanner
-keep class androidx.camera.** { *; }
-keep class com.google.zxing.** { *; }
