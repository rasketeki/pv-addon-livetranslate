package dev.livetranslate

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Advanced settings, stored in `config/livetranslate.json`. Everything that used to be a
 * constant in the code (thresholds, prompts, endpoints, limits, hallucination filters…)
 * lives here. Quick options (languages, engines, toggles) are in the Plasmo Voice menu.
 *
 * The file is rewritten after loading so that new options appear with their defaults;
 * unknown keys are ignored, and `//` comments are accepted.
 */
class LiveTranslateConfig {
    /** Folder for all downloaded models. Empty = `LIVETRANSLATE_MODELS_DIR` or `~/.livetranslate`. */
    var modelsDir: String = ""
    /** Optional JSON with extra/overriding catalog entries (same format as the built-in catalog.json). */
    var catalogFile: String = ""
    var speech = SpeechConfig()
    var translation = TranslationConfig()
    var audio = AudioConfig()
    var display = DisplayConfig()
    var download = DownloadConfig()
}

class SpeechConfig {
    /** Catalog id of the GigaAM model used for Russian. */
    var gigaamModel: String = "gigaam-v4-e2e-ctc"
    /** Languages that "Auto" sends to GigaAM instead of Whisper. */
    var gigaamLanguages: MutableList<String> = mutableListOf("ru")
    /** Use Whisper's own X→English translation when the output language is English. */
    var whisperTranslateToEnglish: Boolean = true
    var whisper = WhisperConfig()
    var api = SpeechApiConfig()
    /** Max queued speech chunks; older ones are dropped under load. */
    var queueSize: Int = 8
    /**
     * Phrases Whisper invents on silence/noise (subtitle credits, "thanks for watching"…).
     * A result that is only made of these is discarded. Case-insensitive.
     */
    var hallucinations: MutableList<String> = mutableListOf(
        "Продолжение следует",
        "Субтитры сделал DimaTorzok",
        "Субтитры создавал DimaTorzok",
        "DimaTorzok",
        "Редактор субтитров А.Синецкая",
        "Корректор А.Кулакова",
        "Редактор субтитров",
        "Субтитры подготовлены",
        "Спасибо за просмотр",
        "Подписывайтесь на канал",
        "Ставьте лайки",
        "Thank you for watching",
        "Thanks for watching",
        "Please subscribe",
        "Amara.org",
        "Legendas pela comunidade",
        "Obrigado por assistir",
        "Untertitel im Auftrag des ZDF",
        "Sous-titres réalisés par"
    )
}

class WhisperConfig {
    /** Explicit GGML file; empty = catalog model chosen in the menu. */
    var modelPath: String = ""
    var beamSize: Int = 5
    /** Smaller beam for the slow models (small/large) to stay close to real time. */
    var beamSizeLargeModels: Int = 3
    var noSpeechThreshold: Float = 0.6f
    /** Whisper misbehaves on very short input: pad chunks with silence up to this length. */
    var minAudioMs: Int = 1300
    var useInitialPrompt: Boolean = true
    /** Vocabulary hint per input language (never used with auto-detect: it would bias detection). */
    var initialPrompts: MutableMap<String, String> = linkedMapOf(
        "en" to "Minecraft game chat: creeper, zombie, enderman, netherite, diamond, redstone.",
        "pt" to "Conversa de jogo Minecraft: creeper, zumbi, enderman, netherita, diamante, redstone.",
        "es" to "Chat de juego Minecraft: creeper, zombi, enderman, netherita, diamante, redstone.",
        "fr" to "Chat de jeu Minecraft : creeper, zombie, enderman, netherite, diamant, redstone.",
        "de" to "Minecraft-Spielchat: Creeper, Zombie, Enderman, Netherit, Diamant, Redstone.",
        "it" to "Chat di gioco Minecraft: creeper, zombie, enderman, netherite, diamante, redstone.",
        "ru" to "Чат игры Майнкрафт: крипер, зомби, эндермен, незерит, алмаз, редстоун.",
        "nl" to "Minecraft spelchat: creeper, zombie, enderman, netherite, diamant, redstone.",
        "pl" to "Czat gry Minecraft: creeper, zombie, enderman, netheryt, diament, redstone.",
        "tr" to "Minecraft oyun sohbeti: creeper, zombi, enderman, netherite, elmas, redstone.",
        "uk" to "Чат гри Майнкрафт: кріпер, зомбі, ендермен, незерит, алмаз, редстоун.",
        "ja" to "マインクラフトのゲームチャット：クリーパー、ゾンビ、エンダーマン、ネザライト、ダイヤモンド、レッドストーン。",
        "zh" to "我的世界游戏聊天：苦力怕，僵尸，末影人，下界合金，钻石，红石。",
        "ko" to "마인크래프트 게임 채팅: 크리퍼, 좀비, 엔더맨, 네더라이트, 다이아몬드, 레드스톤.",
        "ar" to "محادثة لعبة ماين كرافت: كريبر، زومبي، أندرمان، نيثريت، ألماس، ريدستون."
    )
}

/** Any OpenAI-compatible `/audio/transcriptions` endpoint (OpenAI, Groq, speaches/faster-whisper-server…). */
class SpeechApiConfig {
    var baseUrl: String = "https://api.groq.com/openai/v1"
    var model: String = "whisper-large-v3-turbo"
    /** Key written here, or read from the environment variable named in [apiKeyEnv]. */
    var apiKey: String = ""
    var apiKeyEnv: String = "LIVETRANSLATE_STT_API_KEY"
    var timeoutSeconds: Int = 20
    var extraHeaders: MutableMap<String, String> = linkedMapOf()
}

class TranslationConfig {
    var embedded = EmbeddedLlmConfig()
    var api = LlmApiConfig()
    /**
     * Instruction given to the LLM. Placeholders: {source}, {source_code}, {target},
     * {target_code}, {context}, {text}. The default is TranslateGemma's own prompt, which also works
     * well with general-purpose chat models.
     */
    var instruction: String =
        "You are a professional {source} ({source_code}) to {target} ({target_code}) translator. " +
            "Your goal is to accurately convey the meaning and nuances of the original {source} text " +
            "while adhering to {target} grammar, vocabulary, and cultural sensitivities.\n{context}" +
            "Produce only the {target} translation, without any additional explanations or commentary. " +
            "Please translate the following {source} text into {target}:\n\n\n{text}"
    /**
     * Inserted at {context} in [instruction], together with the glossary terms found in the
     * sentence. Supports {source}/{target} placeholders. Empty disables it.
     */
    var context: String =
        "The text is a speech-to-text transcript of players talking in Minecraft voice chat. " +
            "Use the names {target}-speaking Minecraft players use for blocks, items and mobs."
    /**
     * Fixed term translations per "source-target" language pair. Keys are lowercase word
     * stems matched at the start of a word ("алмаз" also matches "алмазы"); only terms that
     * occur in the sentence are sent to the model.
     */
    var glossary: MutableMap<String, MutableMap<String, String>> = linkedMapOf(
        "ru-pt" to linkedMapOf(
            "крипер" to "creeper",
            "эндермен" to "enderman",
            "визер" to "Wither",
            "незерит" to "netherita",
            "незер" to "Nether",
            "сундук" to "baú",
            "верстак" to "bancada de trabalho",
            "печк" to "fornalha",
            "печь" to "fornalha",
            "кирк" to "picareta",
            "обсидиан" to "obsidiana",
            "редстоун" to "redstone",
            "жител" to "aldeão",
            "зомби" to "zumbi",
            "скелет" to "esqueleto",
            "зель" to "poção",
            "спавн" to "spawn"
        )
    )
    /** Translations that would show up later than this are dropped (the moment has passed). */
    var staleAfterSeconds: Int = 15
    var cacheSize: Int = 200
    var queueSize: Int = 4
    /** Reject outputs longer than input × ratio + 100 chars (runaway generation). */
    var maxOutputRatio: Int = 4
}

class EmbeddedLlmConfig {
    /** Catalog id of the GGUF model. */
    var model: String = "translategemma-4b"
    /** Explicit GGUF file; overrides [model]. */
    var modelPath: String = ""
    /** Wraps the instruction in the model's chat format ({prompt} placeholder). */
    var chatTemplate: String = "<start_of_turn>user\n{prompt}<end_of_turn>\n<start_of_turn>model\n"
    var stop: MutableList<String> = mutableListOf("<end_of_turn>", "<start_of_turn>")
    /** Tokens of the chat format a player could try to inject; removed from recognized text. */
    var reservedTokens: MutableList<String> = mutableListOf("<bos>", "<eos>", "<start_of_turn>", "<end_of_turn>")
    var contextSize: Int = 2048
    var batchSize: Int = 256
    var microBatchSize: Int = 128
    /** 0 = automatic (half of the CPU threads, at most 8). */
    var threads: Int = 0
    /** Layers offloaded to the GPU when "Translator on GPU" is on (99 = all). */
    var gpuLayers: Int = 99
    var maxTokens: Int = 256
    var temperature: Float = 0f
    var timeoutSeconds: Int = 45
}

/**
 * Any OpenAI-compatible `/chat/completions` endpoint: Ollama (default, local GPU),
 * LM Studio, llama.cpp server, OpenRouter, OpenAI, Gemini, DeepSeek, Groq…
 */
class LlmApiConfig {
    var baseUrl: String = "http://localhost:11434/v1"
    var model: String = "translategemma:4b"
    var apiKey: String = ""
    var apiKeyEnv: String = "LIVETRANSLATE_LLM_API_KEY"
    /** Optional system message; the instruction above is sent as the user message. */
    var systemPrompt: String = ""
    var temperature: Double = 0.1
    var maxTokens: Int = 512
    var timeoutSeconds: Int = 30
    var extraHeaders: MutableMap<String, String> = linkedMapOf()
}

class AudioConfig {
    /** Leftover audio shorter than this is ignored when a speaker stops. */
    var minUtteranceMs: Int = 400
    /** A pause only splits the speech after at least this much audio. */
    var minChunkMs: Int = 900
    /** Quiet time that counts as a sentence boundary. */
    var pauseMs: Int = 350
    /** Hard cap: long speech is flushed every this many ms. */
    var maxChunkMs: Int = 6000
    /** Peak level for "speech sensitivity" 1 (ignores quiet sound) … 10 (very sensitive). */
    var speechPeakAtMinSensitivity: Int = 1500
    var speechPeakAtMaxSensitivity: Int = 150
    /** Silence threshold as a fraction of the speech threshold. */
    var silenceRatio: Double = 0.67
    /** Far players arrive quiet: normalize volume, but never amplify more than this. */
    var maxGain: Float = 20f
}

class DisplayConfig {
    var balloonMaxLineLength: Int = 40
    var balloonMaxLines: Int = 8
    /** Vertical gap between balloon lines, in blocks. */
    var balloonLineSpacing: Float = 0.35f
    /** Identical status lines are not repeated within this many seconds. */
    var noticeCooldownSeconds: Int = 30
}

class DownloadConfig {
    var attempts: Int = 3
    var connectTimeoutSeconds: Int = 15
    /** A download that makes no progress for this long is retried (and resumed). */
    var stallTimeoutSeconds: Int = 60
}

/** Loads/saves [LiveTranslateConfig]; never throws — a broken file falls back to defaults. */
class ConfigStore(private val file: File) {
    /** Problem found while reading the file, if any (shown to the player once). */
    @Volatile var lastError: String? = null
        private set

    fun load(): LiveTranslateConfig {
        lastError = null
        if (!file.isFile) return LiveTranslateConfig().also { save(it) }
        return try {
            val cfg = Json.mapper.readValue(file, LiveTranslateConfig::class.java) ?: LiveTranslateConfig()
            save(cfg) // add options introduced by newer versions
            cfg
        } catch (e: Exception) {
            lastError = e.message?.lineSequence()?.firstOrNull() ?: e.javaClass.simpleName
            System.err.println("[LiveTranslate] cannot read ${file.name}: $lastError — using defaults")
            // Keep the user's file as a backup instead of overwriting their edits.
            runCatching {
                Files.copy(file.toPath(), File(file.parentFile, "${file.name}.broken").toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            LiveTranslateConfig()
        }
    }

    fun save(cfg: LiveTranslateConfig) {
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            Json.mapper.writeValue(tmp, cfg)
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (e: Exception) {
            System.err.println("[LiveTranslate] cannot write ${file.name}: ${e.message}")
        }
    }
}

/** Resolves an API key: the value written in the config wins, else the named environment variable. */
internal fun resolveApiKey(apiKey: String, apiKeyEnv: String): String =
    apiKey.trim().ifEmpty { apiKeyEnv.trim().takeIf { it.isNotEmpty() }?.let { System.getenv(it) }?.trim().orEmpty() }
