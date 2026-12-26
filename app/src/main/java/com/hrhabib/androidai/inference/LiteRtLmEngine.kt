package com.hrhabib.androidai.inference

import android.content.Context
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.SamplerConfig
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

/**
 * [InferenceEngine] backed by **LiteRT-LM** (Google AI Edge) running a
 * `.litertlm` model on the bundled **LiteRT** runtime.
 *
 * This is Google's recommended path for new on-device LLM apps:
 * lower-latency prefill/decode than a generic interpreter loop, and
 * CPU/GPU/NPU backend selection. Everything executes locally — the
 * model file lives in app-private storage (downloaded from
 * Hugging Face's litert-community by the user, never bundled in the
 * APK) and no prompt ever leaves the phone.
 *
 * One [Engine] is kept loaded; a fresh [Conversation] is created per
 * request (seeded with the request's history + system instruction)
 * and closed afterwards. Like the llama.cpp engine, generation is
 * serialized — phones should not decode twice at once anyway.
 * `Engine.initialize()` blocks for seconds, so [load] must be called
 * from a background thread (the UI already does this).
 */
class LiteRtLmEngine(context: Context) : InferenceEngine {

    private val appContext: Context = context.applicationContext
    private val lock = Any()

    @Volatile
    private var engine: Engine? = null

    @Volatile
    private var loadedPath: String? = null

    override val nativeAvailable: Boolean
        // The LiteRT-LM AAR bundles its native runtime (LiteRT + JNI),
        // so "available" only fails at load time on exotic ABIs — and
        // load() then reports a precise EngineException.
        get() = true

    override val loadedModelName: String?
        get() = loadedPath?.let { File(it).name }

    override val isLoaded: Boolean
        get() = engine != null

    override fun load(modelPath: String, contextSize: Int, threads: Int) {
        synchronized(lock) {
            val file = File(modelPath)
            if (!file.exists()) throw EngineException("Model file not found: $modelPath")
            // Release any previously loaded model first (frees RAM).
            closeEngineLocked()

            val cacheDir = File(appContext.cacheDir, "litertlm").apply { mkdirs() }
            val config = EngineConfig(
                modelPath = file.absolutePath,
                backend = Backend.CPU(threadCount = threads.coerceIn(1, 16)),
                // The UI context field doubles as the LiteRT-LM token
                // budget (input+output), capping KV-cache RAM.
                maxNumTokens = contextSize.coerceIn(512, 131072),
                cacheDir = cacheDir.absolutePath,
            )
            val created = Engine(config)
            try {
                created.initialize()
            } catch (t: Throwable) {
                try {
                    created.close()
                } catch (_: Throwable) {
                }
                throw EngineException(
                    "LiteRT-LM failed to load '${file.name}': ${t.message}. " +
                        "Make sure it is a .litertlm model (e.g. from " +
                        "huggingface.co/litert-community) and that the phone has enough RAM.",
                    t,
                )
            }
            engine = created
            loadedPath = file.absolutePath
        }
    }

    override fun unload() {
        synchronized(lock) {
            closeEngineLocked()
        }
    }

    private fun closeEngineLocked() {
        val e = engine
        engine = null
        loadedPath = null
        if (e != null) {
            try {
                e.close()
            } catch (_: Throwable) {
                // Engine.close() throws when not initialized; the
                // engine is going away either way, so stay quiet.
            }
        }
    }

    override fun generate(
        messages: List<ChatMessage>,
        params: GenerationParams,
        onToken: (String) -> Unit,
    ): String {
        synchronized(lock) {
            val eng = engine
                ?: throw EngineException(
                    "No LiteRT-LM model is loaded. Download/load a .litertlm model first."
                )

            val system = messages
                .filter { it.role.equals("system", ignoreCase = true) }
                .joinToString("\n") { it.content }
                .trim()
            val turns = messages.filterNot { it.role.equals("system", ignoreCase = true) }

            val lastUser = turns.indexOfLast { it.role.equals("user", ignoreCase = true) }
            val history: List<Message>
            val lastText: String
            if (lastUser < 0) {
                // No user turn (e.g. raw completion): send the whole
                // transcript as one user message.
                history = emptyList()
                lastText = turns.joinToString("\n") { "${it.role}: ${it.content}" }
            } else {
                history = turns.subList(0, lastUser).map { m ->
                    when (m.role.lowercase()) {
                        "assistant", "model" -> Message.model(m.content)
                        else -> Message.user(m.content)
                    }
                }
                lastText = turns[lastUser].content
            }

            val conversation: Conversation = try {
                eng.createConversation(
                    ConversationConfig(
                        systemInstruction = if (system.isNotEmpty()) Contents.of(system) else null,
                        initialMessages = history,
                        samplerConfig = SamplerConfig(
                            topK = params.topK.coerceIn(1, 500),
                            topP = params.topP.toDouble().coerceIn(0.0, 1.0),
                            temperature = params.temperature.toDouble().coerceAtLeast(0.0),
                        ),
                        maxOutputToken = params.maxTokens.coerceIn(1, 8192),
                    )
                )
            } catch (t: Throwable) {
                throw EngineException("LiteRT-LM conversation failed: ${t.message}", t)
            }

            try {
                val done = CountDownLatch(1)
                val errorRef = AtomicReference<Throwable?>(null)
                val emitted = StringBuilder()
                val full = StringBuilder()
                var forward = true
                conversation.sendMessageAsync(
                    Message.user(lastText),
                    object : MessageCallback {
                        override fun onMessage(message: Message) {
                            val delta = StreamDelta.delta(message.toString(), emitted)
                            if (delta.isNotEmpty()) {
                                full.append(delta)
                                if (forward) {
                                    try {
                                        onToken(delta)
                                    } catch (_: Throwable) {
                                        // Client went away mid-stream:
                                        // stop forwarding, let decode finish.
                                        forward = false
                                    }
                                }
                            }
                        }

                        override fun onDone() {
                            done.countDown()
                        }

                        override fun onError(throwable: Throwable) {
                            errorRef.set(throwable)
                            done.countDown()
                        }
                    },
                )
                done.await()
                errorRef.get()?.let { t ->
                    throw EngineException("LiteRT-LM generation failed: ${t.message}", t)
                }
                return full.toString()
            } finally {
                try {
                    conversation.close()
                } catch (_: Throwable) {
                }
            }
        }
    }

    override fun generateRaw(
        prompt: String,
        params: GenerationParams,
        onToken: (String) -> Unit,
    ): String = generate(listOf(ChatMessage("user", prompt)), params, onToken)
}
