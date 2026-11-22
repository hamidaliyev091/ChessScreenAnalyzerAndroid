# ChessScreenAnalyzer Android R8 / ProGuard Rules

# Crash readability
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# ONNX Runtime
-keep class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**

# JNI bridge (libvision_prep.so)
-keep class com.chessscreenanalyzer.android.core.vision.NativeVisionPrep { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}

# Android entry points, services & overlay coordinator
-keep class com.chessscreenanalyzer.android.ChessAnalyzerApplication { *; }
-keep class com.chessscreenanalyzer.android.MainActivity { *; }
-keep class com.chessscreenanalyzer.android.service.capture.CaptureForegroundService { *; }
-keep class com.chessscreenanalyzer.android.service.autoclick.ChessAccessibilityService { *; }
-keep class com.chessscreenanalyzer.android.service.overlay.OverlayCoordinator* { *; }
-keep class com.chessscreenanalyzer.android.ui.MainAppViewModel {
    public <init>(android.app.Application);
}

# Kotlinx Serialization
-keepattributes *Annotation*,InnerClasses,Signature,EnclosingMethod
-keep class kotlinx.serialization.json.** { *; }
-keep @kotlinx.serialization.Serializable class ** { *; }
-keep,includedescriptorclasses class **$$serializer { *; }
-keepclassmembers class * {
    @kotlinx.serialization.SerialName <fields>;
}
-keep enum com.chessscreenanalyzer.android.core.model.** { *; }
-keep class com.chessscreenanalyzer.android.core.model.** { *; }
-keep,includedescriptorclasses class com.chessscreenanalyzer.android.core.model.**$$serializer { *; }
-keepclassmembers class com.chessscreenanalyzer.android.core.model.** {
    *** Companion;
}
-keepclasseswithmembers class com.chessscreenanalyzer.android.core.model.**$Companion {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep class com.chessscreenanalyzer.android.core.vision.ModelsManifest* { *; }
-keep class com.chessscreenanalyzer.android.core.vision.ModelEntryManifest* { *; }
-keep class com.chessscreenanalyzer.android.core.vision.CheckerboardFallbackLocator* { *; }
-keep,includedescriptorclasses class com.chessscreenanalyzer.android.core.vision.**$$serializer { *; }
-keepclassmembers class com.chessscreenanalyzer.android.core.vision.** {
    *** Companion;
}
-keepclasseswithmembers class com.chessscreenanalyzer.android.core.vision.**$Companion {
    kotlinx.serialization.KSerializer serializer(...);
}

# AndroidX DataStore & Protobuf
-keepclassmembers class * extends androidx.datastore.preferences.protobuf.GeneratedMessageLite {
    <fields>;
}
-keep class androidx.datastore.preferences.PreferencesProto$** { *; }
-keep class androidx.datastore.core.** { *; }

# Kotlin Coroutines
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
-keepclassmembers class kotlinx.coroutines.** {
    volatile <fields>;
}
-dontwarn kotlinx.coroutines.debug.**
