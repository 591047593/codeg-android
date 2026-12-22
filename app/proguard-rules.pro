# Release R8 shrinking rules.

# WebView @JavascriptInterface bridges (clipboard, notifications, downloads,
# navigation, display/theme, mobile frame, /mobile native shell).
-keepattributes *Annotation*, InnerClasses, Signature
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# kotlinx.serialization — keep @Serializable metadata and generated serializers.
-dontnote kotlinx.serialization.**
-keepclassmembers class **$$serializer { *; }
-keep,includedescriptorclasses class app.codeg.android.**$$serializer { *; }
-keepclassmembers class app.codeg.android.** {
    *** Companion;
}
-keepclasseswithmembers class app.codeg.android.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Ktor (OkHttp engine used by UpdateChecker) & optional JVM-only references.
-dontwarn org.slf4j.**
-dontwarn io.ktor.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn javax.naming.**
-dontwarn java.lang.management.**
-dontwarn sun.misc.**
-keep class io.ktor.client.engine.okhttp.** { *; }
-keep class io.ktor.client.plugins.HttpTimeout** { *; }
