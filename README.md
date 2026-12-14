# Plasmo Voice — Live Translate

Перевод голосового чата Plasmo Voice в реальном времени. Профиль по умолчанию — **русский → бразильский португальский**.

```text
Plasmo Voice → PCM (любая частота сервера, моно/стерео) → 16 кГц
    → распознавание: GigaAM v4 (русский) | Whisper (другие языки) | API
    → перевод LLM: TranslateGemma 4B внутри игры (GPU/Vulkan или CPU) | OpenAI-совместимый API
    → чат / облака над головой говорящего
```

- **Распознавание русского — GigaAM v4** (Сбер, MIT). Среди открытых моделей у неё лучший WER на
  русском, она сама ставит пунктуацию и работает через ONNX Runtime на CPU: 15 с речи распознаются примерно за 0,5 с.
- **Whisper** (tiny/base/small/large-v3-turbo) — для остальных языков или если выбрать его вручную.
- **Перевод — LLM TranslateGemma 4B** (Google, специально обучена переводу) прямо в процессе Minecraft. На видеокарте
  (Vulkan, Windows/Linux x64) фраза переводится примерно за 0,3–0,6 с. Если GPU недоступен, используется CPU.
- Вместо встроенных моделей можно подключить **любой OpenAI-совместимый API**: Ollama, LM Studio, OpenRouter, OpenAI, Groq…

## Установка

Нужны Minecraft 26.2, Fabric Loader, **Fabric API**, **Fabric Language Kotlin** (≥ 1.13), **Plasmo Voice** ≥ 2.1
(собрано с API 2.2.1) и Java 25.

1. Скопируйте `build/libs/pv-addon-livetranslate-1.1.0.jar` в папку `mods`.
2. Запустите игру и зайдите на сервер. Модели загружаются в фоне, прогресс виден над хотбаром.
3. Дождитесь сообщений «Распознавание речи готово» и «Переводчик готов».
4. Настройки: Plasmo Voice → Addons → Live Translate.

Загружается один раз, в `%USERPROFILE%\.livetranslate` (`~/.livetranslate` в Linux/macOS). Папка общая для всех лаунчеров.

| Файл | Размер | Когда |
|---|---|---|
| GigaAM v4 E2E CTC INT8 | ~247 МБ | входной язык русский (режим «Авто») |
| TranslateGemma 4B Q4_K_M | ~2,49 ГБ | встроенный переводчик |
| llama.cpp с Vulkan | ~24 МБ | «Переводчик на GPU» включён (Windows/Linux x64) |
| Whisper base q5_1 | ~60 МБ | другие языки или Whisper выбран вручную |

Каждый файл закреплён по URL, размеру и SHA-256. Прерванная загрузка продолжается с того же места,
а повреждённый файл никогда не загружается. Проверенный файл больше не хешируется при каждом запуске.

**Конфиденциальность.** Встроенные модели работают полностью локально: аудио и текст не покидают компьютер,
сеть нужна только для разовой загрузки весов. Если выбрать API, текст (перевод) или аудио (распознавание) отправляется
на указанный адрес, и мод предупреждает об этом в чате при загрузке движка. Ключи API можно хранить в переменных окружения.

## Меню

| Параметр | Описание |
|---|---|
| Входной / выходной язык | По умолчанию русский → португальский (Бразилия). Фиксированный язык надёжнее автоопределения. |
| Распознавание речи | Авто (GigaAM для русского, Whisper для остальных) / GigaAM / Whisper / API |
| Модель Whisper, стратегия, потоки CPU | Только для Whisper. По умолчанию используется половина ядер. |
| Переводчик | Встроенная LLM / LLM API |
| Переводчик на GPU | Vulkan; переключение GPU↔CPU вступает в силу после перезапуска игры |
| Чат, метка языка, облака, длительность, цвет | Как показывать перевод. Строка чата: `[Ник] [RU→PT] текст` |
| Чувствительность к речи | Порог громкости, с которого фраза отправляется на распознавание |

Если перевод не удался или переводчик ещё загружается, показывается исходный текст с пометкой «(оригинал)».

## Расширенная настройка: `config/livetranslate.json`

Файл создаётся при первом запуске со всеми значениями по умолчанию. Изменения применяются сами, перезапуск не нужен.
Если в файле ошибка, мод сохранит его как `livetranslate.json.broken`, сообщит об этом и запустится со значениями по умолчанию.

Основные разделы:

- `speech` — `gigaamLanguages`, фильтр галлюцинаций (`hallucinations`), параметры Whisper (`beamSize`, `noSpeechThreshold`,
  `initialPrompts` по языкам, `modelPath`), API распознавания (`speech.api`).
- `translation` — инструкция LLM (`instruction`, плейсхолдеры `{source}`, `{target}`, `{source_code}`, `{target_code}`,
  `{context}`, `{text}`), контекст (`context`), глоссарий (`glossary`), встроенная модель (`embedded`: `model`/`modelPath`,
  `contextSize`, `gpuLayers`, `threads`, `chatTemplate`…), API (`api`).
- `audio` — длина фраз и паузы, пороги громкости. `display` — облака и уведомления. `download` — повторы и тайм-ауты.
- `modelsDir` — папка моделей. `catalogFile` — свой каталог моделей, который дополняет или заменяет встроенный
  `livetranslate/catalog.json` (формат тот же: URL, размер, SHA-256).

**Глоссарий.** Термины Minecraft LLM иногда переводит буквально: «незерит» становится «níquel», «сундук» — «caixa».
Поэтому в промпт добавляется строка контекста и термины из глоссария, которые встретились во фразе.
Ключ — пара языков, слева основа слова в нижнем регистре: она совпадает с началом слова, так что `алмаз` найдёт и «алмазы».

```json
"glossary": {
  "ru-pt": { "незерит": "netherita", "сундук": "baú", "кирк": "picareta" }
}
```

**Перевод через Ollama** (Переводчик → LLM API; модель: `ollama pull translategemma:4b`):

```json
"translation": { "api": { "baseUrl": "http://localhost:11434/v1", "model": "translategemma:4b" } }
```

**Через облачный API** (OpenRouter, OpenAI…): укажите `baseUrl` и `model` провайдера, а ключ задайте в переменной окружения
`LIVETRANSLATE_LLM_API_KEY` (или в поле `apiKey`). Для универсальных чат-моделей можно задать `systemPrompt`.

**Распознавание через API** (Распознавание речи → API). По умолчанию используется Groq `whisper-large-v3-turbo`,
ключ задаётся в `LIVETRANSLATE_STT_API_KEY`. Подойдёт любой сервер с `/audio/transcriptions`.

| Свойство JVM / переменная | Назначение |
|---|---|
| `-Dlivetranslate.models.dir`, `LIVETRANSLATE_MODELS_DIR` | Папка моделей (если `modelsDir` пуст) |
| `-Dlivetranslate.whisper.dir`, `LIVETRANSLATE_WHISPER_DIR` | Дополнительная папка с файлами Whisper |
| `-Dlivetranslate.whisper.model=small` | Модель Whisper поверх выбора в меню |
| `-Dlivetranslate.whisper.model.path=...` | Явный GGML-файл Whisper |
| `-Dnet.ladenthin.llama.lib.path=...` | Своя сборка `jllama` (CUDA и т.п.); тогда мод не скачивает Vulkan-сборку |

Файлы Whisper из прошлых версий (`ggml-*.bin` в папке моделей или `<gameDir>/livetranslate`) используются повторно.

## Разработка

Нужен JDK 25.

```powershell
.\gradlew.bat build
```

Обычные тесты не скачивают модели. Они проверяют аудио (ресемплинг, моно, mel-спектрограмму), загрузку
(докачку, SHA-256, пути), промпты и защиту от инъекций, очистку ответа, глоссарий, переключение движков, API-клиент
и облака. Проверка на реальных моделях (скачивает их в общую папку моделей):

```powershell
.\gradlew.bat translationSmoke "-PsmokeArgs=C:\путь\к\русской_речи.wav"
```

Команда распознаёт WAV (16 бит PCM) через GigaAM, загружает и освобождает Whisper base, а затем переводит несколько фраз
RU→PT встроенной LLM на GPU (добавьте `cpu` в `smokeArgs`, чтобы проверить CPU). Результат также пишется в UTF-8
в `build/translation-smoke.txt`. Полноценный тест в Minecraft это не заменяет.

Если Gradle в Windows падает с `Unable to establish loopback connection`:

```powershell
New-Item -ItemType Directory -Force build/tmp | Out-Null
$env:JAVA_TOOL_OPTIONS = "-Djdk.net.unixdomain.tmpdir=$PWD\build\tmp"
.\gradlew.bat build --no-daemon
```

Ссылки: [GigaAM](https://github.com/salute-developers/GigaAM) ([ONNX](https://huggingface.co/istupakov/gigaam-v4-onnx),
[сравнение STT для русского](https://github.com/vakovalskii/stt-ru-benchmark)),
[TranslateGemma](https://huggingface.co/google/translategemma-4b-it) ([GGUF](https://huggingface.co/mradermacher/translategemma-4b-it-GGUF)),
[java-llama.cpp](https://github.com/bernardladenthin/java-llama.cpp), [ONNX Runtime](https://onnxruntime.ai),
[модели Whisper](https://huggingface.co/ggerganov/whisper.cpp).
