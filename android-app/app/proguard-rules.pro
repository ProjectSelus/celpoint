# kotlinx.serialization
-keepattributes *Annotation*, InnerClasses, Signature, EnclosingMethod
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** { *** Companion; }
-keepclasseswithmembers class kotlinx.serialization.json.** { kotlinx.serialization.KSerializer serializer(...); }
-keep,includedescriptorclasses class com.celpoint.core.common.model.**$$serializer { *; }
-keepclassmembers enum com.celpoint.core.common.model.** { *; }
-keep class com.celpoint.core.common.model.** { *; }
-keep,includedescriptorclasses class com.celpoint.core.security.**$$serializer { *; }
-keep,includedescriptorclasses class com.celpoint.feature.server.**$$serializer { *; }
-keepclassmembers class com.celpoint.** { *** Companion; }
-keepclasseswithmembers class com.celpoint.** { kotlinx.serialization.KSerializer serializer(...); }

# Ktor + Netty
-keep class io.ktor.** { *; }
-dontwarn io.ktor.**
-keep class io.netty.** { *; }
-dontwarn io.netty.**
-dontwarn org.slf4j.**
-dontwarn java.lang.management.**
-dontwarn javax.naming.**

# BouncyCastle
-keep class org.bouncycastle.** { *; }
-dontwarn org.bouncycastle.**

# libsu
-keep class com.topjohnwu.superuser.** { *; }
-dontwarn com.topjohnwu.superuser.**

# CameraX + Feature Camera + TensorFlow Lite
-keep class com.celpoint.feature.camera.** { *; }
-keep class com.celpoint.app.camera.** { *; }
-keep class androidx.camera.** { *; }
-dontwarn androidx.camera.**
-keep class org.tensorflow.lite.** { *; }
-dontwarn org.tensorflow.lite.**
