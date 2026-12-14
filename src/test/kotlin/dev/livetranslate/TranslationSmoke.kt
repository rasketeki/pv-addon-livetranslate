package dev.livetranslate

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Explicit developer check with the real models (never part of `test`):
 *
 *     .\gradlew.bat translationSmoke "-PsmokeArgs=path\to\russian.wav cpu"
 *
 * Downloads into the shared model folder, transcribes the WAV with GigaAM (if given), loads and
 * frees Whisper, then translates Russian → Portuguese with the embedded LLM (GPU unless "cpu").
 */
object TranslationSmoke {
    /** The Windows console mangles Cyrillic, so everything is also written as UTF-8 here. */
    private val report = File("build/translation-smoke.txt").apply { parentFile.mkdirs(); writeText("") }

    private fun println(line: String) {
        kotlin.io.println(line)
        report.appendText(line + "\n", Charsets.UTF_8)
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val wav = args.firstOrNull { it.endsWith(".wav", ignoreCase = true) }?.let(::File)
        val gpu = args.none { it.equals("cpu", ignoreCase = true) }
        val cfg = LiveTranslateConfig()
        val catalog = Catalog.builtIn()
        val sink = NoticeSink { if (it.kind != Notice.Kind.PROGRESS || it.key != "livetranslate.status.downloading") println("  · ${it.key} ${it.args}") }
        val engines = Engines({ cfg }, { catalog }, sink)
        println("Models: ${engines.store().root}")

        var heard: String? = null
        val giga = engines.speech(SttClient.Spec(SttClient.Spec.Kind.GIGAAM, cfg.speech.gigaamModel))
        giga.use {
            if (wav != null) {
                val (pcm, rate) = readWav(wav)
                val audio = AudioUtil.pcm16ToFloat(AudioUtil.resample(pcm, rate), cfg.audio.maxGain)
                val start = System.nanoTime()
                val result = checkNotNull(giga.transcribe(audio, "ru", false, SpeechOptions(autoThreads(), null))) { "GigaAM recognized nothing" }
                val ms = (System.nanoTime() - start) / 1_000_000
                println("GigaAM (${"%.1f".format(audio.size / 16_000.0)} s of audio, $ms ms): ${result.text}")
                heard = result.text
                check(result.text.any { it in 'Ѐ'..'ӿ' }) { "expected Cyrillic text" }
            } else {
                println("GigaAM loaded (pass a .wav to transcribe).")
            }
        }

        engines.speech(SttClient.Spec(SttClient.Spec.Kind.WHISPER, "base")).use { println("Whisper base loaded and released.") }

        val mt = engines.translation(MtClient.Spec(MtClient.Spec.Kind.EMBEDDED, cfg.translation.embedded.model, gpu))
        mt.use {
            println("Translator: ${mt.label}")
            val warm = System.nanoTime()
            mt.warmUp()
            println("Warm-up: ${(System.nanoTime() - warm) / 1_000_000} ms")
            runCatching { net.ladenthin.llama.LlamaModel.getLlamaCppBuildInfo() }.getOrNull()?.let { println("llama.cpp: $it") }
            for (ru in listOf(
                "Привет! Как дела?",
                "Сзади тебя крипер, беги быстрее!",
                "Пойдём в шахту, мне нужны алмазы и незерит.",
                "Не трогай мой сундук, там всё моё.",
                "У меня кирка сломалась, дай железо, пожалуйста.",
                "Жители в деревне продают зачарованные книги."
            ) + listOfNotNull(heard)) {
                val start = System.nanoTime()
                val pt = TranslationPrompt.clean(mt.translate(ru, "ru", "pt"), ru, cfg.translation.embedded.stop, cfg.translation.maxOutputRatio)
                println("  $ru  →  $pt (${(System.nanoTime() - start) / 1_000_000} ms)")
                check(pt.any { it in 'a'..'z' } && pt.none { it in 'Ѐ'..'ӿ' }) { "Expected Portuguese text, got: $pt" }
            }
        }
    }

    /** 16-bit PCM WAV (mono or stereo) → mono samples + rate. */
    private fun readWav(file: File): Pair<ShortArray, Int> {
        val b = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        require(b.getInt(0) == 0x46464952 && b.getInt(8) == 0x45564157) { "not a RIFF/WAVE file" }
        var pos = 12
        var channels = 1
        var rate = 16_000
        while (pos + 8 <= b.limit()) {
            val id = String(ByteArray(4) { b.get(pos + it) }, Charsets.US_ASCII)
            val size = b.getInt(pos + 4)
            if (id == "fmt ") {
                require(b.getShort(pos + 8).toInt() == 1 && b.getShort(pos + 22).toInt() == 16) { "only 16-bit PCM is supported" }
                channels = b.getShort(pos + 10).toInt()
                rate = b.getInt(pos + 12)
            } else if (id == "data") {
                val samples = ShortArray(size / 2) { b.getShort(pos + 8 + it * 2) }
                return AudioUtil.toMono(samples, channels == 2) to rate
            }
            pos += 8 + size + (size and 1)
        }
        error("no data chunk")
    }
}
