package dev.livetranslate

/**
 * Owns the active speech engine. Loading (and downloading) runs on a background thread and
 * never holds the lock used by recognition, so the game/audio threads are never blocked:
 * the old implementation called a synchronized warmUp() from the audio thread, which waited
 * for any in-flight recognition to finish.
 */
class SttClient internal constructor(
    private val sink: NoticeSink,
    private val speechConfig: () -> SpeechConfig,
    private val factory: (Spec) -> SpeechEngine,
    /** Wait before loading, so dragging a menu slider loads only the final value. */
    private val debounceMs: Long = 250
) : AutoCloseable {

    /**
     * What to load: engine kind + model (whisper size or catalog id). [fingerprint] covers the
     * load-time config (paths, endpoints…), so editing livetranslate.json reloads the engine.
     * [threads] is fixed when the engine loads (GigaAM/ONNX); Whisper takes it per call instead.
     */
    data class Spec(val kind: Kind, val model: String, val fingerprint: String = "", val threads: Int = 0) {
        enum class Kind { GIGAAM, WHISPER, API }

        /** Same engine and model, possibly a different thread count: still gives the same results. */
        fun sameModelAs(other: Spec?) = other != null && copy(threads = 0) == other.copy(threads = 0)

        /** GigaAM only transcribes; Whisper (local or API) can also output English directly. */
        val canTranslateToEnglish get() = kind != Kind.GIGAAM
        val label get() = when (kind) {
            Kind.GIGAAM -> "GigaAM ($model)"
            Kind.WHISPER -> "Whisper $model"
            Kind.API -> "API ($model)"
        }
    }

    private class Loaded(val spec: Spec, val engine: SpeechEngine)

    private val stateLock = Any()
    private val inferenceLock = Any()
    @Volatile private var desired: Spec? = null
    @Volatile private var current: Loaded? = null
    @Volatile private var closed = false
    @Volatile private var failed: Spec? = null
    private var generation = 0
    private var loader: Thread? = null

    /** Spec that is loaded and matches the latest request, if any. */
    val activeSpec: Spec? get() = current?.spec?.takeIf { it == desired }

    /** Non-blocking: starts loading [spec] in the background unless it is already requested. */
    fun request(spec: Spec) {
        synchronized(stateLock) {
            if (closed || spec == desired) return
            desired = spec
            failed = null
            val gen = ++generation
            loader?.interrupt()
            loader = Thread({ load(spec, gen) }, "livetranslate-stt-load").apply {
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
        var pending: SpeechEngine? = null // closed in finally unless it became the active engine
        try {
            if (debounceMs > 0) Thread.sleep(debounceMs)
            if (stale(gen)) return
            sink.notice(Notice.progress("livetranslate.status.stt_loading", spec.label))
            val created = factory(spec)
            pending = created
            if (stale(gen)) return
            var old: SpeechEngine? = null
            synchronized(inferenceLock) { // waits for an in-flight recognition, never the other way round
                synchronized(stateLock) {
                    if (closed || gen != generation) return
                    old = current?.engine
                    current = Loaded(spec, created)
                    pending = null
                }
            }
            old?.let { runCatching { it.close() } }
            sink.notice(Notice.info("livetranslate.status.stt_ready", spec.label))
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (t: Throwable) {
            if (stale(gen)) return
            failed = spec
            val reason = t.message ?: t.javaClass.simpleName
            System.err.println("[LiveTranslate] speech engine ${spec.label} failed: $reason")
            sink.notice(Notice.warning("livetranslate.status.stt_failed", spec.label, reason))
        } finally {
            pending?.let { runCatching { it.close() } } // loaded but superseded
        }
    }

    /**
     * Recognizes 16 kHz mono audio with the requested engine. Returns null while that engine
     * is still loading, or when nothing (real) was recognized.
     */
    internal fun transcribe(audio: FloatArray, language: String, toEnglish: Boolean, options: SpeechOptions, prompt: String? = null): SpeechResult? {
        if (audio.isEmpty()) return null
        synchronized(inferenceLock) {
            if (closed) return null
            val loaded = current ?: return null
            // Switching engines: drop instead of using the wrong one. A thread-count change keeps
            // using the loaded copy until the new one is ready.
            if (loaded.spec != desired && !loaded.spec.sameModelAs(desired)) return null
            val raw = loaded.engine.transcribe(audio, language, toEnglish && loaded.engine.canTranslateToEnglish, options) ?: return null
            val text = SpeechFilter.clean(raw.text, speechConfig().hallucinations, prompt) ?: return null
            return raw.copy(text = text)
        }
    }

    override fun close() {
        synchronized(stateLock) {
            if (closed) return
            closed = true
            generation++
            loader?.interrupt()
        }
        // Native contexts must not be freed under a running recognition; never wait on the render thread.
        Thread({
            synchronized(inferenceLock) {
                current?.engine?.let { runCatching { it.close() } }
                current = null
            }
        }, "livetranslate-stt-close").apply { isDaemon = true }.start()
    }
}
