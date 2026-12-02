# General Kotlin / Annotation attributes
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod, RuntimeVisibleAnnotations, AnnotationDefault

# Chaquopy Python runtime & Cython/SAM interop
-keep class com.chaquo.** { *; }
-keep class kotlin.jvm.functions.** { *; }
-keep class kotlin.jvm.internal.FunctionBase { *; }
-keep class kotlin.reflect.KAnnotatedElement { *; }
-dontwarn org.jetbrains.annotations.NotNull

# FFmpeg JNI bridge (native methods + Python-called @JvmStatic methods)
-keep class com.ytdlp.ffmpeg.FFmpegBridge { *; }
-keep class com.ytdlp.ffmpeg.FFmpegLoader { *; }
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# Data models & all Kotlinx Serialization DTOs (incl. DownloadBridgeOptions, GitHubRelease, etc.)
-keep class com.ytdlp.android.data.model.** { *; }
-keep @kotlinx.serialization.Serializable class com.ytdlp.** { *; }
-keepclassmembers class com.ytdlp.**$Companion {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep class com.ytdlp.**$$serializer { *; }

-if @kotlinx.serialization.Serializable class **
-keepclassmembers class <1> {
    static <1>$Companion Companion;
}
-if @kotlinx.serialization.Serializable class ** {
    static **$* *;
}
-keepclassmembers class <2>$<3> {
    kotlinx.serialization.KSerializer serializer(...);
}
-if @kotlinx.serialization.Serializable class ** {
    public static ** INSTANCE;
}
-keepclassmembers class <1> {
    public static <1> INSTANCE;
    kotlinx.serialization.KSerializer serializer(...);
}
-dontnote kotlinx.serialization.**
-dontwarn kotlinx.serialization.internal.ClassValueReferences

# OkHttp 4.x
-keepnames class okhttp3.internal.publicsuffix.PublicSuffixDatabase
-dontwarn okhttp3.internal.platform.**
-dontwarn org.codehaus.mojo.animal_sniffer.*
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# Kotlin Coroutines
-keepclassmembers class kotlinx.coroutines.** {
    volatile <fields>;
}
-keepclassmembers class kotlin.coroutines.SafeContinuation {
    volatile <fields>;
}
-dontwarn java.lang.instrument.ClassFileTransformer
-dontwarn sun.misc.SignalHandler
-dontwarn java.lang.instrument.Instrumentation
-dontwarn sun.misc.Signal
-dontwarn java.lang.ClassValue
