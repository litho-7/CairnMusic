# Cairn Release R8 / ProGuard rules
# Keep line numbers and source file names for readable crash diagnostics.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
-keepattributes Signature,InnerClasses,EnclosingMethod,AnnotationDefault,*Annotation*

# Keep application, components, and crash handler entry points.
-keep class com.litho.cairn.CairnApplication { *; }
-keep class com.litho.cairn.diagnostics.CairnCrashHandler { *; }
-keep class * extends android.app.Activity { *; }
-keep class * extends android.app.Service { *; }
-keep class * extends androidx.fragment.app.Fragment { *; }

# Keep custom views referenced from XML layouts and CairnTheme runtime hooks.
-keepclassmembers class * extends android.view.View {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
    public void set*(***);
    public *** get*();
}

# Keep ViewBinding generated inflate/bind methods.
-keepclassmembers class * implements androidx.viewbinding.ViewBinding {
    public static *** inflate(...);
    public static *** bind(...);
}

# Keep QuickJS JNI bindings (full flavor).
-keep class com.dokar.quickjs.** { *; }
-dontwarn com.dokar.quickjs.**

# Keep OkHttp / Okio optional platform warnings quiet (full flavor).
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# Keep Coroutines MainDispatcherFactory and service loader classes.
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
-keepclassmembers class kotlinx.coroutines.** {
    volatile <fields>;
}

# Keep Media3 / ExoPlayer classes instantiated via reflection.
-keep class androidx.media3.** { *; }
-dontwarn androidx.media3.**

# Keep Material Components views and theme attributes referenced from XML.
-keep class com.google.android.material.** { *; }
-dontwarn com.google.android.material.**
