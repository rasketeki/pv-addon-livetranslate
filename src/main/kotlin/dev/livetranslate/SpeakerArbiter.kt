package dev.livetranslate

import java.util.UUID

/**
 * Picks one audio source per speaker. The same voice can reach us twice at once: pv-addon-groups
 * registers its activation as transitive, so a group member standing nearby is heard both on the
 * group (direct) source and on the proximity source. Translating both would show every line twice.
 * The first source to deliver a speaker's audio keeps them until it has been quiet for [windowMs].
 */
internal class SpeakerArbiter(private val windowMs: Long = 1000) {
    private class Owner(val source: Any, var lastMs: Long)

    private val owners = HashMap<UUID, Owner>()

    /** True if this packet of [speaker] from [source] should be used. */
    @Synchronized
    fun accept(speaker: UUID, source: Any, nowMs: Long): Boolean {
        val owner = owners[speaker]
        if (owner != null && owner.source != source && nowMs - owner.lastMs < windowMs) return false
        if (owner != null && owner.source == source) owner.lastMs = nowMs else owners[speaker] = Owner(source, nowMs)
        return true
    }

    /** The source closed: another source of the same speaker may take over at once. */
    @Synchronized
    fun release(source: Any) {
        owners.values.removeIf { it.source == source }
    }

    @Synchronized
    fun clear(speaker: UUID) {
        owners.remove(speaker)
    }

    @Synchronized
    fun clearAll() = owners.clear()
}
