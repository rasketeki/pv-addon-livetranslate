package dev.livetranslate

import java.io.File

/**
 * Downloadable models and natives (`livetranslate/catalog.json` in the jar), optionally
 * extended or overridden by the user's own catalog file. Pinned URL, size and SHA-256 per file.
 */
internal class Catalog {
    var speech: MutableMap<String, Entry> = linkedMapOf()
    var whisper: MutableMap<String, Entry> = linkedMapOf()
    var translation: MutableMap<String, Entry> = linkedMapOf()
    var natives: MutableMap<String, Entry> = linkedMapOf()

    class Entry {
        var label: String = ""
        var license: String = ""
        var source: String = ""
        var languages: MutableList<String> = mutableListOf()
        /** For natives: path of the library inside the downloaded jar. */
        var entry: String = ""
        var files: MutableMap<String, FileSpec> = linkedMapOf()

        fun file(role: String): ModelStore.Asset =
            checkNotNull(files[role]) { "catalog entry '$label' has no '$role' file" }.toAsset()
    }

    class FileSpec {
        var name: String = ""
        var url: String = ""
        var size: Long = 0
        var sha256: String = ""

        fun toAsset() = ModelStore.Asset(name, url, size, sha256.lowercase())
    }

    /** Entries of [other] replace or extend ours, section by section. */
    fun merge(other: Catalog): Catalog = also {
        speech.putAll(other.speech)
        whisper.putAll(other.whisper)
        translation.putAll(other.translation)
        natives.putAll(other.natives)
    }

    companion object {
        private const val RESOURCE = "/livetranslate/catalog.json"

        fun builtIn(): Catalog =
            checkNotNull(Catalog::class.java.getResourceAsStream(RESOURCE)) { "missing $RESOURCE" }
                .use { Json.mapper.readValue(it, Catalog::class.java) }

        /** Built-in catalog plus the user's overrides (a broken user file is reported and ignored). */
        fun load(userFile: String, sink: NoticeSink = NoticeSink.NONE): Catalog {
            val catalog = builtIn()
            if (userFile.isBlank()) return catalog
            val f = File(userFile)
            return try {
                catalog.merge(Json.mapper.readValue(f, Catalog::class.java))
            } catch (e: Exception) {
                System.err.println("[LiveTranslate] ignoring catalog file $f: ${e.message}")
                sink.notice(Notice.warning("livetranslate.status.catalog_error", f.name))
                catalog
            }
        }
    }
}
