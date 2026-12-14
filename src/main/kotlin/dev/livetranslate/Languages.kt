package dev.livetranslate

/**
 * Languages offered in the menu. `code` is the ISO 639-1 code understood by Whisper/GigaAM;
 * `promptName`/`promptCode` describe the language to the LLM (e.g. "Brazilian Portuguese", "pt-BR").
 */
object Languages {

    const val AUTO = "auto"

    data class Language(val code: String, val label: String, val promptName: String, val promptCode: String = code)

    // Order matters: it's the dropdown order and the stored index. Only append new languages.
    val LIST: List<Language> = listOf(
        Language("en", "English", "English"),
        Language("pt", "Português (Brasil)", "Brazilian Portuguese", "pt-BR"),
        Language("es", "Español", "Spanish"),
        Language("fr", "Français", "French"),
        Language("de", "Deutsch", "German"),
        Language("it", "Italiano", "Italian"),
        Language("ru", "Русский", "Russian"),
        Language("nl", "Nederlands", "Dutch"),
        Language("pl", "Polski", "Polish"),
        Language("tr", "Türkçe", "Turkish"),
        Language("uk", "Українська", "Ukrainian"),
        Language("ja", "日本語", "Japanese"),
        Language("zh", "中文", "Chinese", "zh-CN"),
        Language("ko", "한국어", "Korean"),
        Language("ar", "العربية", "Arabic")
    )

    fun find(code: String): Language? = LIST.firstOrNull { it.code == code }

    /** Input dropdown labels: "Auto-detect" first, then every language. */
    fun inputLabels(autoLabel: String = "Auto-detect"): List<String> = listOf(autoLabel) + LIST.map { it.label }

    /** Input dropdown index of [code] (0 = auto-detect). */
    fun inputIndex(code: String): Int = LIST.indexOfFirst { it.code == code } + 1

    /** Output dropdown labels: just the languages. */
    fun outputLabels(): List<String> = LIST.map { it.label }

    /** Input index -> code. Index 0 is auto. */
    fun inputCode(index: Int): String =
        if (index <= 0) AUTO else LIST.getOrNull(index - 1)?.code ?: AUTO

    /** Output index -> code (falls back to the first language). */
    fun outputCode(index: Int): String = (LIST.getOrNull(index) ?: LIST.first()).code

    /** Output dropdown index of [code] (falls back to the first language). */
    fun outputIndex(code: String): Int = LIST.indexOfFirst { it.code == code }.coerceAtLeast(0)

    /** Name used inside LLM prompts. */
    fun promptName(code: String): String = when (code) {
        AUTO -> "the source language"
        else -> find(code)?.promptName ?: code
    }

    /** Code used inside LLM prompts (regional variant where it matters, e.g. pt-BR). */
    fun promptCode(code: String): String = find(code)?.promptCode ?: code

    /** Short tag shown in chat, e.g. "RU". */
    fun tag(code: String): String = if (code == AUTO) "?" else code.uppercase()
}
