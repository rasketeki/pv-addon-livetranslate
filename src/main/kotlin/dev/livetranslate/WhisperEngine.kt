package dev.livetranslate

import io.github.givimad.whisperjni.WhisperContext
import io.github.givimad.whisperjni.WhisperFullParams
import io.github.givimad.whisperjni.WhisperJNI
import io.github.givimad.whisperjni.WhisperSamplingStrategy
import java.io.File

/** Multilingual offline recognition with whisper.cpp (whisper-jni, CPU natives inside the jar). */
internal class WhisperEngine(
    model: File,
    private val modelName: String,
    private val settings: () -> WhisperConfig
) : SpeechEngine {
    override val label = "Whisper $modelName"
    override val canTranslateToEnglish = true

    private val whisper: WhisperJNI
    private val ctx: WhisperContext

    init {
        WhisperJNI.loadLibrary()
        whisper = WhisperJNI()
        ctx = whisper.init(model.toPath())
    }

    override fun transcribe(audio: FloatArray, language: String, toEnglish: Boolean, options: SpeechOptions): SpeechResult? {
        val cfg = settings()
        val minSamples = AudioUtil.MODEL_RATE * cfg.minAudioMs.coerceAtLeast(0) / 1000
        val samples = if (audio.size < minSamples) audio.copyOf(minSamples) else audio
        val large = modelName.startsWith("small") || modelName.startsWith("medium") || modelName.startsWith("large")
        // Greedy is plenty for tiny and noticeably faster; beam search wins on the larger models.
        val greedy = options.greedy ?: modelName.startsWith("tiny")
        // BEAN_SEARCH is whisper-jni's (misspelled) name for beam search.
        val params = WhisperFullParams(if (greedy) WhisperSamplingStrategy.GREEDY else WhisperSamplingStrategy.BEAN_SEARCH).apply {
            this.language = if (language.isBlank() || language == Languages.AUTO) "auto" else language
            translate = toEnglish
            noContext = true              // never carry text over between speakers/chunks
            printProgress = false
            printRealtime = false
            printTimestamps = false
            printSpecial = false
            suppressBlank = true
            suppressNonSpeechTokens = true // no "(music)" style artifacts in chat
            noSpeechThold = cfg.noSpeechThreshold
            // A vocabulary hint helps with game terms, but with auto-detect it would bias the
            // detected language towards the prompt's language, so it is only used with a fixed one.
            initialPrompt = promptFor(language, cfg)
            if (!greedy) beamSearchBeamSize = (if (large) cfg.beamSizeLargeModels else cfg.beamSize).coerceAtLeast(1)
            nThreads = options.threads.coerceAtLeast(1)
        }
        if (whisper.full(ctx, params, samples, samples.size) != 0) return null
        val n = whisper.fullNSegments(ctx)
        if (n <= 0) return null
        val text = buildString { for (i in 0 until n) append(whisper.fullGetSegmentText(ctx, i)) }.trim()
        if (text.isEmpty()) return null
        return SpeechResult(text, if (toEnglish) "en" else language)
    }

    override fun close() {
        runCatching { whisper.free(ctx) }
    }

    companion object {
        fun promptFor(language: String, cfg: WhisperConfig): String? =
            if (!cfg.useInitialPrompt || language == Languages.AUTO) null else cfg.initialPrompts[language]?.ifBlank { null }
    }
}
