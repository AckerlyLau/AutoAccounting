# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.kts.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Uncomment this to preserve the line number information for
# debugging stack traces.
#-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile
-keep class kotlin.Metadata  {*; }
-keepclassmembers class kotlin.Metadata {    public <methods>;}


# ===== Release R8：仅压缩/优化，不混淆 =====
-dontobfuscate
-keepattributes Signature,*Annotation*,InnerClasses,EnclosingMethod,SourceFile,LineNumberTable

# 核心模型及应用内反射入口
-keep class net.ankio.** { *; }
-keep class org.ezbook.** { *; }

# QuickJS：JNI 回调 Java（FindClass/GetMethodID）
-keep class com.shiqi.quickjs.** { *; }
# PaddleOCR(ncnn) JNI 及结果 Bean
-keep class com.equationl.ncnnandroidppocr.** { *; }

# Gson：模型字段经反射读写
-keep class * extends com.google.gson.TypeAdapter
-keep class * implements com.google.gson.TypeAdapterFactory
-keep class * implements com.google.gson.JsonSerializer
-keep class * implements com.google.gson.JsonDeserializer
-keepclassmembers,allowobfuscation class * { @com.google.gson.annotations.SerializedName <fields>; }
-keep class com.google.gson.reflect.TypeToken { *; }
-keep class * extends com.google.gson.reflect.TypeToken

-keepclassmembers class kotlinx.** { volatile <fields>; }

# MMKV / Toaster / zip4j
-keep class com.tencent.mmkv.** { *; }
-keep class com.hjq.toast.** { *; }
-dontwarn net.lingala.zip4j.**
