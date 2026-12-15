# Public entry points and Java/Kotlin model constructors used through framework/JSON boundaries.
-keep class org.feoearth.coda.CodaApplication { <init>(); }
-keep class org.feoearth.coda.MainActivity { <init>(); }
-keep class org.feoearth.coda.PlaybackService { <init>(); }
# QuickJS JNI resolves wrapper classes, constructors and callback methods by name.
-keep class com.whl.quickjs.** { *; }
-keepattributes Signature,InnerClasses,EnclosingMethod,RuntimeVisibleAnnotations
# Preserve only the two transport names used to classify HTTP/2 disconnects.
-keepnames class okhttp3.internal.http2.ConnectionShutdownException
-keepnames class okhttp3.internal.http2.StreamResetException
