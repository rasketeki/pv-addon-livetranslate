package dev.livetranslate

import net.ladenthin.llama.LlamaModel
import net.ladenthin.llama.parameters.InferenceParameters
import net.ladenthin.llama.parameters.ModelParameters
import java.io.File
import java.util.concurrent.TimeUnit

/** Default thread count: leave half of the CPU to Minecraft. */
internal fun autoThreads(configured: Int = 0, max: Int = 8): Int =
    if (configured > 0) configured else (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, max)

/** LLM running inside the Minecraft process (llama.cpp), on the GPU when the Vulkan/Metal native is active. */
internal class EmbeddedLlmEngine(
    file: File,
    private val name: String,
    gpuLayers: Int,
    private val cfg: () -> TranslationConfig
) : MtClient.Engine {
    private val settings = cfg().embedded
    override val label = "$name (${if (gpuLayers > 0) "GPU" else "CPU"})"

    private val model = LlamaModel(
        ModelParameters().setModel(file.absolutePath)
            .setCtxSize(settings.contextSize).setBatchSize(settings.batchSize).setUbatchSize(settings.microBatchSize)
            .setParallel(1).setThreads(autoThreads(settings.threads))
            // Completion uses our explicit prompt; avoid parsing the model's own structured
            // chat template during server init.
            .setChatTemplate("chatml").setGpuLayers(gpuLayers.coerceAtLeast(0)).setOffline(true).disableLog()
    )

    override fun translate(text: String, source: String, target: String): String {
        val tc = cfg()
        val e = tc.embedded
        val prompt = TranslationPrompt.embedded(tc, text, source, target)
        val budget = e.contextSize - e.maxTokens - 16
        require(model.encode(prompt).size <= budget) { "sentence too long for the translator context" }
        val params = InferenceParameters(prompt).withTemperature(e.temperature).withNPredict(e.maxTokens)
            .withStopStrings(*e.stop.toTypedArray()).withCachePrompt(true)
        val output = StringBuilder()
        var tokens = 0
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(e.timeoutSeconds.toLong().coerceAtLeast(1))
        model.generate(params).use { generation ->
            for (piece in generation) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                check(System.nanoTime() < deadline) { "translation timed out" }
                output.append(piece.text)
                tokens++
            }
        }
        check(tokens < e.maxTokens) { "translation cut off at the token limit" }
        return output.toString()
    }

    /** The first generation on Vulkan compiles shaders (~10 s); do it while loading. */
    override fun warmUp() {
        translate("Привет!", "ru", "en")
    }

    override fun close() = model.close()
}

/** LLM behind an OpenAI-compatible chat API (Ollama, LM Studio, OpenRouter, OpenAI, …). */
internal class RemoteLlmEngine(private val cfg: () -> TranslationConfig) : MtClient.Engine {
    private val settings = cfg().api
    private val api = OpenAiApi(settings.baseUrl, resolveApiKey(settings.apiKey, settings.apiKeyEnv), settings.timeoutSeconds, settings.extraHeaders)
    override val label = "${settings.model} @ ${api.host}"
    val host get() = api.host
    val isLocal get() = api.isLocal

    override fun translate(text: String, source: String, target: String): String {
        val tc = cfg()
        val (system, user) = TranslationPrompt.chat(tc, text, source, target)
        return api.chat(tc.api.model, system, user, tc.api.temperature, tc.api.maxTokens)
    }

    override fun close() = api.close()
}
