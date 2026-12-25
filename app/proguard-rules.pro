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
-keep class kotlin.reflect.jvm.internal.impl.**
-keep class kotlin.Metadata  {*; }
-keepclassmembers class kotlin.Metadata {    public <methods>;}


# ===== Release R8：仅压缩/优化，不混淆 =====
-dontobfuscate
-keepattributes Signature,*Annotation*,InnerClasses,EnclosingMethod,SourceFile,LineNumberTable

# 服务端模型及应用内反射入口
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

# Ktor 1.x + Netty：大量反射与可选依赖
-keep class io.ktor.** { *; }
-keep class io.netty.** { *; }
-keepclassmembers class kotlinx.** { volatile <fields>; }
-dontwarn io.netty.**
-dontwarn io.ktor.**
-dontwarn org.slf4j.**
-dontwarn reactor.blockhound.**
-dontwarn org.apache.log4j.**
-dontwarn org.apache.logging.log4j.**
-dontwarn org.eclipse.jetty.**
-dontwarn com.jcraft.jzlib.**
-dontwarn com.aayushatharva.brotli4j.**
-dontwarn com.github.luben.zstd.**
-dontwarn com.google.protobuf.**
-dontwarn com.ning.compress.**
-dontwarn lzma.sdk.**
-dontwarn net.jpountz.**
-dontwarn org.bouncycastle.**
-dontwarn org.conscrypt.**
-dontwarn org.jboss.marshalling.**
-dontwarn org.osgi.**
-dontwarn sun.**
-dontwarn javax.**
-dontwarn java.lang.management.**
-dontwarn io.micrometer.**

# MMKV / Toaster / zip4j
-keep class com.tencent.mmkv.** { *; }
-keep class com.hjq.toast.** { *; }
-dontwarn net.lingala.zip4j.**
