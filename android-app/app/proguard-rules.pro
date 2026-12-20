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

# Ktor + Netty (regras restritas para permitir tree-shaking do R8)
-keep class io.ktor.** { *; }
-dontwarn io.ktor.**
-keepclassmembers class * extends io.netty.channel.ChannelHandler {
    <init>(...);
    *** channel*(...);
    *** exceptionCaught(...);
    *** userEventTriggered(...);
    *** handlerAdded(...);
    *** handlerRemoved(...);
    *** bind(...);
    *** connect(...);
    *** disconnect(...);
    *** close(...);
    *** deregister(...);
    *** read(...);
    *** write(...);
    *** flush(...);
}
-keepclassmembers class io.netty.** {
    volatile <fields>;
}
-keep class io.netty.channel.nio.** { *; }
-keep class io.netty.channel.socket.nio.** { *; }
-keep class io.netty.handler.ssl.** { *; }
-keep class io.netty.util.internal.PlatformDependent* { *; }
-keep class io.netty.util.internal.shaded.** { *; }
-dontwarn io.netty.**
-dontwarn reactor.blockhound.**
-dontwarn org.slf4j.**
-dontwarn java.lang.management.**
-dontwarn javax.naming.**

# BouncyCastle (apenas provedor JCA e familias completas Mappings + SPI usadas em LocalCaGenerator/TLS/PBKDF2)
-keep class org.bouncycastle.jce.provider.** { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.RSA$* { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.rsa.** { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.X509$* { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.x509.** { *; }
-keep class org.bouncycastle.jcajce.provider.keystore.PKCS12$* { *; }
-keep class org.bouncycastle.jcajce.provider.keystore.pkcs12.** { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA1$* { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA256$* { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA384$* { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA512$* { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.AES$* { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.DESede$* { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.RC2$* { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.PBEPKCS12$* { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.PBEPBKDF2$* { *; }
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
