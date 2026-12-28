# =============================================================================
# Tera — R8 Full Mode ProGuard Rules
# Zero-reflection serialization + aggressive BouncyCastle tree-shaking
# =============================================================================

# Kotlinx Serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.tera.app.**$$serializer { *; }
-keepclassmembers class com.tera.app.** {
    *** Companion;
}
-keepclasseswithmembers class com.tera.app.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# secp256k1-kmp JNI native bridge
-keep class fr.acinq.secp256k1.** { *; }

# BouncyCastle: keep ONLY ML-KEM-768, Argon2id, and ChaCha20Engine so R8 strips ~99% of bcprov
-keep class org.bouncycastle.pqc.crypto.mlkem.** { *; }
-keep class org.bouncycastle.crypto.generators.Argon2BytesGenerator { *; }
-keep class org.bouncycastle.crypto.params.Argon2Parameters** { *; }
-keep class org.bouncycastle.crypto.engines.ChaCha7539Engine { *; }
-dontwarn org.bouncycastle.**

# OkHttp & Okio
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**

# ML Kit & CameraX
-dontwarn com.google.mlkit.**
-dontwarn androidx.camera.**

# Strip verbose debug logs in release
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
}
