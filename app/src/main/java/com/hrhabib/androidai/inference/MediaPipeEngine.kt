package com.hrhabib.androidai.inference

import android.content.Context
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import com.google.mediapipe.tasks.genai.llminference.LlmInferenceSession
import com.google.mediapipe.tasks.genai.llminference.ProgressListener
import java.io.File

/**
 * [InferenceEngine] backed by **MediaPipe LLM Inference** (Google
 * AI Edge's earlier on-device LLM stack) running a `.task` model
 * bundle entirely on the phone — prompts never leave the device.
 *
 * Upstream this API is in maintenance-only mode and Google steers
 * new projects to LiteRT-LM (see [LiteRtLmEngine]); this backend is
 * kept so existing `.task` bundles (e.g. Gemma 3 1B int4 from
 * huggingface.co/litert-community) keep working in the same gateway.
 *
 * One [LlmInference] engine stays loaded; a fresh session is created
 * per request, seeded with the request transcript, and closed after.
 * Generation is serialized, like the other engines.
 */
@Suppress("DEPRECATION")
class MediaPipeEngine(context: Context) : InferenceEngine {

    private val appContext: Context = context.applicationContext
    private val lock = Any()

    @Volatile
    private var llm: LlmInference? = null

    @Volatile
    private var loadedPath: String? = null

    override val nativeAvailable: Boolean
        // libmediapipe_tasks ships inside the tasks-genai AAR; load()
        // surfaces a clear error on the rare ABI without it.
        get() = true

    override val loadedModelName: String?
        get() = loadedPath?.let { File(it).name }

    override val isLoaded: Boolean
        get() = llm != null

    override fun load(modelPath: String, contextSize: Int, threads: Int) {
        synchronized(lock) {
            val file = File(modelPath)
            if (!file.exists()) throw EngineException("Model file not found: $modelPath")
            // Release any previously loaded model first (frees RAM).
            closeEngineLocked()

            try {
                val options = LlmInference.LlmInferenceOptions.builder()
                    .setModelPath(file.absolutePath)
                    // MediaPipe's token budget covers input + output;
                    // the UI context field maps onto it directly.
                    .setMaxTokens(contextSize.coerceIn(1024, 16384))
                    .setPreferredBackend(LlmInference.Backend.CPU)
                    .build()
                llm = LlmInference.createFromOptions(appContext, options)
                loadedPath = file.absolutePath
            } catch (t: Throwable) {
                throw EngineException(
                    "MediaPipe failed to load '${file.name}': ${t.message}. " +
                        "Make sure it is a .task LLM bundle (e.g. from " +
                        "huggingface.co/litert-community) and enough RAM is free.",
                    t,
                )
            }
        }
    }

    override fun unload() {
        synchronized(lock) {
            closeEngineLocked()
        }
    }

    private fun closeEngineLocked() {
        val e = llm
        llm = null
        loadedPath = null
        if (e != null) {
            try {
                e.close()
            } catch (_: Throwable) {
            }
        }
    }

    override fun generate(
        messages: List<ChatMessage>,
        params: GenerationParams,
        onToken: (String) -> Unit,
    ): String {
        synchronized(lock) {
            val inf = llm
                ?: throw EngineException(
                    "No MediaPipe model is loaded. Download/load a .task model first."
                )

            val sessionOptions = LlmInferenceSession.LlmInferenceSessionOptions.builder()
                .setTopK(params.topK.coerceIn(1, 500))
                .setTopP(params.topP.coerceIn(0f, 1f))
                .setTemperature(params.temperature.coerceIn(0f, 2f))
                .build()
            val session = try {
                LlmInferenceSession.createFromOptions(inf, sessionOptions)
            } catch (t: Throwable) {
                throw EngineException("MediaPipe session failed: ${t.message}", t)
            }

            try {
                session.addQueryChunk(buildTranscript(messages))

                val emitted = StringBuilder()
                var forward = true
                val future = session.generateResponseAsync(
                    ProgressListener<String> { partial, _done ->
                        val delta = StreamDelta.delta(partial ?: "", emitted)
                        if (delta.isNotEmpty() && forward) {
                            try {
                                onToken(delta)
                            } catch (_: Throwable) {
                                forward = false
                            }
                        }
                    }
                )
                val result = try {
                    future.get()
                } catch (e: Exception) {
                    throw EngineException("MediaPipe generation failed: ${e.message}", e)
                }

                // The future's result is authoritative. Flush whatever
                // the listener has not forwarded yet (covers engines
                // that never fire progress callbacks).
                val finalText = if (result.isNotBlank()) result else emitted.toString()
                if (forward) {
                    val rest = StreamDelta.delta(finalText, emitted)
                    if (rest.isNotEmpty()) {
                        try {
                            onToken(rest)
                        } catch (_: Throwable) {
                            // Client already gone; the text is still returned.
                        }
                    }
                }
                return finalText
            } finally {
                try {
                    session.close()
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

    /**
     * MediaPipe sessions apply the model's own chat template to the
     * accumulated query text, so a per-request fresh session receives
     * the whole conversation as one transcript. A single user message
     * (the common raw case) is passed through untouched.
     */
    private fun buildTranscript(messages: List<ChatMessage>): String {
        if (messages.size == 1 && messages[0].role.equals("user", ignoreCase = true)) {
            return messages[0].content
        }
        return messages.joinToString("\n") { m ->
            val who = when (m.role.lowercase()) {
                "system" -> "System"
                "assistant", "model" -> "Assistant"
                else -> "User"
            }
            "$who: ${m.content}"
        }
    }
}
