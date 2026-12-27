package com.hrhabib.androidai

/**
 * Downloadable presets for the Google on-device AI backends.
 *
 *  - **LiteRT-LM** (`.litertlm`) — Google AI Edge's recommended
 *    on-device LLM stack; runs on the bundled LiteRT runtime with
 *    CPU/GPU/NPU backends.
 *  - **MediaPipe LLM Inference** (`.task`) — the older Google stack.
 *    Upstream is maintenance-only and new projects are steered to
 *    LiteRT-LM, but `.task` bundles of the same Gemma weights still
 *    run, so the preset is kept for compatibility.
 *  - **Gemini Nano** needs no preset: it is served by the OS-level
 *    AICore service and ML Kit downloads/manages it on first use.
 *
 * Like the GGUF catalog in [ModelCatalog], this file is pure Kotlin
 * (no Android imports) so it is unit-testable on a plain JVM. Models
 * are never bundled in the APK; the user downloads them into
 * app-private storage via [ModelStore].
 */
object GoogleModelCatalog {

    val PRESETS: List<ModelPreset> = listOf(
        ModelPreset(
            id = "gemma3-1b-it-litertlm",
            displayName = "Google Gemma 3 1B IT · LiteRT-LM int4 (AI Edge)",
            fileName = "gemma3-1b-it-int4.litertlm",
            url = "https://huggingface.co/litert-community/Gemma3-1B-IT/resolve/main/gemma3-1b-it-int4.litertlm",
            approxSizeMb = 557,
            minRamGb = 3.0,
        ),
        ModelPreset(
            id = "gemma3-1b-it-task",
            displayName = "Google Gemma 3 1B IT · MediaPipe .task (legacy)",
            fileName = "gemma3-1b-it-int4.task",
            url = "https://huggingface.co/litert-community/Gemma3-1B-IT/resolve/main/gemma3-1b-it-int4.task",
            approxSizeMb = 529,
            minRamGb = 3.0,
        ),
    )
}
