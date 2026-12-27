package com.hrhabib.androidai.inference

import android.content.Context

/**
 * Routes generation to the active on-device backend:
 *  - llama.cpp (GGUF files) — the original engine.
 *  - Gemini Nano via ML Kit/AICore (no file; see [GEMINI_NANO_MODEL_ID]).
 *  - LiteRT-LM (`.litertlm` files) — Google AI Edge on the LiteRT runtime.
 *  - MediaPipe LLM Inference (`.task` files) — legacy Google stack.
 *
 * The HTTP gateway and the in-app chat only ever see this one
 * [InferenceEngine], so switching backends is transparent to API
 * clients: `/v1/models` simply reports the active model's name.
 *
 * [load] unloads every other backend before loading the new model —
 * these engines are RAM-hungry and only one should be resident on a
 * phone at a time. If the load fails, the previous backend stays
 * selected (but unloaded), and the failure surfaces as an
 * [EngineException] with an actionable message.
 */
class EngineRouter(context: Context) : InferenceEngine {

    private val appContext: Context = context.applicationContext
    private val llamaEngine = LlamaEngine()

    @Volatile
    private var nanoEngine: GeminiNanoEngine? = null

    @Volatile
    private var liteRtLmEngine: LiteRtLmEngine? = null

    @Volatile
    private var mediaPipeEngine: MediaPipeEngine? = null

    @Volatile
    private var active: InferenceEngine = llamaEngine

    @Volatile
    var activeKind: BackendKind = BackendKind.LLAMA
        private set

    private fun liteRtLm(): LiteRtLmEngine = synchronized(this) {
        liteRtLmEngine ?: LiteRtLmEngine(appContext).also { liteRtLmEngine = it }
    }

    private fun mediaPipe(): MediaPipeEngine = synchronized(this) {
        mediaPipeEngine ?: MediaPipeEngine(appContext).also { mediaPipeEngine = it }
    }

    /** The Gemini Nano engine (created lazily; creation is cheap). */
    fun nano(): GeminiNanoEngine = synchronized(this) {
        nanoEngine ?: GeminiNanoEngine().also { nanoEngine = it }
    }

    private fun engineFor(kind: BackendKind): InferenceEngine = when (kind) {
        BackendKind.LLAMA -> llamaEngine
        BackendKind.GEMINI_NANO -> nano()
        BackendKind.LITERTLM -> liteRtLm()
        BackendKind.MEDIAPIPE -> mediaPipe()
    }

    override val isLoaded: Boolean
        get() = active.isLoaded

    override val loadedModelName: String?
        get() = active.loadedModelName

    override val nativeAvailable: Boolean
        get() = active.nativeAvailable

    /** Whether the llama.cpp backend (specifically) is built in. */
    val llamaNativeAvailable: Boolean
        get() = llamaEngine.nativeAvailable

    override fun load(modelPath: String, contextSize: Int, threads: Int) {
        val kind = backendKindForModelFile(modelPath)
        val target = engineFor(kind)
        // Free RAM first: unload every other resident backend.
        for ((otherKind, otherEngine) in listOf(
            BackendKind.LLAMA to llamaEngine,
            BackendKind.GEMINI_NANO to nano(),
            BackendKind.LITERTLM to liteRtLm(),
            BackendKind.MEDIAPIPE to mediaPipe(),
        )) {
            if (otherKind != kind) {
                try {
                    otherEngine.unload()
                } catch (_: Exception) {
                }
            }
        }
        target.load(modelPath, contextSize, threads)
        active = target
        activeKind = kind
    }

    override fun unload() {
        try {
            active.unload()
        } catch (_: Exception) {
        }
    }

    override fun generate(
        messages: List<ChatMessage>,
        params: GenerationParams,
        onToken: (String) -> Unit,
    ): String = active.generate(messages, params, onToken)

    override fun generateRaw(
        prompt: String,
        params: GenerationParams,
        onToken: (String) -> Unit,
    ): String = active.generateRaw(prompt, params, onToken)
}

/**
 * Process-wide holder shared by the Activity and the foreground
 * service. [init] installs the multi-backend [EngineRouter]; before
 * that, [engine] falls back to a plain llama.cpp engine so early
 * callers (e.g. a service started before the Activity) never see null.
 */
object EngineHolder {

    private val fallback: InferenceEngine by lazy { LlamaEngine() }

    @Volatile
    var router: EngineRouter? = null
        private set

    val engine: InferenceEngine
        get() = router ?: fallback

    fun init(context: Context) {
        if (router == null) {
            synchronized(this) {
                if (router == null) {
                    router = EngineRouter(context)
                }
            }
        }
    }
}
