package dev.livetranslate

import java.nio.file.Files
import kotlin.test.*

class ConfigAndCatalogTest {
    private fun tempDir() = Files.createTempDirectory("livetranslate-config").toFile()

    @Test
    fun `missing config file is created with every default`() {
        val dir = tempDir()
        try {
            val file = dir.resolve("livetranslate.json")
            val cfg = ConfigStore(file).load()
            assertTrue(file.isFile)
            assertEquals("translategemma-4b", cfg.translation.embedded.model)
            assertEquals("http://localhost:11434/v1", cfg.translation.api.baseUrl)
            val text = file.readText()
            for (key in listOf("gigaamModel", "hallucinations", "instruction", "baseUrl", "maxChunkMs", "stallTimeoutSeconds")) assertContains(text, key)
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun `hand-edited file keeps edits, gains new options and accepts comments`() {
        val dir = tempDir()
        try {
            val file = dir.resolve("livetranslate.json")
            file.writeText(
                """
                // my settings
                { "translation": { "api": { "model": "gemma3:12b", }, "unknownOption": 1 },
                  "audio": { "pauseMs": 500 } }
                """.trimIndent()
            )
            val store = ConfigStore(file)
            val cfg = store.load()
            assertNull(store.lastError)
            assertEquals("gemma3:12b", cfg.translation.api.model)
            assertEquals(500, cfg.audio.pauseMs)
            assertEquals(6000, cfg.audio.maxChunkMs, "missing values keep defaults")
            assertContains(file.readText(), "maxChunkMs")
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun `broken file falls back to defaults without destroying it`() {
        val dir = tempDir()
        try {
            val file = dir.resolve("livetranslate.json")
            file.writeText("{ not json")
            val store = ConfigStore(file)
            val cfg = store.load()
            assertNotNull(store.lastError)
            assertEquals(LiveTranslateConfig().audio.pauseMs, cfg.audio.pauseMs)
            assertEquals("{ not json", dir.resolve("livetranslate.json.broken").readText())
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun `api key from the config wins over the environment variable`() {
        assertEquals("sk-test", resolveApiKey(" sk-test ", "PATH"))
        assertEquals("", resolveApiKey("", ""))
        assertEquals(System.getenv("PATH")?.trim().orEmpty(), resolveApiKey("", "PATH"))
    }

    @Test
    fun `built-in catalog pins every file`() {
        val catalog = Catalog.builtIn()
        val sections = listOf(catalog.speech, catalog.whisper, catalog.translation, catalog.natives)
        val files = sections.flatMap { it.values }.flatMap { it.files.values }
        assertTrue(files.isNotEmpty())
        for (f in files) {
            assertTrue(f.url.startsWith("https://"), f.url)
            assertTrue(f.size > 0, f.name)
            assertTrue(Regex("[0-9a-f]{64}").matches(f.sha256), f.name)
            assertTrue(f.url.contains("/resolve/") || f.url.startsWith("https://repo1.maven.org/"), "pinned source: ${f.url}")
        }
        assertEquals(files.size, files.map { it.name }.toSet().size, "file names are unique")
        assertEquals(setOf("tiny", "base", "small", "large-v3-turbo"), catalog.whisper.keys)
        assertNotNull(catalog.speech[SpeechConfig().gigaamModel])
        assertNotNull(catalog.translation[EmbeddedLlmConfig().model])
    }

    @Test
    fun `GPU natives match the bundled llama version`() {
        val version = assertNotNull(LlamaNatives.llamaVersion())
        val catalog = Catalog.builtIn()
        for (platform in listOf("windows-x86_64", "linux-x86_64")) {
            val entry = assertNotNull(catalog.natives["llama-$version-vulkan-$platform"], "GPU build for $version on $platform")
            assertContains(entry.file("jar").url, "/$version/")
        }
    }

    @Test
    fun `user catalog overrides built-in entries`() {
        val dir = tempDir()
        try {
            val f = dir.resolve("my-catalog.json")
            f.writeText("""{ "translation": { "translategemma-4b": { "label": "mine", "files": {} } } }""")
            assertEquals("mine", Catalog.load(f.path).translation["translategemma-4b"]?.label)
            val notices = Notices()
            assertEquals("TranslateGemma 4B (Q4_K_M)", Catalog.load(dir.resolve("missing.json").path, notices).translation["translategemma-4b"]?.label)
            assertEquals(listOf("livetranslate.status.catalog_error"), notices.keys())
        } finally { dir.deleteRecursively() }
    }
}
