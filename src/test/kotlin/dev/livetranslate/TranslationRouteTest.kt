package dev.livetranslate

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TranslationRouteTest {
    @Test
    fun `Russian to Portuguese keeps Russian for direct LLM translation`() {
        val route = TranslationRoute("ru", "pt")
        assertFalse(route.speechToEnglish)
        assertEquals("ru", route.textLanguage)
        assertTrue(route.needsTranslation)
    }

    @Test
    fun `English output uses Whisper translation without MT`() {
        for (source in listOf("ru", Languages.AUTO)) {
            val route = TranslationRoute(source, "en")
            assertTrue(route.speechToEnglish)
            assertEquals("en", route.textLanguage)
            assertFalse(route.needsTranslation)
        }
    }

    @Test
    fun `GigaAM cannot output English so the LLM translates`() {
        val route = TranslationRoute("ru", "en", speechCanTranslateToEnglish = false)
        assertFalse(route.speechToEnglish)
        assertEquals("ru", route.textLanguage)
        assertTrue(route.needsTranslation)
    }

    @Test
    fun `matching languages bypass translation`() {
        for (language in listOf("ru", "pt", "en")) {
            val route = TranslationRoute(language, language)
            assertFalse(route.speechToEnglish)
            assertFalse(route.needsTranslation)
        }
    }

    @Test
    fun `auto detection is preserved for Portuguese`() {
        val route = TranslationRoute(Languages.AUTO, "pt")
        assertEquals(Languages.AUTO, route.textLanguage)
        assertTrue(route.needsTranslation)
    }

    @Test
    fun `local profile selects Russian and Portuguese`() {
        assertEquals("ru", Languages.inputCode(Languages.inputIndex("ru")))
        assertEquals("pt", Languages.outputCode(Languages.outputIndex("pt")))
        assertEquals("pt-BR", Languages.promptCode("pt"))
        assertEquals("Brazilian Portuguese", Languages.promptName("pt"))
    }

    @Test
    fun `stored dropdown indices keep their meaning`() {
        // The menu stores indices: the language order must never change.
        assertEquals(listOf("en", "pt", "es", "fr", "de", "it", "ru", "nl", "pl", "tr", "uk", "ja", "zh", "ko", "ar"), Languages.LIST.map { it.code })
        assertEquals(Languages.AUTO, Languages.inputCode(0))
        assertEquals("en", Languages.outputCode(999))
    }
}
