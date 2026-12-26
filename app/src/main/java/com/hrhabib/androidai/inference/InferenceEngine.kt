package com.hrhabib.androidai.inference

/** One chat turn, as sent by OpenAI-style clients. */
data class ChatMessage(val role: String, val content: String)

/** Sampling parameters (OpenAI field names map onto these in the server). */
data class GenerationParams(
    val temperature: Float = 0.7f,
    val topP: Float = 0.95f,
    val topK: Int = 40,
    val maxTokens: Int = 512,
)

class EngineException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * On-device inference contract.
 *
 * Implementations run a model fully on the phone — no cloud, no
 * network. Backends: llama.cpp/GGUF on CPU ([LlamaEngine]), Gemini
 * Nano via the OS AICore service ([GeminiNanoEngine]), LiteRT-LM on
 * the LiteRT runtime ([LiteRtLmEngine]) and MediaPipe LLM Inference
 * ([MediaPipeEngine]); [EngineRouter] picks the active one.
 * `onToken` is invoked on the calling thread for every generated
 * piece, which is what makes streaming (SSE) responses and the
 * in-app live chat possible. Generation is synchronous: call it
 * from a background thread.
 */
interface InferenceEngine {
    /** True once a model is loaded and ready to generate. */
    val isLoaded: Boolean

    /** File name of the loaded model, or null. */
    val loadedModelName: String?

    /** False when no native inference library is present in this build. */
    val nativeAvailable: Boolean

    /**
     * Load [modelPath] (a .gguf file) with the given context size and
     * CPU thread count. Throws [EngineException] on failure.
     */
    fun load(modelPath: String, contextSize: Int, threads: Int)

    fun unload()

    /** Chat completion: applies the model's chat template to [messages]. */
    fun generate(
        messages: List<ChatMessage>,
        params: GenerationParams,
        onToken: (String) -> Unit,
    ): String

    /** Raw text completion (no chat template), for /v1/completions. */
    fun generateRaw(
        prompt: String,
        params: GenerationParams,
        onToken: (String) -> Unit,
    ): String
}
