# Super Translation Panacea test build
Build: push to GitHub, Actions builds app-debug.apk (see .github/workflows/build.yml). Whisper small, Piper ru/en, ML Kit translation.
Models are downloaded in-app (button 0). Tap the floating globe or use the 3-finger pinch to toggle translation.

## Общая база для всех направлений (Video Translation, Subtitle Voice и будущие)
Новые направления подключаются к общим модулям, а не пишут своё:
- `Cfg.offline()` — один режим «Онлайн / Офлайн» на всё приложение (по умолчанию онлайн).
- `Online` — онлайн-распознавание речи и перевод (Google); `FallbackStt` / `FallbackTranslator` — переход на локальные модели, если онлайн не отвечает.
- `ModelStore` — общая база моделей: Whisper, голоса Piper на все языки (каталог из релиза sherpa-onnx), загрузка при выборе.
- `Hardware` — подбор модели под телефон; предупреждение, если выбрана более тяжёлая.
- `Route` + `DubPlayer` — вывод звука: Bluetooth-гарнитура и наушники подключаются автоматически, громкость перевода общая.
- `Theme` — стили и тёмный режим.
