package dev.livetranslate

import net.minecraft.ChatFormatting
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Speech balloons per speaker. Balloons are keyed by player UUID (the old code matched name
 * tags with `contains(nick)`, so "Al" also matched "Alex" and the text appeared above the
 * wrong player). The nickname is only a fallback, and only as an exact match.
 */
object BalloonManager {
    private val byUuid = ConcurrentHashMap<UUID, ArrayDeque<Balloon>>()
    private val byNick = ConcurrentHashMap<String, ArrayDeque<Balloon>>()

    @Volatile var maxLineLength = 40
    @Volatile var maxLines = 8

    fun addBalloon(uuid: UUID?, nickname: String, message: String, color: ChatFormatting, durationMs: Long) {
        val stack = if (uuid != null) byUuid.computeIfAbsent(uuid) { ArrayDeque() } else byNick.computeIfAbsent(nickname) { ArrayDeque() }
        val expiry = System.currentTimeMillis() + durationMs
        synchronized(stack) {
            // Newest line first; each wrapped line is its own balloon (bottom line first).
            for (line in wrapText(message, maxLineLength.coerceAtLeast(8)).asReversed()) stack.addFirst(Balloon(line, color, expiry))
            while (stack.size > maxLines.coerceAtLeast(1)) stack.removeLast()
        }
    }

    /** Snapshot (newest first) of the balloons to draw above an avatar; empty if none. */
    @JvmStatic
    fun balloonsFor(uuid: UUID?, nameTag: String?): List<Balloon> {
        val stack = uuid?.let { byUuid[it] }
            ?: nameTag?.let { ChatFormatting.stripFormatting(it)?.trim() }?.let { byNick[it] }
            ?: return emptyList()
        val now = System.currentTimeMillis()
        return synchronized(stack) { stack.filter { it.expiresAt >= now } }
    }

    fun tick() {
        val now = System.currentTimeMillis()
        for (map in listOf<MutableMap<*, ArrayDeque<Balloon>>>(byUuid, byNick)) {
            map.entries.removeIf { (_, stack) ->
                synchronized(stack) {
                    stack.removeIf { it.expiresAt < now }
                    stack.isEmpty()
                }
            }
        }
    }

    fun clear(uuid: UUID) {
        byUuid.remove(uuid)
    }

    /** Clears all speech balloons currently rendered on the screen. */
    fun clearAll() {
        byUuid.clear()
        byNick.clear()
    }

    /** Wraps text into lines of at most [maxLen] characters, breaking at spaces when possible. */
    internal fun wrapText(text: String, maxLen: Int): List<String> {
        val lines = mutableListOf<String>()
        var remaining = text.trim()
        while (remaining.isNotEmpty()) {
            if (remaining.length <= maxLen) {
                lines.add(remaining)
                break
            }
            var breakAt = remaining.lastIndexOf(' ', maxLen)
            if (breakAt <= 0) breakAt = maxLen // no space: hard break
            lines.add(remaining.substring(0, breakAt).trimEnd())
            remaining = remaining.substring(breakAt).trimStart()
        }
        return lines
    }

    class Balloon(val message: String, val color: ChatFormatting, val expiresAt: Long)
}
