// Stub JNI library used when llama.cpp sources are not vendored.
// Same JNI surface as llama_jni.cpp, but every operation reports
// "not available" so the app builds and the gateway still runs
// (health/models endpoints work; generation returns a clear error).
// Run scripts/fetch-llama.sh and rebuild to get the real engine.
#include <jni.h>

extern "C" {

JNIEXPORT jint JNICALL
Java_com_hrhabib_androidai_inference_NativeLlama_nativeLoad(
        JNIEnv * /*env*/, jclass /*clazz*/, jstring /*path*/,
        jint /*context_size*/, jint /*threads*/) {
    return -1001; // not vendored
}

JNIEXPORT void JNICALL
Java_com_hrhabib_androidai_inference_NativeLlama_nativeUnload(
        JNIEnv * /*env*/, jclass /*clazz*/) {
}

JNIEXPORT jint JNICALL
Java_com_hrhabib_androidai_inference_NativeLlama_nativeGenerate(
        JNIEnv * /*env*/, jclass /*clazz*/, jstring /*prompt*/,
        jint /*max_tokens*/, jfloat /*temperature*/, jfloat /*top_p*/,
        jint /*top_k*/, jobject /*sink*/) {
    return -1001; // not vendored
}

JNIEXPORT jboolean JNICALL
Java_com_hrhabib_androidai_inference_NativeLlama_nativeIsLoaded(
        JNIEnv * /*env*/, jclass /*clazz*/) {
    return JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_hrhabib_androidai_inference_NativeLlama_nativeVersion(
        JNIEnv * env, jclass /*clazz*/) {
    return env->NewStringUTF("androidai-stub (llama.cpp not vendored)");
}

} // extern "C"
