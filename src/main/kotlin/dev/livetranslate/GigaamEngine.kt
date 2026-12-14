package dev.livetranslate

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * GigaAM (Sber, MIT) on ONNX Runtime: the most accurate open speech recognizer for Russian
 * (roughly half of Whisper large-v3's word error rate). The E2E head outputs punctuation,
 * capitalization and normalized numbers. CTC decoding is non-autoregressive, so it is fast
 * on CPU and does not "hallucinate" text on silence like Whisper.
 */
internal class GigaamEngine(model: File, vocab: File, threads: Int, override val label: String = "GigaAM") : SpeechEngine {
    override val canTranslateToEnglish = false

    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    private val tokens: Array<String>
    private val blank: Int
    private val featuresInput: String
    private val lengthsInput: String
    private val logProbsOutput: String
    private val lengthsOutput: String?
    private val mel = LogMelSpectrogram()
    private val subsampling = 4

    init {
        val entries = vocab.readLines(Charsets.UTF_8).filter { it.isNotBlank() }.map { line ->
            val cut = line.lastIndexOf(' ')
            require(cut > 0) { "bad vocabulary line: $line" }
            line.substring(cut + 1).trim().toInt() to line.substring(0, cut)
        }
        tokens = Array(entries.maxOf { it.first } + 1) { "" }
        for ((id, token) in entries) tokens[id] = token.replace('▁', ' ')
        blank = entries.firstOrNull { it.second == "<blk>" }?.first ?: (tokens.size - 1)

        val options = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(threads.coerceAtLeast(1))
            setInterOpNumThreads(1)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }
        session = env.createSession(model.absolutePath, options)
        val inputs = session.inputNames.toList()
        val outputs = session.outputNames.toList()
        featuresInput = inputs.firstOrNull { it == "features" } ?: inputs[0]
        lengthsInput = inputs.firstOrNull { it == "feature_lengths" } ?: inputs[1]
        // GigaAM v4 exports carry both heads; prefer the E2E one (punctuation) when the vocabulary matches it.
        val candidates = listOf("e2e_log_probs", "log_probs", "raw_log_probs").filter { it in outputs }.ifEmpty { listOf(outputs[0]) }
        logProbsOutput = candidates.firstOrNull { classes(it) == tokens.size.toLong() } ?: error(
            "vocabulary (${tokens.size} tokens) does not match model outputs ${candidates.map { "$it=${classes(it)}" }}"
        )
        lengthsOutput = "encoded_lengths".takeIf { it in outputs }
    }

    private fun classes(output: String): Long =
        (session.outputInfo[output]?.info as? TensorInfo)?.shape?.lastOrNull() ?: -1

    override fun transcribe(audio: FloatArray, language: String, toEnglish: Boolean, options: SpeechOptions): SpeechResult? {
        val frames = mel.frameCount(audio.size)
        if (frames < subsampling * 2) return null
        val features = mel.compute(audio)
        OnnxTensor.createTensor(env, FloatBuffer.wrap(features), longArrayOf(1, mel.nMels.toLong(), frames.toLong())).use { f ->
            OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(frames.toLong())), longArrayOf(1)).use { l ->
                val wanted = setOfNotNull(logProbsOutput, lengthsOutput)
                session.run(mapOf(featuresInput to f, lengthsInput to l), wanted).use { result ->
                    val logProbs = result.get(logProbsOutput).get() as OnnxTensor
                    val shape = logProbs.info.shape // [1, T, V]
                    val steps = shape[1].toInt()
                    val vocab = shape[2].toInt()
                    val valid = lengthsOutput?.let { name ->
                        (result.get(name).get() as OnnxTensor).longBuffer.get(0).toInt()
                    } ?: ((frames - 1) / subsampling + 1)
                    val text = decode(logProbs.floatBuffer, steps.coerceAtMost(valid), vocab)
                    val lang = if (language == Languages.AUTO) "ru" else language
                    return text.ifBlank { null }?.let { SpeechResult(it, lang) }
                }
            }
        }
    }

    /** Greedy CTC: best token per step, merge repeats, drop blanks. */
    private fun decode(buffer: FloatBuffer, steps: Int, vocab: Int): String {
        val sb = StringBuilder()
        var previous = -1
        for (t in 0 until steps) {
            var best = 0
            var bestScore = Float.NEGATIVE_INFINITY
            val base = t * vocab
            for (v in 0 until vocab) {
                val s = buffer.get(base + v)
                if (s > bestScore) {
                    bestScore = s
                    best = v
                }
            }
            if (best != blank && best != previous && best < tokens.size) sb.append(tokens[best])
            previous = best
        }
        return sb.toString().replace(Regex(" {2,}"), " ").trim()
    }

    override fun close() {
        runCatching { session.close() }
    }
}
