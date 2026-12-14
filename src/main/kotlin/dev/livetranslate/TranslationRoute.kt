package dev.livetranslate

/**
 * Decides which stage produces the output language.
 * Whisper can translate into English by itself; every other pair (e.g. ru → pt) is
 * translated directly by the LLM, without an English pivot.
 */
internal class TranslationRoute(source: String, target: String, speechCanTranslateToEnglish: Boolean = true) {
    /** Ask the speech engine for English directly (Whisper's translate task). */
    val speechToEnglish = speechCanTranslateToEnglish && target == "en" && source != "en"
    /** Language of the recognized text. */
    val textLanguage = if (speechToEnglish) "en" else source
    val needsTranslation = textLanguage == Languages.AUTO || textLanguage != target
}
