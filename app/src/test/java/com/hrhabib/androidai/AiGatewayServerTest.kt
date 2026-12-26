package com.hrhabib.androidai

import com.hrhabib.androidai.inference.ChatMessage
import com.hrhabib.androidai.inference.GenerationParams
import com.hrhabib.androidai.inference.InferenceEngine
import com.hrhabib.androidai.server.AiGatewayServer
import com.hrhabib.androidai.server.GatewayConfig
import com.hrhabib.androidai.server.JsonObject
import com.hrhabib.androidai.server.JsonParser
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL

/** Fake engine: deterministic tokens, no native code needed. */
private class FakeEngine : InferenceEngine {
    var loaded = true
    override val isLoaded: Boolean get() = loaded
    override val loadedModelName: String? = "qwen2.5-1.5b-instruct-q4_k_m.gguf"
    override val nativeAvailable: Boolean = true
    override fun load(modelPath: String, contextSize: Int, threads: Int) {
        loaded = true
    }

    override fun unload() {
        loaded = false
    }

    override fun generate(
        messages: List<ChatMessage>,
        params: GenerationParams,
        onToken: (String) -> Unit,
    ): String {
        val pieces = listOf("Hello", ", ", "world", "!")
        pieces.forEach(onToken)
        return pieces.joinToString("")
    }

    override fun generateRaw(
        prompt: String,
        params: GenerationParams,
        onToken: (String) -> Unit,
    ): String {
        onToken("raw")
        onToken(" answer")
        return "raw answer"
    }
}

class AiGatewayServerTest {

    private val engine = FakeEngine()
    private lateinit var server: AiGatewayServer
    private var port: Int = 0

    @Before
    fun setUp() {
        engine.loaded = true
        server = AiGatewayServer(
            engine = engine,
            config = GatewayConfig(port = 0, apiKey = "secret123"),
            deviceProvider = {
                DeviceProfile(8L * 1024 * 1024 * 1024, 8, "arm64-v8a", "15 (API 35)", "Test Phone")
            },
            modelNameProvider = { engine.loadedModelName },
        )
        server.start()
        port = server.actualPort
        assertTrue(port > 0)
    }

    @After
    fun tearDown() {
        server.stop()
    }

    private fun http(
        method: String,
        path: String,
        body: String? = null,
        auth: String? = null,
    ): Pair<Int, String> {
        val connection = URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection
        connection.requestMethod = method
        connection.connectTimeout = 10_000
        connection.readTimeout = 10_000
        if (auth != null) connection.setRequestProperty("Authorization", "Bearer $auth")
        if (body != null) {
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        val code = connection.responseCode
        val stream = if (code >= 400) connection.errorStream else connection.inputStream
        val text = stream?.readBytes()?.toString(Charsets.UTF_8) ?: ""
        connection.disconnect()
        return code to text
    }

    @Test
    fun healthIsOpenAndReportsState() {
        val (code, body) = http("GET", "/health")
        assertEquals(200, code)
        assertTrue(body.contains("\"status\":\"ok\""))
        assertTrue(body.contains("\"model_loaded\":true"))
    }

    @Test
    fun modelsRequiresApiKey() {
        assertEquals(401, http("GET", "/v1/models").first)
        val (code, body) = http("GET", "/v1/models", auth = "secret123")
        assertEquals(200, code)
        assertTrue(body.contains("qwen2.5-1.5b"))
    }

    @Test
    fun deviceEndpointRecommendsFor8GbPhone() {
        val (code, body) = http("GET", "/v1/device", auth = "secret123")
        assertEquals(200, code)
        assertTrue(body.contains("qwen2.5-3b"))
        assertTrue(body.contains("\"threads\":7"))
    }

    @Test
    fun playgroundHomePageServed() {
        val (code, body) = http("GET", "/")
        assertEquals(200, code)
        assertTrue(body.contains("AndroidAi"))
    }

    @Test
    fun chatCompletionNonStreaming() {
        val (code, body) = http(
            "POST",
            "/v1/chat/completions",
            body = """{"model":"x","messages":[{"role":"user","content":"Hi"}],"max_tokens":64}""",
            auth = "secret123",
        )
        assertEquals(200, code)
        val json = JsonParser.parse(body) as JsonObject
        assertEquals("chat.completion", json.string("object"))
        val choice = json.array("choices")!![0] as JsonObject
        val message = choice["message"] as JsonObject
        assertEquals("Hello, world!", message.string("content"))
    }

    @Test
    fun chatCompletionStreamingUsesSse() {
        val (code, body) = http(
            "POST",
            "/v1/chat/completions",
            body = """{"messages":[{"role":"user","content":"Hi"}],"stream":true}""",
            auth = "secret123",
        )
        assertEquals(200, code)
        assertTrue(body.contains("data:"))
        assertTrue(body.contains("chat.completion.chunk"))
        assertTrue(body.contains("[DONE]"))
        assertTrue(body.contains("Hello"))
    }

    @Test
    fun chatRejectsBadRequests() {
        assertEquals(
            400,
            http("POST", "/v1/chat/completions", body = "{not json", auth = "secret123").first,
        )
        assertEquals(
            400,
            http("POST", "/v1/chat/completions", body = """{"messages":[]}""", auth = "secret123").first,
        )
    }

    @Test
    fun chatContentAsPartsIsAccepted() {
        val (code, _) = http(
            "POST",
            "/v1/chat/completions",
            body = """{"messages":[{"role":"user","content":[{"type":"text","text":"Hi parts"}]}]}""",
            auth = "secret123",
        )
        assertEquals(200, code)
    }

    @Test
    fun completionsEndpointWorks() {
        val (code, body) = http(
            "POST",
            "/v1/completions",
            body = """{"prompt":"Say hi","max_tokens":16}""",
            auth = "secret123",
        )
        assertEquals(200, code)
        assertTrue(body.contains("raw answer"))
        assertTrue(body.contains("text_completion"))
    }

    @Test
    fun noModelLoadedGives503() {
        engine.loaded = false
        val (code, body) = http(
            "POST",
            "/v1/chat/completions",
            body = """{"messages":[{"role":"user","content":"Hi"}]}""",
            auth = "secret123",
        )
        assertEquals(503, code)
        assertTrue(body.contains("model_not_loaded"))
    }

    @Test
    fun unknownPathGives404() {
        assertEquals(404, http("GET", "/nope").first)
        assertEquals(404, http("GET", "/v1/nope", auth = "secret123").first)
    }
}
