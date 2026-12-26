package com.hrhabib.androidai.inference

/**
 * Which on-device AI stack a model/backend belongs to.
 *
 * AndroidAi ships four engines behind the single [InferenceEngine]
 * contract:
 *  - [LLAMA] — vendored llama.cpp, GGUF files (the original engine).
 *  - [GEMINI_NANO] — Google Gemini Nano via ML Kit Prompt API talking
 *    to the OS-level AICore service; no model file on the phone.
 *  - [LITERTLM] — Google AI Edge LiteRT-LM, `.litertlm` files (the
 *    LiteRT runtime ships inside the LiteRT-LM AAR).
 *  - [MEDIAPIPE] — legacy MediaPipe LLM Inference, `.task` files.
 *    Maintenance-only upstream; kept for existing `.task` models.
 */
enum class BackendKind(val label: String) {
    LLAMA("llama.cpp · GGUF"),
    GEMINI_NANO("Gemini Nano · AICore (Google)"),
    LITERTLM("LiteRT-LM · .litertlm (Google AI Edge)"),
    MEDIAPIPE("MediaPipe · .task (legacy)"),
}

/** Sentinel "model id" used to activate the system Gemini Nano engine. */
const val GEMINI_NANO_MODEL_ID = "gemini-nano"

/**
 * Pure mapping from a model file name to its backend. Unknown
 * extensions fall back to [BackendKind.LLAMA] (the historical default,
 * so any pre-existing GGUF flow keeps working unchanged).
 */
fun backendKindForModelFile(fileName: String): BackendKind {
    val name = fileName.lowercase()
    return when {
        name == GEMINI_NANO_MODEL_ID -> BackendKind.GEMINI_NANO
        name.endsWith(".litertlm") -> BackendKind.LITERTLM
        name.endsWith(".task") -> BackendKind.MEDIAPIPE
        else -> BackendKind.LLAMA
    }
}
