package dev.livetranslate

import kotlin.test.fail

/** Waits for a background load to finish. */
internal fun await(timeoutMs: Long = 5_000, what: String = "condition", condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (!condition()) {
        if (System.currentTimeMillis() > deadline) fail("timed out waiting for $what")
        Thread.sleep(10)
    }
}

/** Collects notices thread-safely. */
internal class Notices : NoticeSink {
    private val list = mutableListOf<Notice>()
    override fun notice(notice: Notice) { synchronized(list) { list.add(notice) } }
    val all: List<Notice> get() = synchronized(list) { list.toList() }
    fun keys() = all.map { it.key }
}
