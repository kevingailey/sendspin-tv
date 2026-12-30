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

# BouncyCastle low-level crypto & RFC 7748 X25519 field arithmetic
-dontwarn org.bouncycastle.**
-keep class org.bouncycastle.crypto.digests.SHA256Digest { *; }
-keep class org.bouncycastle.crypto.digests.SHA512Digest { *; }
-keep class org.bouncycastle.crypto.macs.HMac { *; }
-keep class org.bouncycastle.crypto.modes.ChaCha20Poly1305 { *; }
-keep class org.bouncycastle.math.ec.rfc7748.** { *; }

# Java-WebSocket & OkHttp optional platform warnings
-dontwarn org.slf4j.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
-dontwarn org.codehaus.mojo.animal_sniffer.**
-dontwarn okhttp3.internal.platform.**
