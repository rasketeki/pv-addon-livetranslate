package dev.livetranslate

import java.util.concurrent.TimeUnit

/**
 * Owns the active translation engine (embedded LLM or an OpenAI-compatible API).
 * Loading runs on its own thread: the old code loaded (and downloaded 2.5 GB) on the
 * translation worker itself, so during the first download every translation was silently
 * dropped instead of showing the original text.
 */
class MtClient internal constructor(
    private val sink: NoticeSink,
    private val settings: () -> TranslationConfig,
    private val factory: (Spec) -> Engine
) : AutoCloseable {

    /** [fingerprint] covers the load-time config, so editing livetranslate.json reloads the engine. */
    data class Spec(val kind: Kind, val model: String, val gpu: Boolean, val fingerprint: String = "") {
        enum class Kind { EMBEDDED, API }

        val label get() = when (kind) {
            Kind.EMBEDDED -> "$model (${if (gpu) "GPU" else "CPU"})"
            Kind.API -> model
        }
    }

    /** One translation backend; called from a single worker thread. */
    internal interface Engine : AutoCloseable {
        val label: String
        fun translate(text: String, source: String, target: String): String
        /** Runs once after loading, so one-time costs (GPU shader compilation) don't hit the first sentence. */
        fun warmUp() {}
    }

    private data class Key(val spec: Spec, val text: String, val source: String, val target: String)

    private val stateLock = Any()
    private val inferenceLock = Any()
    @Volatile private var desired: Spec? = null
    @Volatile private var current: Pair<Spec, Engine>? = null
    @Volatile private var closed = false
    @Volatile private var failed: Spec? = null
    private var generation = 0
    private var loader: Thread? = null
    private var lastFailureNotice = 0L

    private val cache = object : LinkedHashMap<Key, String>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, String>) = size > settings().cacheSize.coerceAtLeast(0)
    }

    val isReady: Boolean get() = current?.first?.let { it == desired } == true

    /** Non-blocking: starts loading [spec] in the background unless it is already requested. */
    fun request(spec: Spec) {
        synchronized(stateLock) {
            if (closed || spec == desired) return
            desired = spec
            failed = null
            val gen = ++generation
            loader?.interrupt()
            loader = Thread({ load(spec, gen) }, "livetranslate-mt-load").apply {
                isDaemon = true
                start()
            }
        }
    }

    /** Tries again if the requested engine failed to load (e.g. after fixing the config or the network). */
    fun retryFailed() {
        synchronized(stateLock) {
            val spec = desired ?: return
            if (failed != spec) return
            desired = null
            request(spec)
        }
    }

    private fun stale(gen: Int) = synchronized(stateLock) { closed || gen != generation }

    private fun load(spec: Spec, gen: Int) {
        var pending: Engine? = null
        try {
            sink.notice(Notice.progress("livetranslate.status.mt_loading", spec.label))
            val created = factory(spec)
            pending = created
            if (stale(gen)) return
            runCatching { created.warmUp() }
            if (stale(gen)) return
            var old: Engine? = null
            synchronized(inferenceLock) {
                synchronized(stateLock) {
                    if (closed || gen != generation) return
                    old = current?.second
                    current = spec to created
                    pending = null
                }
            }
            old?.let { runCatching { it.close() } }
            sink.notice(Notice.info("livetranslate.status.mt_ready", created.label))
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (t: Throwable) { // includes UnsatisfiedLinkError from the native runtime
            if (stale(gen)) return
            failed = spec
            reportFailure(t)
        } finally {
            pending?.let { runCatching { it.close() } }
        }
    }

    /**
     * Translates [text]; returns null if the engine is not ready or failed (the caller shows the
     * original). The text never goes to any other provider than the one selected.
     */
    fun translate(text: String, source: String, target: String): String? {
        val clean = text.trim()
        if (closed || clean.isEmpty()) return null
        if (source != Languages.AUTO && source == target) return clean
        synchronized(inferenceLock) {
            val (spec, engine) = current ?: return null
            if (spec != desired) return null
            val key = Key(spec, clean, source, target)
            cache[key]?.let { return it }
            return try {
                val cfg = settings()
                val stops = cfg.embedded.stop + cfg.embedded.reservedTokens
                val result = TranslationPrompt.clean(engine.translate(clean, source, target), clean, stops, cfg.maxOutputRatio)
                cache[key] = result
                result
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                null
            } catch (t: Throwable) {
                reportFailure(t)
                null
            }
        }
    }

    private fun reportFailure(t: Throwable) {
        val reason = (t.message ?: t.javaClass.simpleName).lineSequence().first()
        System.err.println("[LiveTranslate] translator: $reason")
        val now = System.nanoTime()
        synchronized(stateLock) {
            if (lastFailureNotice != 0L && now - lastFailureNotice < TimeUnit.SECONDS.toNanos(30)) return
            lastFailureNotice = now
        }
        sink.notice(Notice.warning("livetranslate.status.mt_failed", reason))
    }

    override fun close() {
        synchronized(stateLock) {
            if (closed) return
            closed = true
            generation++
            loader?.interrupt()
        }
        // Native inference must release its handle first; never wait on the render thread.
        Thread({
            synchronized(inferenceLock) {
                current?.second?.let { runCatching { it.close() } }
                current = null
                cache.clear()
            }
        }, "livetranslate-mt-close").apply { isDaemon = true }.start()
    }
}
