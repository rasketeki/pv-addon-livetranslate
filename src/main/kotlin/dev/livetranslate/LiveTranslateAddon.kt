package dev.livetranslate

import net.fabricmc.loader.api.FabricLoader
import net.minecraft.ChatFormatting
import net.minecraft.client.Minecraft
import net.minecraft.network.chat.Component
import su.plo.config.entry.BooleanConfigEntry
import su.plo.config.entry.ConfigEntry
import su.plo.config.entry.IntConfigEntry
import su.plo.slib.api.chat.component.McTextComponent
import su.plo.voice.api.addon.AddonInitializer
import su.plo.voice.api.addon.InjectPlasmoVoice
import su.plo.voice.api.addon.annotation.Addon
import su.plo.voice.api.client.PlasmoVoiceClient
import su.plo.voice.api.client.audio.source.ClientAudioSource
import su.plo.voice.api.client.event.audio.source.AudioSourceClosedEvent
import su.plo.voice.api.client.event.audio.source.AudioSourceWriteEvent
import su.plo.voice.api.client.event.connection.VoicePlayerDisconnectedEvent
import su.plo.voice.api.client.event.socket.UdpClientClosedEvent
import su.plo.voice.api.event.EventSubscribe
import su.plo.voice.proto.data.audio.source.DirectSourceInfo
import su.plo.voice.proto.data.audio.source.PlayerSourceInfo
import su.plo.voice.proto.data.audio.source.SourceInfo
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Live translation add-on.
 *
 * Per speaking player (proximity voice, or a direct source with a sender such as
 * pv-addon-groups):
 *   AudioSourceWriteEvent  -> append decoded PCM, flush a chunk at each pause
 *   AudioSourceClosedEvent -> flush the rest
 *   chunk -> resample to 16 kHz -> speech recognition (GigaAM for Russian, Whisper otherwise,
 *            or an API) -> LLM translation (embedded or API) -> chat line / speech balloon
 *
 * Quick options are in the Plasmo Voice menu (Addons tab); advanced ones in
 * `config/livetranslate.json` (reloaded automatically when the file changes).
 */
@Addon(
    id = "pv-addon-livetranslate",
    name = "Live Translate",
    version = BuildInfo.VERSION,
    authors = ["rasketeki"]
)
class LiveTranslateAddon : AddonInitializer {

    private companion object {
        const val LOG = "[LiveTranslate]"
        const val CONFIG_CHECK_INTERVAL_MS = 2_000L
        const val MAX_PENDING_NOTICES = 10

        // Dropdown contents. Indices are stored in the Plasmo Voice config: only append.
        val SPEECH_ENGINES = listOf(
            "Auto: GigaAM for Russian, Whisper for others",
            "GigaAM v4 (Russian only, most accurate)",
            "Whisper (local, multilingual)",
            "Speech API (configured in livetranslate.json)"
        )
        val WHISPER_MODELS = listOf(
            "tiny" to "Tiny: fastest, least accurate (~32 MB)",
            "base" to "Base: balanced (~60 MB)",
            "small" to "Small: more accurate (~190 MB)",
            "large-v3-turbo" to "Large v3 Turbo: best Whisper, slow on CPU (~575 MB)"
        )
        val TRANSLATORS = listOf(
            "Embedded LLM (TranslateGemma, local)",
            "LLM API (Ollama, LM Studio, OpenRouter… in livetranslate.json)"
        )
        val COLORS = listOf(
            "Light Blue" to ChatFormatting.AQUA,
            "Yellow" to ChatFormatting.YELLOW,
            "Green" to ChatFormatting.GREEN,
            "Red" to ChatFormatting.RED,
            "Gold" to ChatFormatting.GOLD,
            "White" to ChatFormatting.WHITE
        )
    }

    @InjectPlasmoVoice
    private lateinit var voiceClient: PlasmoVoiceClient

    // ---- advanced config (file) ------------------------------------------------------------

    private val configFile = FabricLoader.getInstance().configDir.resolve("livetranslate.json").toFile()
    private val configStore = ConfigStore(configFile)
    @Volatile private var cfg = LiveTranslateConfig()
    @Volatile private var catalogCache: Pair<String, Catalog>? = null
    @Volatile private var configStamp = Long.MIN_VALUE
    @Volatile private var lastConfigCheck = 0L

    /** Current config; re-read when the file changed (checked at most every couple of seconds). */
    private fun config(): LiveTranslateConfig {
        val now = System.currentTimeMillis()
        if (now - lastConfigCheck >= CONFIG_CHECK_INTERVAL_MS) {
            lastConfigCheck = now
            val stamp = configFile.lastModified()
            if (stamp != configStamp) reloadConfig()
        }
        return cfg
    }

    @Synchronized
    private fun reloadConfig() {
        val loaded = configStore.load()
        configStamp = configFile.lastModified() // after load(): it rewrites the file
        cfg = loaded
        BalloonManager.maxLineLength = loaded.display.balloonMaxLineLength
        BalloonManager.maxLines = loaded.display.balloonMaxLines
        configStore.lastError?.let { showNotice(Notice.warning("livetranslate.status.config_error", it)) }
        if (::sttWorker.isInitialized) applySettings(retryFailed = true)
    }

    private fun catalog(): Catalog {
        val file = cfg.catalogFile
        catalogCache?.takeIf { it.first == file }?.let { return it.second }
        return Catalog.load(file, notices).also { catalogCache = file to it }
    }

    internal fun balloonLineSpacing(): Float = config().display.balloonLineSpacing

    // ---- engines -----------------------------------------------------------------------------

    private val notices = NoticeSink { showNotice(it) }
    private val engines = Engines({ config() }, { catalog() }, notices)
    private val stt = SttClient(notices, { config().speech }, engines::speech)
    private val mt = MtClient(notices, { config().translation }, engines::translation)

    // ---- menu (Plasmo Voice → Addons → Live Translate) ----------------------------------------

    private var inputLangEntry: IntConfigEntry? = null
    private var outputLangEntry: IntConfigEntry? = null
    private var speechEngineEntry: IntConfigEntry? = null
    private var whisperModelEntry: IntConfigEntry? = null
    private var whisperSearchEntry: IntConfigEntry? = null
    private var threadsEntry: IntConfigEntry? = null
    private var translatorEntry: IntConfigEntry? = null
    private var translatorGpuEntry: BooleanConfigEntry? = null
    private var printChatEntry: BooleanConfigEntry? = null
    private var languageTagEntry: BooleanConfigEntry? = null
    private var showBalloonsEntry: BooleanConfigEntry? = null
    private var balloonDurationEntry: IntConfigEntry? = null
    private var balloonColorEntry: IntConfigEntry? = null
    private var sensitivityEntry: IntConfigEntry? = null

    private fun text(key: String) = McTextComponent.translatable(key)

    private fun registerConfig() {
        val menu = voiceClient.getAddonConfig(this)
        val p = "livetranslate.config"

        inputLangEntry = menu.addDropDown(
            "input-language-local", text("$p.input_language"), text("$p.input_language.desc"),
            Languages.inputLabels(), false, Languages.inputIndex("ru")
        )
        outputLangEntry = menu.addDropDown(
            "output-language-local", text("$p.output_language"), text("$p.output_language.desc"),
            Languages.outputLabels(), false, Languages.outputIndex("pt")
        )
        speechEngineEntry = menu.addDropDown(
            "speech-engine", text("$p.speech_engine"), text("$p.speech_engine.desc"),
            SPEECH_ENGINES, false, 0
        )
        whisperModelEntry = menu.addDropDown(
            "whisper-model", text("$p.whisper_model"), text("$p.whisper_model.desc"),
            WHISPER_MODELS.map { it.second }, false, 1
        )
        whisperSearchEntry = menu.addDropDown(
            "whisper-search-local", text("$p.whisper_search"), text("$p.whisper_search.desc"),
            listOf("Greedy (fast)", "Beam search (accurate)"), false, 1
        )
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        threadsEntry = menu.addIntSlider(
            "whisper-threads", text("$p.threads"), text("$p.threads.desc"), "",
            autoThreads(max = cores), 1, cores
        )
        translatorEntry = menu.addDropDown(
            "translator", text("$p.translator"), text("$p.translator.desc"),
            TRANSLATORS, false, 0
        )
        translatorGpuEntry = menu.addToggle("translator-gpu", text("$p.translator_gpu"), text("$p.translator_gpu.desc"), true)
        printChatEntry = menu.addToggle("print-chat", text("$p.print_chat"), text("$p.print_chat.desc"), true)
        languageTagEntry = menu.addToggle("show-language-tag", text("$p.language_tag"), text("$p.language_tag.desc"), true)
        showBalloonsEntry = menu.addToggle("show-balloons", text("$p.show_balloons"), text("$p.show_balloons.desc"), true)
        balloonDurationEntry = menu.addIntSlider(
            "balloon-duration", text("$p.balloon_duration"), text("$p.balloon_duration.desc"), "s", 8, 2, 30
        )
        balloonColorEntry = menu.addDropDown(
            "balloon-color", text("$p.balloon_color"), text("$p.balloon_color.desc"), COLORS.map { it.first }, false, 0
        )
        sensitivityEntry = menu.addIntSlider(
            "speech-sensitivity", text("$p.sensitivity"), text("$p.sensitivity.desc"), "", 5, 1, 10
        )

        // Engine choices apply immediately (in the background), not on the next audio packet.
        listOf<ConfigEntry<*>?>(inputLangEntry, speechEngineEntry, whisperModelEntry, threadsEntry, translatorEntry, translatorGpuEntry)
            .forEach { entry -> entry?.addChangeListener { applySettings(retryFailed = true) } }
    }

    private fun inputLanguage() = Languages.inputCode(inputLangEntry?.value() ?: Languages.inputIndex("ru"))
    private fun outputLanguage() = Languages.outputCode(outputLangEntry?.value() ?: Languages.outputIndex("pt"))

    private fun speechSpec(c: LiveTranslateConfig, language: String): SttClient.Spec {
        val kind = when (speechEngineEntry?.value() ?: 0) {
            1 -> SttClient.Spec.Kind.GIGAAM
            2 -> SttClient.Spec.Kind.WHISPER
            3 -> SttClient.Spec.Kind.API
            else -> if (language in c.speech.gigaamLanguages) SttClient.Spec.Kind.GIGAAM else SttClient.Spec.Kind.WHISPER
        }
        return when (kind) {
            SttClient.Spec.Kind.GIGAAM -> SttClient.Spec(
                kind, c.speech.gigaamModel, "${c.modelsDir}|${c.catalogFile}", threads = threadsEntry?.value() ?: autoThreads()
            )
            SttClient.Spec.Kind.WHISPER -> {
                val model = WHISPER_MODELS.getOrElse(whisperModelEntry?.value() ?: 1) { WHISPER_MODELS[1] }.first
                SttClient.Spec(kind, model, "${c.modelsDir}|${c.catalogFile}|${c.speech.whisper.modelPath}")
            }
            SttClient.Spec.Kind.API -> with(c.speech.api) {
                SttClient.Spec(kind, model, listOf(baseUrl, apiKey.hashCode(), apiKeyEnv, timeoutSeconds, extraHeaders).joinToString("|"))
            }
        }
    }

    private fun translationSpec(c: LiveTranslateConfig): MtClient.Spec = when (translatorEntry?.value() ?: 0) {
        1 -> with(c.translation.api) {
            MtClient.Spec(MtClient.Spec.Kind.API, model, false, listOf(baseUrl, apiKey.hashCode(), apiKeyEnv, timeoutSeconds, extraHeaders).joinToString("|"))
        }
        else -> with(c.translation.embedded) {
            MtClient.Spec(
                MtClient.Spec.Kind.EMBEDDED, modelPath.ifBlank { model }, translatorGpuEntry?.value() ?: true,
                listOf(c.modelsDir, c.catalogFile, contextSize, batchSize, microBatchSize, threads, gpuLayers).joinToString("|")
            )
        }
    }

    /** Requests the engines matching the menu + config; loading happens in the background. */
    private fun applySettings(retryFailed: Boolean = false) {
        val c = cfg
        stt.request(speechSpec(c, inputLanguage()))
        mt.request(translationSpec(c))
        if (retryFailed) {
            stt.retryFailed()
            mt.retryFailed()
        }
    }

    // ---- lifecycle ---------------------------------------------------------------------------

    private val buffers = ConcurrentHashMap<ClientAudioSource<*>, Utterance>()
    private val arbiter = SpeakerArbiter()
    private lateinit var sttWorker: ThreadPoolExecutor   // recognition (CPU-bound, local)
    private lateinit var mtWorker: ThreadPoolExecutor    // translation: never blocks recognition of the next chunk

    override fun onAddonInitialize() {
        reloadConfig()
        val c = cfg
        sttWorker = ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue(c.speech.queueSize.coerceAtLeast(1)),
            { r -> Thread(r, "livetranslate-stt").apply { isDaemon = true } },
            ThreadPoolExecutor.DiscardOldestPolicy()   // under overload drop stale audio, not latency
        )
        // Serial, to keep memory use bounded and the lines in order.
        mtWorker = ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue(c.translation.queueSize.coerceAtLeast(1)),
            { r -> Thread(r, "livetranslate-mt").apply { isDaemon = true } },
            ThreadPoolExecutor.DiscardOldestPolicy()
        )
        registerConfig()
        applySettings() // download/load in the background
    }

    override fun onAddonShutdown() {
        if (::sttWorker.isInitialized) sttWorker.shutdownNow()
        if (::mtWorker.isInitialized) mtWorker.shutdownNow()
        buffers.clear()
        arbiter.clearAll()
        stt.close()
        mt.close()
        BalloonManager.clearAll()
    }

    // ---- audio -------------------------------------------------------------------------------

    private fun speechPeak(): Int {
        val a = cfg.audio
        val sens = (sensitivityEntry?.value() ?: 5).coerceIn(1, 10)
        return a.speechPeakAtMinSensitivity - (sens - 1) * (a.speechPeakAtMinSensitivity - a.speechPeakAtMaxSensitivity) / 9
    }

    private class Speaker(val nick: String, val uuid: UUID?)

    /**
     * Who is talking on a source: a player heard by proximity, or the sender of a direct source
     * (pv-addon-groups sends group voice as a broadcast source with the speaker as sender).
     * Sources without a player (music, server sounds, entities) are not speech to translate.
     */
    private fun speakerOf(info: SourceInfo): Speaker? = when (info) {
        is PlayerSourceInfo -> Speaker(info.playerInfo?.playerNick ?: info.name ?: "?", info.playerInfo?.playerId)
        is DirectSourceInfo -> info.sender?.let { sender ->
            if (sender.id == Minecraft.getInstance().player?.uuid) null // our own voice echoed back
            else Speaker(sender.name, sender.id)
        }
        else -> null
    }

    @EventSubscribe
    fun onWrite(event: AudioSourceWriteEvent) {
        val source = event.source
        val info = source.sourceInfo
        val speaker = speakerOf(info) ?: return
        if (event.samples.isEmpty()) return
        val uuid = speaker.uuid
        if (uuid != null && !arbiter.accept(uuid, source, System.currentTimeMillis())) return
        // Plasmo Voice delivers PCM at the server's capture rate (8/16/24/48 kHz), not always 48 kHz.
        val rate = voiceClient.serverInfo.map { it.voiceInfo.captureInfo.sampleRate }.orElse(0)
        if (rate <= 0) return
        val samples = AudioUtil.toMono(event.samples, info.isStereo)

        val nick = speaker.nick
        val c = config()
        val utt = buffers.compute(source) { _, old ->
            if (old == null || old.rate != rate) Utterance(nick, uuid, rate, c.audio) else old
        }!!
        val silencePeak = (speechPeak() * c.audio.silenceRatio).toInt().coerceAtLeast(1)
        utt.append(samples, silencePeak)
        // Translate mid-speech: flush at each pause, or at the hard cap.
        utt.takeReadyChunk()?.let { submit(utt, it) }
    }

    @EventSubscribe
    fun onClosed(event: AudioSourceClosedEvent) {
        arbiter.release(event.source)
        val utt = buffers.remove(event.source) ?: return
        val pcm = utt.drain()
        if (pcm.size >= utt.minUtteranceSamples) submit(utt, pcm)
    }

    @EventSubscribe
    fun onPlayerDisconnected(event: VoicePlayerDisconnectedEvent) {
        buffers.entries.removeIf { it.value.uuid == event.playerId }
        arbiter.clear(event.playerId)
        BalloonManager.clear(event.playerId)
    }

    @EventSubscribe
    fun onVoiceDisconnected(@Suppress("UNUSED_PARAMETER") event: UdpClientClosedEvent) {
        buffers.clear()
        arbiter.clearAll()
        BalloonManager.clearAll()
    }

    private fun submit(utt: Utterance, pcm: ShortArray) {
        if (!::sttWorker.isInitialized || sttWorker.isShutdown) return
        sttWorker.execute { process(utt.nick, utt.uuid, pcm, utt.rate) }
    }

    private fun process(nick: String, uuid: UUID?, pcm: ShortArray, rate: Int) {
        try {
            // Whisper invents stock phrases on near-silent audio, and normalization amplifies
            // breath/background noise to speech level: a chunk that never reaches the speech
            // threshold can't contain speech.
            if (AudioUtil.peak(pcm) < speechPeak()) return
            val c = config()
            val source = inputLanguage()
            val target = outputLanguage()
            val spec = speechSpec(c, source)
            stt.request(spec) // no-op unless the language/engine changed
            val route = TranslationRoute(source, target, spec.canTranslateToEnglish && c.speech.whisperTranslateToEnglish)

            val audio = AudioUtil.pcm16ToFloat(AudioUtil.resample(pcm, rate), c.audio.maxGain)
            val options = SpeechOptions(
                threads = threadsEntry?.value() ?: autoThreads(),
                greedy = when (whisperSearchEntry?.value()) { 0 -> true; 1 -> false; else -> null }
            )
            val prompt = if (spec.kind == SttClient.Spec.Kind.WHISPER) WhisperEngine.promptFor(source, c.speech.whisper) else null
            val result = stt.transcribe(audio, source, route.speechToEnglish, options, prompt) ?: return

            val spoken = if (source == Languages.AUTO) result.language else source
            val textLanguage = if (route.speechToEnglish) "en" else result.language
            if (textLanguage != Languages.AUTO && textLanguage == target) {
                display(nick, uuid, spoken, target, result.text, original = false)
                return
            }

            mt.request(translationSpec(c))
            val queuedAt = System.nanoTime()
            val staleAfter = TimeUnit.SECONDS.toNanos(c.translation.staleAfterSeconds.toLong().coerceAtLeast(1))
            mtWorker.execute {
                if (System.nanoTime() - queuedAt > staleAfter) return@execute // the moment has passed
                val translated = try {
                    mt.translate(result.text, textLanguage, target)
                } catch (e: Exception) {
                    System.err.println("$LOG translate: ${e.message}")
                    null
                }
                // No other fallback provider: show the original when the selected one can't translate.
                if (translated != null) display(nick, uuid, spoken, target, translated, original = false)
                else display(nick, uuid, textLanguage, null, result.text, original = true)
            }
        } catch (e: Exception) {
            System.err.println("$LOG ${e.message}")
        }
    }

    // ---- output ------------------------------------------------------------------------------

    private fun display(nick: String, uuid: UUID?, from: String, to: String?, text: String, original: Boolean) {
        if (printChatEntry?.value() != false) showInChat(nick, from, to, text, original)
        if (showBalloonsEntry?.value() != false) {
            val color = COLORS.getOrElse(balloonColorEntry?.value() ?: 0) { COLORS[0] }.second
            BalloonManager.addBalloon(uuid, nick, text, color, (balloonDurationEntry?.value() ?: 8) * 1000L)
        }
    }

    /** `[Nick] [RU→PT] text` — sent on the render thread. */
    private fun showInChat(nick: String, from: String, to: String?, text: String, original: Boolean) {
        val line = Component.literal("").append(Component.literal("[$nick] ").withStyle(ChatFormatting.AQUA))
        if (languageTagEntry?.value() != false) {
            val tag = if (to == null || to == from) Languages.tag(from) else "${Languages.tag(from)}→${Languages.tag(to)}"
            line.append(Component.literal("[$tag] ").withStyle(ChatFormatting.DARK_GRAY))
        }
        if (original) {
            line.append(Component.translatable("livetranslate.chat.original").withStyle(ChatFormatting.GRAY, ChatFormatting.ITALIC))
            line.append(Component.literal(" "))
        }
        line.append(Component.literal(text))
        val mc = Minecraft.getInstance()
        mc.execute { mc.player?.sendSystemMessage(line) }
    }

    private val pendingNotices = ArrayDeque<Component>()
    private val recentNotices = ConcurrentHashMap<String, Long>()

    /** Progress goes to the action bar; the rest to chat (kept until a world is loaded). */
    private fun showNotice(notice: Notice) {
        val id = notice.key + notice.args
        val now = System.currentTimeMillis()
        if (notice.kind != Notice.Kind.PROGRESS) {
            val cooldown = cfg.display.noticeCooldownSeconds * 1000L
            val last = recentNotices.put(id, now)
            if (last != null && now - last < cooldown) return
        }
        val color = when (notice.kind) {
            Notice.Kind.WARNING -> ChatFormatting.YELLOW
            else -> ChatFormatting.GRAY
        }
        val line = Component.literal("[Live Translate] ").withStyle(ChatFormatting.GRAY)
            .append(Component.translatable(notice.key, *notice.args.toTypedArray()).withStyle(color))
        val mc = Minecraft.getInstance()
        mc.execute {
            val player = mc.player
            when {
                notice.kind == Notice.Kind.PROGRESS -> if (player != null) mc.gui.hud.setOverlayMessage(line, false)
                player != null -> {
                    flushNotices()
                    player.sendSystemMessage(line)
                }
                else -> synchronized(pendingNotices) {
                    if (pendingNotices.size >= MAX_PENDING_NOTICES) pendingNotices.removeFirst()
                    pendingNotices.addLast(line)
                }
            }
        }
    }

    /** Shows notices that arrived before a world was loaded (called every client tick). */
    internal fun flushNotices() {
        val player = Minecraft.getInstance().player ?: return
        while (true) {
            val next = synchronized(pendingNotices) { pendingNotices.pollFirst() } ?: return
            player.sendSystemMessage(next)
        }
    }

    // ---- buffering ---------------------------------------------------------------------------

    private class Utterance(val nick: String, val uuid: UUID?, val rate: Int, audio: AudioConfig) {
        private fun ms(v: Int) = (rate.toLong() * v.coerceAtLeast(0) / 1000).toInt()
        val minUtteranceSamples = ms(audio.minUtteranceMs)
        private val minChunk = ms(audio.minChunkMs)
        private val pause = ms(audio.pauseMs)
        private val maxChunk = ms(audio.maxChunkMs).coerceAtLeast(rate)

        private val chunks = ArrayList<ShortArray>()
        private var total = 0
        private var silentRun = 0   // trailing consecutive silent samples

        @Synchronized
        fun append(samples: ShortArray, silencePeak: Int) {
            chunks.add(samples.copyOf())
            total += samples.size
            val trailing = AudioUtil.trailingSilenceSamples(samples, silencePeak)
            silentRun = if (trailing == samples.size) silentRun + trailing else trailing
        }

        /**
         * Returns the buffered PCM (and resets) once enough audio has piled up AND the speaker
         * paused, or when the hard cap is reached — else null.
         */
        @Synchronized
        fun takeReadyChunk(): ShortArray? {
            val ready = total >= maxChunk || (total >= minChunk && silentRun >= pause)
            return if (ready) drain() else null
        }

        @Synchronized
        fun drain(): ShortArray {
            val out = ShortArray(total)
            var i = 0
            for (c in chunks) {
                System.arraycopy(c, 0, out, i, c.size)
                i += c.size
            }
            chunks.clear()
            total = 0
            silentRun = 0
            return out
        }
    }
}
