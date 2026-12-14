package dev.livetranslate

import com.fasterxml.jackson.databind.JsonNode
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID

/**
 * Minimal client for OpenAI-compatible HTTP APIs (chat completions and audio transcriptions).
 * Works with Ollama, LM Studio, llama.cpp server, OpenRouter, OpenAI, Groq, DeepSeek,
 * Gemini's OpenAI endpoint, speaches/faster-whisper-server, etc.
 */
internal class OpenAiApi(
    baseUrl: String,
    private val apiKey: String,
    private val timeoutSeconds: Int,
    private val extraHeaders: Map<String, String> = emptyMap()
) : AutoCloseable {
    private val base = baseUrl.trim().trimEnd('/')
    private val http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(timeoutSeconds.toLong().coerceIn(1, 60)))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build()

    init {
        require(base.startsWith("http://") || base.startsWith("https://")) { "baseUrl must start with http:// or https://" }
    }

    /** Host only, for "your text goes to X" notices (never includes keys or paths). */
    val host: String = runCatching { URI.create(base).host }.getOrNull() ?: base

    val isLocal: Boolean = host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "[::1]"

    fun chat(model: String, system: String?, user: String, temperature: Double, maxTokens: Int): String {
        val body = Json.mapper.createObjectNode().apply {
            put("model", model)
            put("temperature", temperature)
            put("max_tokens", maxTokens)
            put("stream", false)
            putArray("messages").apply {
                if (!system.isNullOrBlank()) addObject().put("role", "system").put("content", system)
                addObject().put("role", "user").put("content", user)
            }
        }
        val req = request("/chat/completions")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(Json.mapper.writeValueAsString(body)))
            .build()
        val json = send(req)
        val content = json.path("choices").path(0).path("message").path("content")
        check(content.isTextual) { "unexpected response: no choices[0].message.content" }
        return content.asText()
    }

    /** `/audio/transcriptions`, or `/audio/translations` (to English) when [toEnglish]. */
    fun transcribe(wav: ByteArray, model: String, language: String?, toEnglish: Boolean): String {
        val boundary = "----livetranslate-" + UUID.randomUUID()
        val out = ByteArrayOutputStream(wav.size + 1024)
        fun field(name: String, value: String) {
            out.write("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".toByteArray())
        }
        field("model", model)
        field("response_format", "json")
        field("temperature", "0")
        if (!toEnglish && !language.isNullOrBlank() && language != Languages.AUTO) field("language", language)
        out.write("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"speech.wav\"\r\nContent-Type: audio/wav\r\n\r\n".toByteArray())
        out.write(wav)
        out.write("\r\n--$boundary--\r\n".toByteArray())
        val req = request(if (toEnglish) "/audio/translations" else "/audio/transcriptions")
            .header("Content-Type", "multipart/form-data; boundary=$boundary")
            .POST(HttpRequest.BodyPublishers.ofByteArray(out.toByteArray()))
            .build()
        val json = send(req)
        val text = json.path("text")
        check(text.isTextual) { "unexpected response: no text" }
        return text.asText()
    }

    private fun request(path: String): HttpRequest.Builder {
        val b = HttpRequest.newBuilder(URI.create(base + path))
            .timeout(Duration.ofSeconds(timeoutSeconds.toLong().coerceAtLeast(1)))
            .header("User-Agent", "LiveTranslate/${BuildInfo.VERSION}")
        if (apiKey.isNotBlank()) b.header("Authorization", "Bearer $apiKey")
        for ((k, v) in extraHeaders) b.header(k, v)
        return b
    }

    private fun send(req: HttpRequest): JsonNode {
        val response = http.send(req, HttpResponse.BodyHandlers.ofString())
        if (response.statusCode() !in 200..299) {
            // Error bodies can be long or echo input; keep only a short, single-line hint.
            val hint = runCatching { Json.mapper.readTree(response.body()).path("error").let { e -> e.path("message").asText(e.asText()) } }
                .getOrNull().orEmpty().lineSequence().firstOrNull().orEmpty().take(160)
            error("HTTP ${response.statusCode()}${if (hint.isNotBlank()) ": $hint" else ""}")
        }
        return Json.mapper.readTree(response.body())
    }

    override fun close() {
        runCatching { http.shutdownNow() }
    }
}

/** Speech-to-text through an OpenAI-compatible audio API (cloud or a local server). */
internal class RemoteSpeechEngine(private val cfg: SpeechApiConfig) : SpeechEngine {
    private val api = OpenAiApi(cfg.baseUrl, resolveApiKey(cfg.apiKey, cfg.apiKeyEnv), cfg.timeoutSeconds, cfg.extraHeaders)
    override val label = "${cfg.model} @ ${api.host}"
    override val canTranslateToEnglish = true
    val host get() = api.host
    val isLocal get() = api.isLocal

    override fun transcribe(audio: FloatArray, language: String, toEnglish: Boolean, options: SpeechOptions): SpeechResult? {
        val pcm = ShortArray(audio.size) { (audio[it] * 32767f).toInt().coerceIn(-32768, 32767).toShort() }
        val text = api.transcribe(AudioUtil.wav(pcm), cfg.model, language, toEnglish).trim()
        return text.ifEmpty { null }?.let { SpeechResult(it, if (toEnglish) "en" else language) }
    }

    override fun close() = api.close()
}
