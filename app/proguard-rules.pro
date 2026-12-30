# Keep kotlinx.serialization generated serializers
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt

-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class dev.sendspintv.**$$serializer { *; }
-keepclassmembers class dev.sendspintv.** {
    *** Companion;
}
-keepclasseswithmembers class dev.sendspintv.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# BouncyCastle low-level crypto
-dontwarn org.bouncycastle.**
-keep class org.bouncycastle.crypto.** { *; }

# Java-WebSocket
-dontwarn org.slf4j.**
