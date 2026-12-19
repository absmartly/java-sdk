# Consumer rules for com.absmartly.sdk:core-api 2.x. R8 (the Android Gradle plugin) applies them automatically;
# with standalone ProGuard, -include this file. r8-check in the SDK repository tests every rule.

# The relocated Jackson reads the JSON models reflectively: keep its own classes, the generic signatures and
# annotations it inspects, and every model class with its fields and constructors.
-keepattributes Signature,*Annotation*
-keep class com.absmartly.sdk.internal.shaded.jackson.** { *; }
-keep class com.absmartly.sdk.internal.json.** { *; }
# Jackson's optional integrations reference classes Android does not have (java.beans.ConstructorProperties,
# java.beans.Transient and others).
-dontwarn com.absmartly.sdk.internal.shaded.jackson.**

# Typed variables recognise Kotlin's empty collections by class name.
-keepnames class kotlin.collections.EmptyList
-keepnames class kotlin.collections.EmptySet
-keepnames class kotlin.collections.EmptyMap

# The default java.net.http transport is loaded by name only when no Transport is supplied: keep that entry point
# for minified JVM apps. Android always supplies a transport and has no java.net.http, so silence the references.
-keep class com.absmartly.sdk.JdkHttpTransport {
	public static com.absmartly.sdk.JdkHttpTransport create();
}
-dontwarn java.net.http.**

# The optional br decoder (org.brotli:dec) is looked up by name; keep its constructor when the app includes it.
-keep class org.brotli.dec.BrotliInputStream { <init>(java.io.InputStream); }
