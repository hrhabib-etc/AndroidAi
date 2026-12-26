# JNI entry points are looked up by name at runtime: never shrink/obfuscate them.
-keepclasseswithmembernames class com.hrhabib.androidai.inference.NativeLlama {
    native <methods>;
}
-keep interface com.hrhabib.androidai.inference.TokenSink {
    <methods>;
}
-keepclassmembers class * implements com.hrhabib.androidai.inference.TokenSink {
    void onToken(java.lang.String);
}
