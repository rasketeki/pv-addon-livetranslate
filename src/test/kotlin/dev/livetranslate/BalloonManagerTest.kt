package dev.livetranslate

import net.minecraft.ChatFormatting
import java.util.UUID
import kotlin.test.*

class BalloonManagerTest {
    @AfterTest
    fun reset() = BalloonManager.clearAll()

    @Test
    fun `balloons follow the speaker's UUID, not a similar name`() {
        val al = UUID.randomUUID()
        BalloonManager.addBalloon(al, "Al", "Olá", ChatFormatting.AQUA, 10_000)
        assertEquals(listOf("Olá"), BalloonManager.balloonsFor(al, "[VIP] Al").map { it.message })
        assertTrue(BalloonManager.balloonsFor(UUID.randomUUID(), "Alex").isEmpty(), "\"Alex\" must not show Al's balloon")
    }

    @Test
    fun `nickname fallback needs an exact match`() {
        BalloonManager.addBalloon(null, "Al", "Olá", ChatFormatting.AQUA, 10_000)
        assertEquals(1, BalloonManager.balloonsFor(null, "Al").size)
        assertTrue(BalloonManager.balloonsFor(null, "Alex").isEmpty())
    }

    @Test
    fun `long text is wrapped and the stack is capped`() {
        val id = UUID.randomUUID()
        BalloonManager.maxLines = 3
        try {
            val text = "um dois tres quatro cinco seis sete oito nove dez onze doze treze quatorze quinze"
            BalloonManager.addBalloon(id, "x", "$text $text", ChatFormatting.AQUA, 10_000) // 5 lines of ≤ 40
            val lines = BalloonManager.balloonsFor(id, null)
            assertEquals(3, lines.size)
            assertTrue(lines.all { it.message.length <= BalloonManager.maxLineLength })
            assertEquals(BalloonManager.wrapText("$text $text", 40).take(3), lines.map { it.message })
        } finally { BalloonManager.maxLines = 8 }
        assertEquals(listOf("abcd", "efgh", "ij"), BalloonManager.wrapText("abcdefghij", 4))
    }

    @Test
    fun `expired balloons disappear`() {
        val id = UUID.randomUUID()
        BalloonManager.addBalloon(id, "x", "tchau", ChatFormatting.AQUA, -1)
        assertTrue(BalloonManager.balloonsFor(id, null).isEmpty())
        BalloonManager.tick()
    }
}
