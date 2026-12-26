package com.hrhabib.androidai.inference

import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.ExperimentalGenAiApi
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.prompt.Content
import com.google.mlkit.genai.prompt.GenerateContentRequest
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerativeModel
import com.google.mlkit.genai.prompt.TextPart
import com.google.mlkit.genai.prompt.content
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking

/**
 * [InferenceEngine] backed by **Gemini Nano through ML Kit's Prompt
 * API**, which talks to the OS-level **AICore** service.
 *
 * No model file lives in this app: the system downloads/manages Nano
 * (a one-time ~2–3 GB fetch while on Wi-Fi + charging) and every
 * inference runs locally inside AICore — nothing leaves the phone,
 * and there is no per-token network latency. Ideal partners for this
 * gateway: clients on the LAN get instant, private answers whenever
 * the phone is a Nano-capable device (mainly recent Pixels and some
 * Samsung flagships with AICore installed).
 *
 * Availability is device-dependent, so [load] fails with a clear
 * [EngineException] whenever Nano is not [FeatureStatus.AVAILABLE];
 * callers can then fall back to llama.cpp / LiteRT-LM / MediaPipe.
 * The ML Kit APIs are suspending, so this synchronous engine bridges
 * them with [runBlocking] — generation is always invoked from
 * background threads (gateway request threads / the UI executor).
 */
@OptIn(ExperimentalGenAiApi::class)
class GeminiNanoEngine : InferenceEngine {

    private val lock = Any()

    @Volatile
    private var model: GenerativeModel? = null

    @Volatile
    private var activated = false

    override val nativeAvailable: Boolean
        // AICore is a system service, not a bundled library: presence
        // of the feature is reported by checkStatus(), not by this flag.
        get() = true

    override val loadedModelName: String?
        get() = if (activated) GEMINI_NANO_MODEL_ID else null

    override val isLoaded: Boolean
        get() = activated

    private fun client(): GenerativeModel {
        model?.let { return it }
        return synchronized(lock) {
            model ?: Generation.getClient().also { model = it }
        }
    }

    /**
     * Current AICore feature state as a [FeatureStatus] int constant
     * (AVAILABLE / DOWNLOADABLE / DOWNLOADING / UNAVAILABLE).
     * Blocking — call off the main thread.
     */
    fun status(): Int = runBlocking { client().checkStatus() }

    /** Human-readable [status] for UI/logs. Blocking. */
    fun statusText(): String = when (status()) {
        FeatureStatus.AVAILABLE -> "AVAILABLE — ready to use"
        FeatureStatus.DOWNLOADABLE -> "DOWNLOADABLE — tap Load to download it (once)"
        FeatureStatus.DOWNLOADING -> "DOWNLOADING — AICore is fetching Gemini Nano"
        FeatureStatus.UNAVAILABLE ->
            "UNAVAILABLE — this device does not offer Gemini Nano " +
                "(needs an AICore-capable phone, mainly recent Pixels)"
        else -> "unknown (AICore may still be initialising)"
    }

    /**
     * Download the Gemini Nano feature through AICore when it is
     * [FeatureStatus.DOWNLOADABLE], reporting downloaded bytes via
     * [onProgress]. Blocking — call from a background thread.
     * Returns true when Nano is AVAILABLE afterwards.
     */
    fun downloadNano(onProgress: (downloadedBytes: Long) -> Unit): Boolean {
        return runBlocking {
            val m = client()
            when (m.checkStatus()) {
                FeatureStatus.AVAILABLE -> true
                FeatureStatus.DOWNLOADABLE -> {
                    var completed = false
                    m.download().collect { st ->
                        when (st) {
                            is DownloadStatus.DownloadStarted -> Unit
                            is DownloadStatus.DownloadProgress ->
                                onProgress(st.totalBytesDownloaded)
                            DownloadStatus.DownloadCompleted -> completed = true
                            is DownloadStatus.DownloadFailed ->
                                throw EngineException(
                                    "Gemini Nano download failed: ${st.e.message}",
                                    st.e,
                                )
                        }
                    }
                    completed
                }
                else -> false
            }
        }
    }

    override fun load(modelPath: String, contextSize: Int, threads: Int) {
        // modelPath/contextSize/threads are intentionally unused: Nano
        // is served by AICore with a fixed ~4k-token window, not a file.
        val st = status()
        if (st != FeatureStatus.AVAILABLE) {
            activated = false
            throw EngineException(
                "Gemini Nano is not ready on this device (status: ${statusText()}). " +
                    "If it says DOWNLOADABLE, use the \"Check / download Nano model\" " +
                    "button first. On devices without AICore/Gemini Nano support, " +
                    "use the llama.cpp (GGUF), LiteRT-LM (.litertlm) or MediaPipe " +
                    "(.task) backends instead."
            )
        }
        activated = true
        // Best-effort warm-up so the first token is fast. Failures here
        // (fresh device, AICore still initialising) must not fail load.
        try {
            runBlocking { client().warmup() }
        } catch (_: Exception) {
        }
    }

    override fun unload() {
        activated = false
        synchronized(lock) {
            try {
                model?.close()
            } catch (_: Exception) {
            }
            model = null
        }
    }

    override fun generate(
        messages: List<ChatMessage>,
        params: GenerationParams,
        onToken: (String) -> Unit,
    ): String {
        if (!activated) {
            throw EngineException(
                "Gemini Nano is not loaded. Select the Gemini Nano backend and load it first."
            )
        }
        val request = buildRequest(messages, params)
        val text = StringBuilder()
        try {
            synchronized(lock) {
                runBlocking {
                    client().generateContentStream(request).collect { chunk ->
                        val delta = chunk.candidates.firstOrNull()?.text.orEmpty()
                        if (delta.isNotEmpty()) {
                            text.append(delta)
                            onToken(delta)
                        }
                    }
                }
            }
        } catch (e: EngineException) {
            throw e
        } catch (e: Exception) {
            throw EngineException("Gemini Nano generation failed: ${e.message}", e)
        }
        return text.toString()
    }

    override fun generateRaw(
        prompt: String,
        params: GenerationParams,
        onToken: (String) -> Unit,
    ): String = generate(listOf(ChatMessage("user", prompt)), params, onToken)

    private fun buildRequest(
        messages: List<ChatMessage>,
        params: GenerationParams,
    ): GenerateContentRequest {
        val history = trimMessagesForNano(messages).map { msg ->
            when (msg.role.lowercase()) {
                "assistant", "model" ->
                    content(Content.Role.MODEL) { addPart(TextPart(msg.content)) }
                else ->
                    content(Content.Role.USER) { addPart(TextPart(msg.content)) }
            }
        }
        val builder = GenerateContentRequest.Builder(history)
        builder.temperature = params.temperature.coerceIn(0f, 1f)
        builder.topK = params.topK.coerceIn(1, 250)
        builder.topP = params.topP.coerceIn(0f, 1f)
        builder.candidateCount = 1
        if (params.maxTokens > 0) {
            builder.maxOutputTokens = params.maxTokens.coerceIn(1, 4096)
        }
        return builder.build()
    }
}

/**
 * Adapt an OpenAI-style message list to Gemini Nano's constraints,
 * purely (unit-testable):
 *  - system messages are merged into the first user turn (Nano takes
 *    instructions best-effort that way through this API surface),
 *  - consecutive same-role turns are merged (Nano expects alternating
 *    USER/MODEL content),
 *  - oldest turns are dropped until the transcript fits a rough
 *    ~4k-token budget (very roughly 4 chars/token), and the result
 *    always starts with a user turn.
 */
internal fun trimMessagesForNano(
    messages: List<ChatMessage>,
    maxChars: Int = 10_000,
): List<ChatMessage> {
    if (messages.isEmpty()) return listOf(ChatMessage("user", ""))

    val systemText = messages
        .filter { it.role.equals("system", ignoreCase = true) }
        .joinToString("\n") { it.content }
        .trim()

    // Drop system turns; normalize roles to user/assistant.
    val turns = mutableListOf<ChatMessage>()
    for (m in messages) {
        if (m.role.equals("system", ignoreCase = true)) continue
        val role = if (m.role.equals("assistant", true) || m.role.equals("model", true)) {
            "assistant"
        } else {
            "user"
        }
        val last = turns.lastOrNull()
        if (last != null && last.role == role) {
            turns[turns.lastIndex] = last.copy(content = last.content + "\n" + m.content)
        } else {
            turns.add(ChatMessage(role, m.content))
        }
    }

    if (systemText.isNotEmpty()) {
        val firstUser = turns.indexOfFirst { it.role == "user" }
        if (firstUser >= 0) {
            val t = turns[firstUser]
            turns[firstUser] = t.copy(content = "$systemText\n\n${t.content}")
        } else {
            turns.add(0, ChatMessage("user", systemText))
        }
    }
    if (turns.isEmpty()) return listOf(ChatMessage("user", ""))

    while (turns.size > 1 && turns.sumOf { it.content.length } > maxChars) {
        turns.removeAt(0)
    }
    // Nano conversations must start with USER.
    while (turns.size > 1 && turns[0].role != "user") {
        turns.removeAt(0)
    }
    return turns
}
