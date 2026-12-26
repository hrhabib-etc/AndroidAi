package com.hrhabib.androidai.server

import com.hrhabib.androidai.DeviceProfile
import com.hrhabib.androidai.DeviceRecommender
import com.hrhabib.androidai.inference.ChatMessage
import com.hrhabib.androidai.inference.EngineException
import com.hrhabib.androidai.inference.GenerationParams
import com.hrhabib.androidai.inference.InferenceEngine
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger

data class GatewayConfig(
    val port: Int = 8080,
    /** Empty = no authentication (LAN/trusted networks only). */
    val apiKey: String = "",
    /** Hard ceiling for max_tokens so one client cannot hog the phone. */
    val maxTokensCap: Int = 4096,
)

/**
 * A tiny zero-dependency HTTP server (java.net.ServerSocket only) that
 * exposes an OpenAI-compatible API for the on-device model:
 *
 *   GET  /                              browser chat playground
 *   GET  /health                        liveness + device/model status
 *   GET  /v1/models                     OpenAI model list
 *   GET  /v1/device                     phone profile + recommendation
 *   POST /v1/chat/completions           chat (streaming SSE supported)
 *   POST /v1/completions                raw text completion
 *
 * Pure JVM/Kotlin — no Android APIs — so it is unit-testable and the
 * exact same code path serves real clients.
 */
class AiGatewayServer(
    private val engine: InferenceEngine,
    private val config: GatewayConfig,
    private val deviceProvider: () -> DeviceProfile,
    private val modelNameProvider: () -> String?,
    private val logger: (String) -> Unit = {},
) {
    @Volatile
    private var running: Boolean = false

    private var serverSocket: ServerSocket? = null
    private val executor = Executors.newFixedThreadPool(
        8,
        ThreadFactory { r -> Thread(r, "androidai-http").apply { isDaemon = true } },
    )
    private val secureRandom = SecureRandom()
    private val requestCounter = AtomicInteger(0)

    @Volatile
    private var startedAtMs: Long = 0L

    val isRunning: Boolean get() = running

    /** Actual bound port (useful when config.port == 0 in tests). */
    val actualPort: Int get() = serverSocket?.localPort ?: config.port

    @Synchronized
    fun start() {
        if (running) return
        val socket = ServerSocket()
        socket.reuseAddress = true
        socket.bind(InetSocketAddress("0.0.0.0", config.port))
        serverSocket = socket
        startedAtMs = System.currentTimeMillis()
        running = true
        val thread = Thread({ acceptLoop(socket) }, "androidai-accept")
        thread.isDaemon = true
        thread.start()
        log("Gateway listening on 0.0.0.0:${socket.localPort}")
    }

    @Synchronized
    fun stop() {
        if (!running) return
        running = false
        try {
            serverSocket?.close()
        } catch (_: IOException) {
        }
        serverSocket = null
        executor.shutdownNow()
        log("Gateway stopped")
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (running) {
            try {
                val client = socket.accept()
                executor.execute { handle(client) }
            } catch (e: IOException) {
                if (running) log("Accept error: ${e.message}")
                break
            } catch (_: Exception) {
                break
            }
        }
    }

    // ------------------------------------------------------------------
    // HTTP plumbing
    // ------------------------------------------------------------------

    private fun handle(client: Socket) {
        try {
            client.use { socket ->
                socket.soTimeout = READ_TIMEOUT_SECONDS * 1000
                val input = BufferedInputStream(socket.getInputStream())
                val out = socket.getOutputStream()

                val requestLine = readLine(input) ?: return@use
                if (requestLine.isBlank()) return@use
                val parts = requestLine.split(' ')
                if (parts.size < 2) {
                    writeError(out, 400, "invalid_request_error", "Malformed request line")
                    return@use
                }
                val method = parts[0].uppercase()
                val rawPath = parts[1]
                val path = rawPath.substringBefore('?')

                val headers = LinkedHashMap<String, String>()
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        headers[line.substring(0, idx).trim().lowercase()] =
                            line.substring(idx + 1).trim()
                    }
                }

                val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
                if (contentLength < 0 || contentLength > MAX_BODY_BYTES) {
                    writeError(out, 413, "invalid_request_error", "Request body too large")
                    return@use
                }
                val bodyBytes = ByteArray(contentLength)
                var read = 0
                while (read < contentLength) {
                    val n = input.read(bodyBytes, read, contentLength - read)
                    if (n < 0) break
                    read += n
                }
                val body = String(bodyBytes, Charsets.UTF_8)
                route(method, path, headers, body, out)
            }
        } catch (_: IOException) {
            // Client went away mid-request/response; nothing useful to do.
        } catch (e: Exception) {
            log("Unhandled error: ${e.message}")
        }
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        var first = true
        while (true) {
            val b = input.read()
            if (b < 0) return if (first) null else sb.toString().trimEnd('\r')
            first = false
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(b.toChar())
            if (sb.length > MAX_LINE_CHARS) throw IOException("Header line too long")
        }
    }

    private fun route(
        method: String,
        path: String,
        headers: Map<String, String>,
        body: String,
        out: OutputStream,
    ) {
        if (method == "OPTIONS") {
            writeBytes(out, 204, "text/plain", ByteArray(0))
            return
        }

        when {
            method == "GET" && (path == "/" || path == "/index.html") -> {
                writeBytes(out, 200, "text/html; charset=utf-8", WebUi.HTML.toByteArray(Charsets.UTF_8))
                return
            }

            method == "GET" && path == "/health" -> {
                writeBytes(out, 200, "application/json", healthJson().toByteArray(Charsets.UTF_8))
                return
            }

            method == "GET" && path == "/favicon.ico" -> {
                writeBytes(out, 204, "text/plain", ByteArray(0))
                return
            }
        }

        if (path.startsWith("/v1/")) {
            if (!isAuthorized(headers)) {
                writeError(out, 401, "authentication_error", "Missing or invalid API key")
                return
            }
            when {
                method == "GET" && path == "/v1/models" -> {
                    writeBytes(out, 200, "application/json", modelsJson().toByteArray(Charsets.UTF_8))
                }

                method == "GET" && path == "/v1/device" -> {
                    writeBytes(out, 200, "application/json", deviceJson().toByteArray(Charsets.UTF_8))
                }

                method == "POST" && path == "/v1/chat/completions" -> handleChat(body, out)
                method == "POST" && path == "/v1/completions" -> handleCompletion(body, out)
                else -> writeError(out, 404, "not_found_error", "Unknown endpoint: $method $path")
            }
            return
        }

        writeError(out, 404, "not_found_error", "Unknown path: $path")
    }

    private fun isAuthorized(headers: Map<String, String>): Boolean {
        if (config.apiKey.isBlank()) return true
        val auth = headers["authorization"]?.trim()
        if (auth != null) {
            val token = if (auth.lowercase().startsWith("bearer ")) auth.substring(7).trim() else auth
            if (token == config.apiKey) return true
        }
        if (headers["x-api-key"]?.trim() == config.apiKey) return true
        return false
    }

    // ------------------------------------------------------------------
    // Endpoints
    // ------------------------------------------------------------------

    private fun modelId(): String = modelNameProvider() ?: "androidai-local"

    private fun healthJson(): String {
        val profile = deviceProvider()
        val uptime = if (startedAtMs > 0) (System.currentTimeMillis() - startedAtMs) / 1000 else 0
        val ramGb = String.format(Locale.US, "%.2f", profile.totalRamGb)
        return "{" +
            "\"status\":\"ok\"," +
            "\"model_loaded\":${engine.isLoaded}," +
            "\"model\":${JsonWriter.quote(modelId())}," +
            "\"native_available\":${engine.nativeAvailable}," +
            "\"port\":$actualPort," +
            "\"uptime_seconds\":$uptime," +
            "\"device\":{" +
            "\"ram_gb\":$ramGb," +
            "\"cpu_cores\":${profile.cpuCores}," +
            "\"abi\":${JsonWriter.quote(profile.abi)}," +
            "\"android\":${JsonWriter.quote(profile.androidVersion)}," +
            "\"name\":${JsonWriter.quote(profile.deviceModel)}" +
            "}" +
            "}"
    }

    private fun modelsJson(): String {
        val created = System.currentTimeMillis() / 1000
        return "{\"object\":\"list\",\"data\":[{" +
            "\"id\":${JsonWriter.quote(modelId())}," +
            "\"object\":\"model\"," +
            "\"created\":$created," +
            "\"owned_by\":\"android-ai\"" +
            "}]}"
    }

    private fun deviceJson(): String {
        val profile = deviceProvider()
        val rec = DeviceRecommender.recommend(profile)
        val ramGb = String.format(Locale.US, "%.2f", profile.totalRamGb)
        return "{" +
            "\"device\":{" +
            "\"name\":${JsonWriter.quote(profile.deviceModel)}," +
            "\"ram_gb\":$ramGb," +
            "\"cpu_cores\":${profile.cpuCores}," +
            "\"abi\":${JsonWriter.quote(profile.abi)}," +
            "\"android\":${JsonWriter.quote(profile.androidVersion)}" +
            "}," +
            "\"model_loaded\":${engine.isLoaded}," +
            "\"model\":${JsonWriter.quote(modelId())}," +
            "\"recommended\":{" +
            "\"preset_id\":${JsonWriter.quote(rec.preset.id)}," +
            "\"name\":${JsonWriter.quote(rec.preset.displayName)}," +
            "\"file\":${JsonWriter.quote(rec.preset.fileName)}," +
            "\"approx_size_mb\":${rec.preset.approxSizeMb}," +
            "\"context_size\":${rec.contextSize}," +
            "\"threads\":${rec.threads}" +
            "}" +
            "}"
    }

    private fun handleChat(body: String, out: OutputStream) {
        val request = parseBodyObject(body, out) ?: return
        val messageValues = request.array("messages")
        if (messageValues == null || messageValues.isEmpty()) {
            writeError(out, 400, "invalid_request_error", "'messages' must be a non-empty array")
            return
        }
        val messages = messageValues.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            ChatMessage(
                role = obj.string("role") ?: "user",
                content = extractContent(obj["content"]),
            )
        }
        if (messages.isEmpty()) {
            writeError(out, 400, "invalid_request_error", "No readable messages in request")
            return
        }
        if (!engine.isLoaded) {
            writeError(out, 503, "model_not_loaded", "No model is loaded on the phone. Open AndroidAi, download/load a GGUF model, then retry.")
            return
        }

        val params = generationParams(request)
        val stream = request.booleanOrDefault("stream", false)
        val id = newRequestId()
        val created = System.currentTimeMillis() / 1000
        val promptChars = messages.sumOf { it.content.length }
        requestCounter.incrementAndGet()

        if (stream) {
            writeStreamHeaders(out)
            try {
                writeChatChunk(out, id, created, roleDelta = true, content = null, finishReason = null)
                val completionTokens = AtomicInteger(0)
                engine.generate(messages, params) { piece ->
                    completionTokens.incrementAndGet()
                    writeChatChunk(out, id, created, roleDelta = false, content = piece, finishReason = null)
                }
                writeChatChunk(out, id, created, roleDelta = false, content = "", finishReason = "stop")
                writeEvent(out, "[DONE]")
            } catch (e: EngineException) {
                log("Chat generation failed: ${e.message}")
                try {
                    writeChatChunk(out, id, created, roleDelta = false, content = "", finishReason = "stop")
                    writeEvent(out, "[DONE]")
                } catch (_: IOException) {
                }
            }
            finishStream(out)
            log("POST /v1/chat/completions stream=true")
        } else {
            try {
                val completionTokens = AtomicInteger(0)
                val text = engine.generate(messages, params) { completionTokens.incrementAndGet() }
                val usagePrompt = estimateTokens(promptChars)
                val usageCompletion = completionTokens.get()
                val json = "{" +
                    "\"id\":${JsonWriter.quote(id)}," +
                    "\"object\":\"chat.completion\"," +
                    "\"created\":$created," +
                    "\"model\":${JsonWriter.quote(modelId())}," +
                    "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":${JsonWriter.quote(text)}},\"finish_reason\":\"stop\"}]," +
                    "\"usage\":{\"prompt_tokens\":$usagePrompt,\"completion_tokens\":$usageCompletion,\"total_tokens\":${usagePrompt + usageCompletion}}" +
                    "}"
                writeBytes(out, 200, "application/json", json.toByteArray(Charsets.UTF_8))
            } catch (e: EngineException) {
                writeError(out, 503, "engine_error", e.message ?: "Generation failed")
            }
            log("POST /v1/chat/completions stream=false")
        }
    }

    private fun handleCompletion(body: String, out: OutputStream) {
        val request = parseBodyObject(body, out) ?: return
        val prompt = extractContent(request["prompt"])
        if (prompt.isBlank()) {
            writeError(out, 400, "invalid_request_error", "'prompt' must be a non-empty string")
            return
        }
        if (!engine.isLoaded) {
            writeError(out, 503, "model_not_loaded", "No model is loaded on the phone. Open AndroidAi, download/load a GGUF model, then retry.")
            return
        }
        val params = generationParams(request)
        val stream = request.booleanOrDefault("stream", false)
        val id = "cmpl-" + randomHex(12)
        val created = System.currentTimeMillis() / 1000

        if (stream) {
            writeStreamHeaders(out)
            try {
                engine.generateRaw(prompt, params) { piece ->
                    val chunk = "{" +
                        "\"id\":${JsonWriter.quote(id)}," +
                        "\"object\":\"text_completion\"," +
                        "\"created\":$created," +
                        "\"model\":${JsonWriter.quote(modelId())}," +
                        "\"choices\":[{\"index\":0,\"text\":${JsonWriter.quote(piece)},\"finish_reason\":null}]" +
                        "}"
                    writeEvent(out, chunk)
                }
                val finalChunk = "{" +
                    "\"id\":${JsonWriter.quote(id)}," +
                    "\"object\":\"text_completion\"," +
                    "\"created\":$created," +
                    "\"model\":${JsonWriter.quote(modelId())}," +
                    "\"choices\":[{\"index\":0,\"text\":\"\",\"finish_reason\":\"stop\"}]" +
                    "}"
                writeEvent(out, finalChunk)
                writeEvent(out, "[DONE]")
            } catch (_: EngineException) {
                finishStream(out)
                return
            }
            finishStream(out)
        } else {
            try {
                val completionTokens = AtomicInteger(0)
                val text = engine.generateRaw(prompt, params) { completionTokens.incrementAndGet() }
                val usagePrompt = estimateTokens(prompt.length)
                val usageCompletion = completionTokens.get()
                val json = "{" +
                    "\"id\":${JsonWriter.quote(id)}," +
                    "\"object\":\"text_completion\"," +
                    "\"created\":$created," +
                    "\"model\":${JsonWriter.quote(modelId())}," +
                    "\"choices\":[{\"index\":0,\"text\":${JsonWriter.quote(text)},\"finish_reason\":\"stop\"}]," +
                    "\"usage\":{\"prompt_tokens\":$usagePrompt,\"completion_tokens\":$usageCompletion,\"total_tokens\":${usagePrompt + usageCompletion}}" +
                    "}"
                writeBytes(out, 200, "application/json", json.toByteArray(Charsets.UTF_8))
            } catch (e: EngineException) {
                writeError(out, 503, "engine_error", e.message ?: "Generation failed")
            }
        }
        log("POST /v1/completions stream=$stream")
    }

    // ------------------------------------------------------------------
    // Request helpers
    // ------------------------------------------------------------------

    private fun parseBodyObject(body: String, out: OutputStream): JsonObject? {
        val value = try {
            JsonParser.parse(body)
        } catch (e: JsonParseException) {
            writeError(out, 400, "invalid_request_error", "Invalid JSON: ${e.message}")
            return null
        }
        val obj = value as? JsonObject
        if (obj == null) {
            writeError(out, 400, "invalid_request_error", "Request body must be a JSON object")
            return null
        }
        return obj
    }

    private fun generationParams(request: JsonObject): GenerationParams {
        val temperature = ((request["temperature"] as? JsonNumber)?.asFloat ?: 0.7f).coerceIn(0f, 2f)
        val topP = ((request["top_p"] as? JsonNumber)?.asFloat ?: 0.95f).coerceIn(0f, 1f)
        val topK = (request.int("top_k") ?: 40).coerceIn(0, 200)
        val maxTokens = (request.int("max_tokens") ?: request.int("max_completion_tokens") ?: 512)
            .coerceIn(1, config.maxTokensCap)
        return GenerationParams(
            temperature = temperature,
            topP = topP,
            topK = topK,
            maxTokens = maxTokens,
        )
    }

    /** OpenAI allows content as a string or as an array of parts (text parts are used). */
    private fun extractContent(value: JsonValue?): String = when (value) {
        is JsonString -> value.value
        is JsonArray -> value.items.joinToString("") { part ->
            when (part) {
                is JsonString -> part.value
                is JsonObject -> part.string("text") ?: part.string("content") ?: ""
                else -> ""
            }
        }

        is JsonObject -> value.string("text") ?: ""
        else -> ""
    }

    private fun estimateTokens(chars: Int): Int = maxOf(1, (chars + 3) / 4)

    private fun newRequestId(): String = "chatcmpl-" + randomHex(16)

    private fun randomHex(chars: Int): String {
        val bytes = ByteArray((chars + 1) / 2)
        secureRandom.nextBytes(bytes)
        val hex = bytes.joinToString("") { byte -> String.format(Locale.US, "%02x", byte) }
        return hex.substring(0, chars)
    }

    // ------------------------------------------------------------------
    // Response writing
    // ------------------------------------------------------------------

    private fun writeBytes(out: OutputStream, status: Int, contentType: String, payload: ByteArray) {
        val head = "HTTP/1.1 $status ${reasonPhrase(status)}\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${payload.size}\r\n" +
            corsHeaders() +
            "Connection: close\r\n" +
            "\r\n"
        out.write(head.toByteArray(Charsets.US_ASCII))
        out.write(payload)
        out.flush()
    }

    private fun writeError(out: OutputStream, status: Int, type: String, message: String) {
        val json = "{\"error\":{\"message\":${JsonWriter.quote(message)},\"type\":${JsonWriter.quote(type)},\"code\":${JsonWriter.quote(type)}}}"
        try {
            writeBytes(out, status, "application/json", json.toByteArray(Charsets.UTF_8))
        } catch (_: IOException) {
        }
    }

    private fun writeStreamHeaders(out: OutputStream) {
        val head = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: text/event-stream; charset=utf-8\r\n" +
            "Cache-Control: no-cache\r\n" +
            "X-Accel-Buffering: no\r\n" +
            "Transfer-Encoding: chunked\r\n" +
            corsHeaders() +
            "Connection: close\r\n" +
            "\r\n"
        out.write(head.toByteArray(Charsets.US_ASCII))
        out.flush()
    }

    private fun writeChatChunk(
        out: OutputStream,
        id: String,
        created: Long,
        roleDelta: Boolean,
        content: String?,
        finishReason: String?,
    ) {
        val delta = when {
            roleDelta -> "\"role\":\"assistant\""
            finishReason != null -> ""
            else -> "\"content\":${JsonWriter.quote(content ?: "")}"
        }
        val finish = if (finishReason == null) "null" else JsonWriter.quote(finishReason)
        val json = "{" +
            "\"id\":${JsonWriter.quote(id)}," +
            "\"object\":\"chat.completion.chunk\"," +
            "\"created\":$created," +
            "\"model\":${JsonWriter.quote(modelId())}," +
            "\"choices\":[{\"index\":0,\"delta\":{$delta},\"finish_reason\":$finish}]" +
            "}"
        writeEvent(out, json)
    }

    private fun writeEvent(out: OutputStream, data: String) {
        val payload = "data: $data\n\n".toByteArray(Charsets.UTF_8)
        writeChunk(out, payload)
    }

    private fun writeChunk(out: OutputStream, payload: ByteArray) {
        val sizeLine = String.format(Locale.US, "%x\r\n", payload.size).toByteArray(Charsets.US_ASCII)
        out.write(sizeLine)
        out.write(payload)
        out.write(CRLF)
        out.flush()
    }

    private fun finishStream(out: OutputStream) {
        try {
            out.write("0\r\n\r\n".toByteArray(Charsets.US_ASCII))
            out.flush()
        } catch (_: IOException) {
        }
    }

    private fun corsHeaders(): String =
        "Access-Control-Allow-Origin: *\r\n" +
            "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n" +
            "Access-Control-Allow-Headers: Authorization, Content-Type, X-API-Key\r\n" +
            "Access-Control-Max-Age: 86400\r\n"

    private fun reasonPhrase(status: Int): String = when (status) {
        200 -> "OK"
        204 -> "No Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        404 -> "Not Found"
        413 -> "Payload Too Large"
        503 -> "Service Unavailable"
        else -> "OK"
    }

    private fun log(message: String) {
        try {
            logger(message)
        } catch (_: Exception) {
        }
    }

    private companion object {
        const val READ_TIMEOUT_SECONDS = 120
        const val MAX_BODY_BYTES = 16 * 1024 * 1024
        const val MAX_LINE_CHARS = 8192
        val CRLF: ByteArray = byteArrayOf(13, 10)
    }
}
