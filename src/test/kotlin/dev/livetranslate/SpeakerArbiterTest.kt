package dev.livetranslate

import java.util.UUID
import kotlin.test.*

class SpeakerArbiterTest {
    private val ivan = UUID.randomUUID()
    private val group = "group source"
    private val proximity = "proximity source"

    @Test
    fun `the same voice on the group and proximity sources is translated once`() {
        val arbiter = SpeakerArbiter(windowMs = 1000)
        assertTrue(arbiter.accept(ivan, group, 0))
        assertFalse(arbiter.accept(ivan, proximity, 20))
        assertTrue(arbiter.accept(ivan, group, 40))
        assertFalse(arbiter.accept(ivan, proximity, 900), "the group source is still talking")
    }

    @Test
    fun `another source takes over after silence or when the source closes`() {
        val arbiter = SpeakerArbiter(windowMs = 1000)
        assertTrue(arbiter.accept(ivan, group, 0))
        assertTrue(arbiter.accept(ivan, proximity, 1000), "quiet for the whole window")
        assertFalse(arbiter.accept(ivan, group, 1100))
        arbiter.release(proximity)
        assertTrue(arbiter.accept(ivan, group, 1200))
    }

    @Test
    fun `different speakers never block each other`() {
        val arbiter = SpeakerArbiter()
        assertTrue(arbiter.accept(ivan, group, 0))
        assertTrue(arbiter.accept(UUID.randomUUID(), proximity, 0))
        arbiter.clear(ivan)
        assertTrue(arbiter.accept(ivan, proximity, 1))
    }
}
