# Sherpa JNI reflects configuration/result fields by their original names.
-keep class com.k2fsa.sherpa.onnx.** { *; }

# app 混淆规则（M0 未启用 R8，见 build.gradle.kts 注释；规则先备好，M5 开启时直接用）。

# kotlinx.serialization 的 @Serializable 类靠生成的 serializer() 反射取用。
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**
-keepclassmembers class kotlinx.serialization.json.** { *** Companion; }
-keepclasseswithmembers class dev.aiharness.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Hilt 生成的组件在编译期已展开，无需额外 keep；Room 实体字段名由 core/data 的 consumer 规则保住。

# pdfbox 的 JPXFilter 通过 Class.forName 探测可选 JPEG2000 解码器；未打包时保持原行为。
-dontwarn com.gemalto.jp2.JP2Decoder
# Merge/import copy existing streams; JPEG2000 encoding is not offered by our PDF tools.
-dontwarn com.gemalto.jp2.JP2Encoder
# Tink 只在编译期使用 errorprone 注解。
-dontwarn com.google.errorprone.annotations.**

# The MobiInfer worker loads this class and invokes its constructor and JNI methods by name.
-keep class com.mobiinfer.demo.LlamaEngine {
    public <init>();
    native <methods>;
}
# Rhino interpreter built-ins use reflective names; bytecode generation remains disabled.
-keep class !org.mozilla.javascript.tools.**,org.mozilla.javascript.** { *; }
# Java host wrapping is disabled; desktop bean conversion is never used on Android.
-dontwarn java.beans.**

# The local video runtime calls the bounded bridge packet method by name.
-keepclassmembers class dev.aiharness.device.video.** {
    @android.webkit.JavascriptInterface <methods>;
}

# JNI entry points for the standalone no-replace filesystem adapter.
-keep class dev.aiharness.device.AndroidFileNamespace {
    native <methods>;
}

# javax.security.sasl.* is absent from android.jar. It is only referenced by
# org.eclipse.angus.mail IMAPSaslAuthenticator / OAuth2SaslClientFactory, whose
# SASL path is never taken on Android (mail is hidden in 2.1). Suppressed per
# R8-generated missing_rules.txt.
-dontwarn javax.security.auth.callback.NameCallback
-dontwarn javax.security.sasl.RealmCallback
-dontwarn javax.security.sasl.RealmChoiceCallback
-dontwarn javax.security.sasl.Sasl
-dontwarn javax.security.sasl.SaslClient
-dontwarn javax.security.sasl.SaslClientFactory
-dontwarn javax.security.sasl.SaslException
