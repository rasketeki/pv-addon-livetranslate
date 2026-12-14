package dev.livetranslate

import java.util.concurrent.CountDownLatch
import kotlin.test.*

class MtClientTest {
    private class FakeEngine(var result: String = "Tem um creeper atrás de você!") : MtClient.Engine {
        val calls = mutableListOf<Triple<String, String, String>>()
        override val label = "fake"
        override fun translate(text: String, source: String, target: String): String {
            calls.add(Triple(text, source, target))
            return result
        }
        override fun close() = Unit
    }

    private val spec = MtClient.Spec(MtClient.Spec.Kind.EMBEDDED, "fake", gpu = false)
    private val cfg = TranslationConfig()

    private fun client(engine: MtClient.Engine, notices: NoticeSink = NoticeSink.NONE) =
        MtClient(notices, { cfg }, { engine })

    private fun MtClient.loaded(s: MtClient.Spec = spec) = apply {
        request(s)
        await(what = "translator") { isReady }
    }

    @Test
    fun `Russian text is translated by the selected engine and cached`() {
        val engine = FakeEngine()
        client(engine).loaded().use { client ->
            val russian = "Сзади тебя крипер!\n\"Беги\""
            assertEquals(engine.result, client.translate(russian, "ru", "pt"))
            assertEquals(listOf(Triple(russian, "ru", "pt")), engine.calls)
            client.translate(russian, "ru", "pt")
            assertEquals(1, engine.calls.size)
        }
    }

    @Test
    fun `failure to load reports once and can be retried`() {
        val notices = Notices()
        var loads = 0
        MtClient(notices, { cfg }, { loads++; error("native load failed") }).use { client ->
            client.request(spec)
            await(what = "failure notice") { "livetranslate.status.mt_failed" in notices.keys() }
            assertNull(client.translate("Привет", "ru", "pt"))
            client.request(spec) // same spec: not reloaded in a loop
            Thread.sleep(50)
            assertEquals(1, loads)
            client.retryFailed()
            await(what = "second load") { loads == 2 }
        }
    }

    @Test
    fun `missing native library disables MT without crashing addon`() {
        MtClient(NoticeSink.NONE, { cfg }, { throw UnsatisfiedLinkError("unsupported") }).use { client ->
            client.request(spec)
            Thread.sleep(100)
            assertNull(client.translate("Привет", "ru", "pt"))
        }
    }

    @Test
    fun `translation is unavailable while the model is loading`() {
        val gate = CountDownLatch(1)
        MtClient(NoticeSink.NONE, { cfg }, { gate.await(); FakeEngine() }).use { client ->
            client.request(spec)
            assertNull(client.translate("Привет", "ru", "pt"), "caller shows the original meanwhile")
            gate.countDown()
            await(what = "translator") { client.isReady }
            assertNotNull(client.translate("Привет", "ru", "pt"))
        }
    }

    @Test
    fun `invalid output is rejected`() {
        for (reply in listOf("", "x".repeat(1000), "<start_of_turn>user", "<think>hm</think>")) {
            client(FakeEngine(reply)).loaded().use { client ->
                assertNull(client.translate("Привет", "ru", "pt"), "reply: $reply")
            }
        }
    }

    @Test
    fun `reasoning blocks quotes and trailing chat tokens are stripped`() {
        client(FakeEngine("<think>\nlet me think\n</think>\n\"Olá!\"<end_of_turn>")).loaded().use { client ->
            assertEquals("Olá!", client.translate("Привет!", "ru", "pt"))
        }
    }

    @Test
    fun `same language and blank text bypass inference`() {
        val engine = FakeEngine()
        client(engine).loaded().use { client ->
            assertNull(client.translate("  ", "ru", "pt"))
            assertEquals("Привет", client.translate("Привет", "ru", "ru"))
            assertTrue(engine.calls.isEmpty())
        }
    }

    @Test
    fun `cache preserves case and selected target`() {
        val engine = FakeEngine()
        client(engine).loaded().use { client ->
            client.translate("Дом", "ru", "pt")
            client.translate("дом", "ru", "pt")
            client.translate("Дом", "ru", "es")
            assertEquals(3, engine.calls.size)
        }
    }

    @Test
    fun `switching engine never answers with the old one`() {
        val gate = CountDownLatch(1)
        val first = FakeEngine("primeiro")
        var loads = 0
        MtClient(NoticeSink.NONE, { cfg }, { s -> loads++; if (s.kind == MtClient.Spec.Kind.API) { gate.await(); FakeEngine("segundo") } else first }).use { client ->
            client.loaded()
            assertEquals("primeiro", client.translate("Привет", "ru", "pt"))
            client.request(MtClient.Spec(MtClient.Spec.Kind.API, "api", gpu = false))
            assertNull(client.translate("Пока", "ru", "pt"))
            gate.countDown()
            await(what = "new translator") { client.isReady }
            assertEquals("segundo", client.translate("Пока", "ru", "pt"))
        }
    }

    @Test
    fun `closed client cannot reload or translate`() {
        var loads = 0
        val client = MtClient(NoticeSink.NONE, { cfg }, { loads++; FakeEngine() })
        client.close()
        client.request(spec)
        Thread.sleep(50)
        assertNull(client.translate("Привет", "ru", "pt"))
        assertEquals(0, loads)
    }
}
