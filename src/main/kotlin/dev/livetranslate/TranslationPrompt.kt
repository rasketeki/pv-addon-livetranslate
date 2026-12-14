package dev.livetranslate

/** Builds LLM prompts from the configurable templates and validates what comes back. */
internal object TranslationPrompt {
    private val placeholder = Regex("\\{(source|source_code|target|target_code|context|text|prompt)}")
    private val thinking = Regex("(?s)<think>.*?</think>")

    /** Single pass, so text spoken by a player can never expand into another placeholder. */
    fun fill(template: String, values: Map<String, String>): String =
        placeholder.replace(template) { m -> values[m.groupValues[1]] ?: m.value }

    /** Removes chat-format tokens a player could use to break out of the user turn. */
    fun sanitize(text: String, reserved: Collection<String>): String {
        var out = text
        // Repeat until stable: "<start_<end_of_turn>of_turn>" must not reassemble.
        while (true) {
            val next = reserved.fold(out) { acc, token -> if (token.isEmpty()) acc else acc.replace(token, "") }
            if (next == out) return out.trim()
            out = next
        }
    }

    private fun languageValues(source: String, target: String) = mapOf(
        "source" to Languages.promptName(source),
        "source_code" to Languages.promptCode(source),
        "target" to Languages.promptName(target),
        "target_code" to Languages.promptCode(target)
    )

    fun instruction(template: String, text: String, source: String, target: String, context: String = ""): String =
        fill(template, languageValues(source, target) + mapOf("context" to context, "text" to text))

    /**
     * Glossary entries for the "source-target" pair whose stems start a word in [text].
     * Longest stems win, so "незерит" does not also pull in "незер".
     */
    fun glossaryTerms(glossary: Map<String, Map<String, String>>, text: String, source: String, target: String): List<Pair<String, String>> {
        val terms = glossary["$source-$target"] ?: return emptyList()
        val lower = text.lowercase()
        val covered = BooleanArray(lower.length)
        val found = mutableListOf<Pair<String, String>>()
        for ((stem, translation) in terms.entries.sortedByDescending { it.key.length }) {
            val key = stem.trim().lowercase()
            if (key.isEmpty()) continue
            var hit = false
            var from = 0
            while (true) {
                val at = lower.indexOf(key, from).takeIf { it >= 0 } ?: break
                from = at + 1
                if ((at > 0 && lower[at - 1].isLetter()) || covered[at]) continue
                for (i in at until at + key.length) covered[i] = true
                hit = true
            }
            if (hit) found += stem.trim() to translation
        }
        return found
    }

    /** The {context} block: configured context line plus the glossary terms in this sentence. */
    fun context(cfg: TranslationConfig, text: String, source: String, target: String): String {
        val lines = mutableListOf<String>()
        fill(cfg.context, languageValues(source, target)).trim().takeIf { it.isNotEmpty() }?.let { lines += it }
        val terms = glossaryTerms(cfg.glossary, text, source, target)
        if (terms.isNotEmpty()) lines += "Translate these terms as given: " + terms.joinToString("; ") { (from, to) -> "$from = $to" } + "."
        return if (lines.isEmpty()) "" else lines.joinToString("\n", postfix = "\n")
    }

    /** Full raw prompt for the embedded model: sanitized text → instruction → chat template. */
    fun embedded(cfg: TranslationConfig, text: String, source: String, target: String): String {
        val safe = sanitize(text, cfg.embedded.reservedTokens)
        val prompt = instruction(cfg.instruction, safe, source, target, context(cfg, safe, source, target))
        return fill(cfg.embedded.chatTemplate, mapOf("prompt" to prompt))
    }

    /** User message (and optional system message) for chat APIs. */
    fun chat(cfg: TranslationConfig, text: String, source: String, target: String): Pair<String?, String> {
        val safe = sanitize(text, cfg.embedded.reservedTokens)
        val context = context(cfg, safe, source, target)
        val system = instruction(cfg.api.systemPrompt, safe, source, target, context).ifBlank { null }
        return system to instruction(cfg.instruction, safe, source, target, context)
    }

    /**
     * Strips reasoning blocks and wrapping quotes, cuts at stop strings, and rejects runaway
     * or broken outputs (empty, far longer than the input, leaked chat tokens).
     */
    fun clean(raw: String, input: String, stops: Collection<String>, maxRatio: Int): String {
        var out = thinking.replace(raw, "")
        for (s in stops) if (s.isNotEmpty()) out.indexOf(s).takeIf { it >= 0 }?.let { out = out.substring(0, it) }
        out = out.trim()
        val quotes = listOf("\"" to "\"", "«" to "»", "“" to "”", "'" to "'")
        for ((open, close) in quotes) {
            if (out.length >= 2 && out.startsWith(open) && out.endsWith(close) && !input.trim().startsWith(open)) {
                out = out.substring(open.length, out.length - close.length).trim()
            }
        }
        check(out.isNotBlank()) { "empty translation" }
        check(out.length <= input.length * maxRatio.coerceAtLeast(1) + 100) { "translation far longer than the input" }
        check(stops.none { it.isNotEmpty() && out.contains(it) }) { "translation contains chat tokens" }
        return out
    }
}
