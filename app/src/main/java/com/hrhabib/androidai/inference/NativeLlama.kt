package com.hrhabib.androidai.inference

/**
 * Callback invoked from native code for every generated token piece.
 * Kept as a plain interface so JNI can look up `onToken(String)` by name.
 */
interface TokenSink {
    fun onToken(piece: String)
}

/**
 * JNI bridge to the on-device llama.cpp engine (libandroidai_llama.so).
 *
 * All methods are @JvmStatic external functions on the outer class, so
 * the JNI symbols are:
 *   Java_com_hrhabib_androidai_inference_NativeLlama_nativeLoad
 *   ..._nativeUnload / _nativeGenerate / _nativeIsLoaded / _nativeVersion
 *
 * Return codes: 0 = success for load; generate returns the number of
 * tokens produced, or a negative error code. The library is loaded
 * explicitly by [LlamaEngine] (never in a static initializer) so a
 * missing .so degrades gracefully instead of crashing class loading.
 */
class NativeLlama private constructor() {
    companion object {
        @JvmStatic
        external fun nativeLoad(path: String, contextSize: Int, threads: Int): Int

        @JvmStatic
        external fun nativeUnload()

        @JvmStatic
        external fun nativeGenerate(
            prompt: String,
            maxTokens: Int,
            temperature: Float,
            topP: Float,
            topK: Int,
            sink: TokenSink,
        ): Int

        @JvmStatic
        external fun nativeIsLoaded(): Boolean

        @JvmStatic
        external fun nativeVersion(): String
    }
}
