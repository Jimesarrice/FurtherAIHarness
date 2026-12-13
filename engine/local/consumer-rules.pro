# aiharness_jni exports name-based JNI symbols for LlamaBridge.
-keep class dev.aiharness.engine.local.LlamaBridge {
    native <methods>;
}

# The native generator calls these methods by name through GetMethodID.
-keep interface dev.aiharness.engine.local.LlamaBridge$TokenCallback { *; }
-keepclassmembers class * implements dev.aiharness.engine.local.LlamaBridge$TokenCallback {
    void onToken(java.lang.String);
    void onDone(int, int, int);
    void onError(java.lang.String);
}