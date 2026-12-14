package dev.livetranslate

/** One speech-to-text backend. Implementations are used from a single worker thread. */
internal interface SpeechEngine : AutoCloseable {
    /** Human-readable name shown in status messages. */
    val label: String

    /** Whether [transcribe] can output English for any input (Whisper's translate task). */
    val canTranslateToEnglish: Boolean

    /**
     * @param audio 16 kHz mono samples in [-1, 1]
     * @param language ISO code or [Languages.AUTO]
     * @return recognized text (null = nothing recognized)
     */
    fun transcribe(audio: FloatArray, language: String, toEnglish: Boolean, options: SpeechOptions): SpeechResult?
}

/** Live menu settings that apply per call (no reload needed). */
internal data class SpeechOptions(val threads: Int, val greedy: Boolean?)

/** [language] is the language of [text] when known, else [Languages.AUTO]. */
data class SpeechResult(val text: String, val language: String)

/** Cleans recognizer output: drops known hallucinations and collapses stuck repetitions. */
internal object SpeechFilter {
    private val nonWord = Regex("[\\p{P}\\p{S}\\s]+")

    private fun normalize(s: String) = nonWord.replace(s.lowercase(), " ").trim()

    /**
     * Returns null when the text is only made of [phrases] (Whisper's stock outputs on silence,
     * like "Субтитры сделал DimaTorzok") or of an echo of the initial [prompt].
     */
    fun clean(text: String, phrases: Collection<String>, prompt: String? = null): String? {
        val collapsed = collapseRepeats(text.trim())
        if (collapsed.isEmpty()) return null
        var rest = " ${normalize(collapsed)} "
        val all = if (prompt.isNullOrBlank()) phrases else phrases + prompt
        for (p in all) {
            val n = normalize(p)
            if (n.isNotEmpty()) rest = rest.replace(" $n ", " ").replace(n, " ")
        }
        return if (rest.count { it.isLetterOrDigit() } < 2) null else collapsed
    }

    /** "да да да да да да" → "да да да" (Whisper sometimes loops on one word). */
    fun collapseRepeats(text: String, max: Int = 3): String {
        val words = text.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.size <= max) return text
        val out = ArrayList<String>(words.size)
        var run = 0
        for (i in words.indices) {
            run = if (i > 0 && normalize(words[i]) == normalize(words[i - 1])) run + 1 else 1
            if (run <= max) out.add(words[i])
        }
        return if (out.size == words.size) text else out.joinToString(" ")
    }
}
