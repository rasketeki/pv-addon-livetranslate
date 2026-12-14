package dev.livetranslate

import java.util.concurrent.CountDownLatch
import kotlin.test.*

class SttClientTest {
    private class FakeSpeech(var text: String, override val canTranslateToEnglish: Boolean = false) : SpeechEngine {
        override val label = "fake"
        var closed = false
        override fun transcribe(audio: FloatArray, language: String, toEnglish: Boolean, options: SpeechOptions) =
            SpeechResult(text, if (toEnglish) "en" else language)
        override fun close() { closed = true }
    }

    private val gigaam = SttClient.Spec(SttClient.Spec.Kind.GIGAAM, "gigaam-v4-e2e-ctc")
    private val whisper = SttClient.Spec(SttClient.Spec.Kind.WHISPER, "base")
    private val audio = FloatArray(16_000)
    private val options = SpeechOptions(threads = 2, greedy = null)

    private fun client(factory: (SttClient.Spec) -> SpeechEngine, notices: NoticeSink = NoticeSink.NONE) =
        SttClient(notices, { SpeechConfig() }, factory)

    @Test
    fun `recognition waits for the engine and then returns its text`() {
        val gate = CountDownLatch(1)
        client({ gate.await(); FakeSpeech("Сзади тебя крипер!") }).use { stt ->
            stt.request(gigaam)
            assertNull(stt.transcribe(audio, "ru", false, options))
            gate.countDown()
            await(what = "speech engine") { stt.activeSpec == gigaam }
            assertEquals(SpeechResult("Сзади тебя крипер!", "ru"), stt.transcribe(audio, "ru", false, options))
        }
    }

    @Test
    fun `changing the thread count reloads GigaAM without a gap in recognition`() {
        val gate = CountDownLatch(1)
        val created = java.util.Collections.synchronizedList(mutableListOf<Int>())
        val engines = java.util.Collections.synchronizedList(mutableListOf<FakeSpeech>())
        client({ s ->
            created += s.threads
            if (s.threads == 2) gate.await()
            FakeSpeech("${s.threads} потоков").also { engines += it }
        }).use { stt ->
            val six = gigaam.copy(threads = 6)
            stt.request(six)
            await { stt.activeSpec == six }
            val two = gigaam.copy(threads = 2)
            stt.request(two)
            await { created.size == 2 }
            // Same model, only the thread count differs: the loaded copy keeps working meanwhile.
            assertEquals("6 потоков", stt.transcribe(audio, "ru", false, options)?.text)
            gate.countDown()
            await { stt.activeSpec == two }
            assertEquals("2 потоков", stt.transcribe(audio, "ru", false, options)?.text)
            await(what = "old engine closed") { engines[0].closed }
            assertEquals(listOf(6, 2), created.toList())
        }
    }

    @Test
    fun `dragging the threads slider loads only the final value`() {
        val created = java.util.Collections.synchronizedList(mutableListOf<Int>())
        client({ s -> created += s.threads; FakeSpeech("ok") }).use { stt ->
            for (n in 1..8) stt.request(gigaam.copy(threads = n))
            await { stt.activeSpec == gigaam.copy(threads = 8) }
            assertEquals(listOf(8), created.toList())
        }
    }

    @Test
    fun `Whisper hallucinations on silence are dropped`() {
        val engine = FakeSpeech("")
        client({ engine }).use { stt ->
            stt.request(whisper)
            await { stt.activeSpec == whisper }
            for (h in listOf("Субтитры сделал DimaTorzok", "Продолжение следует...", " Редактор субтитров А.Синецкая Корректор А.Кулакова", "Thanks for watching!")) {
                engine.text = h
                assertNull(stt.transcribe(audio, "ru", false, options), h)
            }
            engine.text = "Чат игры Майнкрафт: крипер, зомби, эндермен, незерит, алмаз, редстоун."
            assertNull(stt.transcribe(audio, "ru", false, options, prompt = engine.text), "echo of the initial prompt")
            engine.text = "Продолжение следует, идём в шахту"
            assertEquals("Продолжение следует, идём в шахту", stt.transcribe(audio, "ru", false, options)?.text)
        }
    }

    @Test
    fun `switching engines closes the old one and never uses it for the new language`() {
        val gate = CountDownLatch(1)
        val first = FakeSpeech("привет")
        client({ s -> if (s.kind == SttClient.Spec.Kind.WHISPER) { gate.await(); FakeSpeech("hello", true) } else first }).use { stt ->
            stt.request(gigaam)
            await { stt.activeSpec == gigaam }
            stt.request(whisper)
            assertNull(stt.transcribe(audio, "en", false, options))
            gate.countDown()
            await { stt.activeSpec == whisper }
            assertEquals("hello", stt.transcribe(audio, "en", false, options)?.text)
            await { first.closed }
        }
    }

    @Test
    fun `English output is only requested from engines that support it`() {
        client({ FakeSpeech("привет") }).use { stt ->
            stt.request(gigaam)
            await { stt.activeSpec == gigaam }
            assertEquals("ru", stt.transcribe(audio, "ru", toEnglish = true, options = options)?.language)
        }
    }

    @Test
    fun `failed load is reported and can be retried`() {
        val notices = Notices()
        var loads = 0
        client({ loads++; error("no network") }, notices).use { stt ->
            stt.request(gigaam)
            await { "livetranslate.status.stt_failed" in notices.keys() }
            stt.request(gigaam)
            Thread.sleep(50)
            assertEquals(1, loads)
            stt.retryFailed()
            await { loads == 2 }
        }
    }

    @Test
    fun `stuck repetitions are collapsed`() {
        assertEquals("да да да", SpeechFilter.collapseRepeats("да да да да да да"))
        assertEquals("иди сюда, сюда", SpeechFilter.collapseRepeats("иди сюда, сюда"))
    }
}
