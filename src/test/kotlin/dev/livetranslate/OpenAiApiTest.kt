package dev.livetranslate

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import kotlin.test.*

class OpenAiApiTest {
    private fun server(handler: (path: String, auth: String?, body: ByteArray) -> Pair<Int, String>): HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                val (status, body) = handler(exchange.requestURI.path, exchange.requestHeaders.getFirst("Authorization"), exchange.requestBody.readAllBytes())
                val bytes = body.toByteArray()
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }

    @Test
    fun `LLM API translates with the configured model, key and prompt`() {
        var request: String? = null
        val srv = server { path, auth, body ->
            assertEquals("/v1/chat/completions", path)
            assertEquals("Bearer sk-test", auth)
            request = body.decodeToString()
            200 to """{"choices":[{"message":{"role":"assistant","content":"Tem um creeper atrás de você!"}}]}"""
        }
        try {
            val cfg = TranslationConfig().apply {
                api.baseUrl = "http://127.0.0.1:${srv.address.port}/v1/"
                api.model = "translategemma:4b"
                api.apiKey = "sk-test"
            }
            RemoteLlmEngine { cfg }.use { engine ->
                assertTrue(engine.isLocal)
                assertEquals("Tem um creeper atrás de você!", engine.translate("Сзади тебя крипер!", "ru", "pt"))
            }
            val json = Json.mapper.readTree(request)
            assertEquals("translategemma:4b", json["model"].asText())
            val messages = json["messages"]
            assertEquals(1, messages.size(), "no system message by default")
            assertTrue(messages[0]["content"].asText().endsWith("\n\n\nСзади тебя крипер!"))
        } finally { srv.stop(0) }
    }

    @Test
    fun `API errors carry a short reason`() {
        val srv = server { _, _, _ -> 401 to """{"error":{"message":"Invalid API key\nmore details"}}""" }
        try {
            OpenAiApi("http://127.0.0.1:${srv.address.port}/v1", "", 5).use { api ->
                val e = assertFailsWith<IllegalStateException> { api.chat("m", null, "x", 0.0, 10) }
                assertEquals("HTTP 401: Invalid API key", e.message)
            }
        } finally { srv.stop(0) }
    }

    @Test
    fun `speech API receives a WAV with the language`() {
        var body = ""
        val srv = server { path, _, b ->
            assertEquals("/v1/audio/transcriptions", path)
            body = String(b, Charsets.ISO_8859_1)
            200 to """{"text":" Привет "}"""
        }
        try {
            val cfg = SpeechApiConfig().apply { baseUrl = "http://127.0.0.1:${srv.address.port}/v1"; model = "whisper-large-v3-turbo"; apiKeyEnv = "" }
            RemoteSpeechEngine(cfg).use { engine ->
                val result = engine.transcribe(FloatArray(1600), "ru", false, SpeechOptions(1, null))
                assertEquals(SpeechResult("Привет", "ru"), result)
            }
            assertContains(body, "name=\"model\"\r\n\r\nwhisper-large-v3-turbo")
            assertContains(body, "name=\"language\"\r\n\r\nru")
            assertContains(body, "RIFF")
        } finally { srv.stop(0) }
    }

    @Test
    fun `only http endpoints are accepted`() {
        assertFailsWith<IllegalArgumentException> { OpenAiApi("file:///etc/passwd", "", 5) }
    }
}
