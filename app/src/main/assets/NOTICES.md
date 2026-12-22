Лицензии, источники и условия — Super Translation Panacea (Android)

Справочный документ, а не юридическая консультация. Программа бесплатна. Код и оформление принадлежат автору (panaceaun-cmd).

1. МОДЕЛИ (скачиваются один раз)
• Whisper (OpenAI, лицензия MIT) в формате sherpa-onnx — распознавание речи офлайн.
• Голоса Piper через sherpa-onnx — офлайн-озвучка. У каждого голоса своя лицензия (чаще CC0, MIT, CC-BY); смотрите карточку голоса на huggingface.co/rhasspy/piper-voices.
• Tesseract tessdata_fast (Apache-2.0) — распознавание текста на экране. Копии лежат в собственном хранилище: github.com/panaceaun-cmd/babelo-windows/releases/tag/models-v1 (программа берёт копию первой, оригинал — вторым).
• Google ML Kit Translate / Language ID — офлайн-перевод ScreenTranslator. Это сервис Google: языковые пакеты скачиваются с серверов Google, условия — Google ML Kit / Google APIs Terms of Service (не свободная лицензия).

2. БИБЛИОТЕКИ
AndroidX, Kotlin, kotlinx.coroutines, Apache Commons Compress, Tesseract4Android, Tesseract, sherpa-onnx — Apache License 2.0 (https://www.apache.org/licenses/LICENSE-2.0). Каждая библиотека принадлежит своим авторам; уведомления об авторских правах — в их репозиториях.
Полный список библиотек Windows-версии с текстами лицензий: github.com/panaceaun-cmd/babelo-windows (файл THIRD_PARTY_LICENSES.txt в программе).

3. ВНЕШНИЕ СЕРВИСЫ (только онлайн-режим)
• Google Translate, адрес translate.googleapis.com (client=gtx) — неофициальный бесплатный доступ, Google может его ограничить или закрыть.
• Google Speech (speech-api v2) с общедоступным ключом — неофициальный доступ, не гарантируется Google.
• Microsoft Edge Translate — неофициальный доступ.
• LanguageTool (api.languagetool.org) — бесплатный публичный API с ограничениями.
• GitHub (обновления, хранилище моделей), Hugging Face и k2-fsa/sherpa-onnx на GitHub (оригинальные источники моделей и голосов).
Офлайн-режим эти сервисы не использует, когда нужные модели уже скачаны.

4. ТОРГОВЫЕ МАРКИ
Google, Microsoft, Android, YouTube, Whisper и другие названия принадлежат их владельцам и упомянуты только для описания совместимости. Программа с этими компаниями не связана.

5. ЧЕСТНО О ЗАВИСИМОСТЯХ
Офлайн-перевод на Android сейчас зависит от Google ML Kit (скачивание языковых пакетов). Полностью независимый вариант потребует отдельной модели в собственном хранилище.
