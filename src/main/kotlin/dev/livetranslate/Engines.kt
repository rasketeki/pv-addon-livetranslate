package dev.livetranslate

import net.fabricmc.loader.api.FabricLoader
import java.io.File

/**
 * Turns engine specs into loaded engines: resolves model files (explicit path → existing
 * file → catalog download) and applies the config. Runs on the engines' loader threads.
 */
internal class Engines(
    private val config: () -> LiveTranslateConfig,
    private val catalog: () -> Catalog,
    private val sink: NoticeSink
) {
    fun store(): ModelStore = config().let { ModelStore(ModelStore.defaultDirectory(it.modelsDir), it.download) }

    fun speech(spec: SttClient.Spec): SpeechEngine = when (spec.kind) {
        SttClient.Spec.Kind.GIGAAM -> {
            val entry = catalog().speech[spec.model] ?: error("unknown speech model '${spec.model}'")
            val store = store()
            val model = store.ensure(entry.file("model"), sink)
            val vocab = store.ensure(entry.file("vocab"), sink)
            GigaamEngine(model, vocab, autoThreads(spec.threads), "GigaAM")
        }
        SttClient.Spec.Kind.WHISPER -> WhisperEngine(whisperModel(spec.model), spec.model) { config().speech.whisper }
        SttClient.Spec.Kind.API -> RemoteSpeechEngine(config().speech.api).also { warnIfRemote(it.isLocal, it.host) }
    }

    fun translation(spec: MtClient.Spec): MtClient.Engine = when (spec.kind) {
        MtClient.Spec.Kind.EMBEDDED -> {
            val cfg = config()
            val e = cfg.translation.embedded
            val file = explicitFile(e.modelPath) ?: run {
                val entry = catalog().translation[e.model] ?: error("unknown translation model '${e.model}'")
                store().ensure(entry.file("model"), sink)
            }
            val gpu = LlamaNatives.prepare(spec.gpu, catalog(), store(), sink)
            EmbeddedLlmEngine(file, if (e.modelPath.isNotBlank()) file.nameWithoutExtension else e.model, if (gpu) e.gpuLayers else 0) { config().translation }
        }
        MtClient.Spec.Kind.API -> RemoteLlmEngine { config().translation }.also { warnIfRemote(it.isLocal, it.host) }
    }

    private fun warnIfRemote(local: Boolean, host: String) {
        if (!local) sink.notice(Notice.info("livetranslate.status.remote_notice", host))
    }

    private fun explicitFile(path: String): File? {
        if (path.isBlank()) return null
        val f = File(path)
        require(f.isFile) { "file not found: $path" }
        return f
    }

    /**
     * Whisper model: config path → `-Dlivetranslate.whisper.model.path` → catalog file already on
     * disk → full-precision file from older versions → download from the catalog.
     */
    private fun whisperModel(selected: String): File {
        val cfg = config()
        explicitFile(cfg.speech.whisper.modelPath)?.let { return it }
        System.getProperty("livetranslate.whisper.model.path")?.let { p -> File(p).takeIf { it.isFile }?.let { return it } }
        val name = (System.getProperty("livetranslate.whisper.model") ?: selected).lowercase()
        val entry = catalog().whisper[name]
        val store = store()
        if (entry != null && store.isReady(entry.file("model"))) return store.fileFor(entry.file("model"))
        val catalogName = entry?.files?.get("model")?.name
        val legacyName = "ggml-$name.bin" // full-precision files downloaded by older versions
        val extraDir = (System.getProperty("livetranslate.whisper.dir") ?: System.getenv("LIVETRANSLATE_WHISPER_DIR"))
            ?.takeIf { it.isNotBlank() }?.let(::File)
        val gameDir = runCatching { FabricLoader.getInstance().gameDir.resolve("livetranslate").toFile() }.getOrNull()
        val candidates = buildList {
            extraDir?.let { d -> catalogName?.let { add(File(d, it)) }; add(File(d, legacyName)) }
            add(File(store.root, legacyName)) // the catalog file there was already checked (and failed) above
            gameDir?.let { d -> catalogName?.let { add(File(d, it)) }; add(File(d, legacyName)) }
        }
        candidates.firstOrNull { it.isFile && it.length() > 1_000_000 }?.let { return it }
        entry ?: error("unknown Whisper model '$name' (not in the catalog and no file found)")
        return store.ensure(entry.file("model"), sink)
    }
}
