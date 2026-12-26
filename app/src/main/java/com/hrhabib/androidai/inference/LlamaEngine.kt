package com.hrhabib.androidai.inference

import java.io.File

/**
 * [InferenceEngine] backed by llama.cpp via JNI: a GGUF model runs
 * entirely on the phone CPU (NEON). A single llama_context is shared,
 * so all generation is serialized with a lock — correct for one model,
 * and phones should not generate twice at once anyway (thermal/RAM).
 *
 * If the native library is absent (built with androidai.native=false,
 * or no NDK), every operation fails with a clear [EngineException]
 * instead of crashing, and the HTTP gateway still serves /health etc.
 */
class LlamaEngine : InferenceEngine {

    private val lock = Any()

    @Volatile
    private var loadedPath: String? = null

    @Volatile
    private var libraryLoaded: Boolean = false

    init {
        libraryLoaded = try {
            System.loadLibrary(LIBRARY_NAME)
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    override val nativeAvailable: Boolean get() = libraryLoaded

    override val loadedModelName: String? get() = loadedPath?.let { File(it).name }

    override val isLoaded: Boolean
        get() = libraryLoaded && loadedPath != null && try {
            NativeLlama.nativeIsLoaded()
        } catch (_: UnsatisfiedLinkError) {
            false
        }

    override fun load(modelPath: String, contextSize: Int, threads: Int) {
        synchronized(lock) {
            if (!libraryLoaded) {
                throw EngineException(
                    "Native inference library (lib$LIBRARY_NAME.so) is not in this build. " +
                        "Enable androidai.native=true, install the NDK, fetch llama.cpp " +
                        "with scripts/fetch-llama.sh, and rebuild."
                )
            }
            val file = File(modelPath)
            if (!file.exists()) throw EngineException("Model file not found: $modelPath")
            // Release any previously loaded model first (frees RAM before reload).
            try {
                NativeLlama.nativeUnload()
            } catch (_: Exception) {
            }
            loadedPath = null
            val safeContext = contextSize.coerceIn(512, 131072)
            val safeThreads = threads.coerceIn(1, 16)
            val rc = NativeLlama.nativeLoad(file.absolutePath, safeContext, safeThreads)
            if (rc != 0) {
                throw EngineException(
                    "llama.cpp failed to load '${file.name}' (code $rc). " +
                        "The file may be corrupt, not a GGUF, or too large for this phone's RAM."
                )
            }
            loadedPath = file.absolutePath
        }
    }

    override fun unload() {
        synchronized(lock) {
            if (libraryLoaded) {
                try {
                    NativeLlama.nativeUnload()
                } catch (_: UnsatisfiedLinkError) {
                }
            }
            loadedPath = null
        }
    }

    override fun generate(
        messages: List<ChatMessage>,
        params: GenerationParams,
        onToken: (String) -> Unit,
    ): String {
        val prompt = PromptBuilder.buildChatPrompt(messages, loadedModelName)
        return generateFromPrompt(prompt, params, onToken)
    }

    override fun generateRaw(
        prompt: String,
        params: GenerationParams,
        onToken: (String) -> Unit,
    ): String = generateFromPrompt(prompt, params, onToken)

    private fun generateFromPrompt(
        prompt: String,
        params: GenerationParams,
        onToken: (String) -> Unit,
    ): String {
        synchronized(lock) {
            if (!libraryLoaded) {
                throw EngineException("Native inference library is not available in this build (see README: native build).")
            }
            if (loadedPath == null || !isLoaded) {
                throw EngineException("No model is loaded. Download/load a GGUF model first.")
            }
            val text = StringBuilder()
            val sink = object : TokenSink {
                override fun onToken(piece: String) {
                    text.append(piece)
                    // May throw (e.g. client disconnected mid-stream);
                    // the native side checks for the pending exception
                    // and stops generating cleanly.
                    onToken(piece)
                }
            }
            val generated = NativeLlama.nativeGenerate(
                prompt,
                params.maxTokens.coerceIn(1, 8192),
                params.temperature,
                params.topP,
                params.topK,
                sink,
            )
            if (generated < 0) {
                throw EngineException("Native generation failed (code $generated).")
            }
            return text.toString()
        }
    }

    companion object {
        const val LIBRARY_NAME = "androidai_llama"
    }
}

/** Process-wide engine shared by the Activity and the foreground service. */
object EngineHolder {
    val engine: InferenceEngine = LlamaEngine()
}
