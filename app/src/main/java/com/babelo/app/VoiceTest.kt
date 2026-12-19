package com.babelo.app

import android.content.Context

/** "Check voice" button: speaks a test phrase exactly the way the translation does (same voice, same channel). */
object VoiceTest {
    suspend fun run(ctx: Context, lang: String): String {
        Engines.initTts(ctx)
        val text = when (lang) { "ru" -> "Привет! Это проверка голоса Super Translation Panacea."; else -> "Hello! This is a Super Translation Panacea voice test." }
        Duck.apply(ctx)
        try {
            if (Engines.isSystemVoice(ctx, lang)) {
                Engines.speakSystem(ctx, text, lang)
                return "Проверка: системный голос произнёс фразу (звук: ${listOf("медиа", "будильник", "связь")[Cfg.dubChannel(ctx).coerceIn(0, 2)]}). Вы слышали голос?"
            }
            val a = Engines.tts.synth(text, lang)
            val dub = DubPlayer(ctx.applicationContext)
            dub.write(a); dub.finish()
            return "Проверка: ${a.src}, ${a.rate} Гц, ${a.pcm.size * 10 / a.rate / 10.0} с, пик ${peakOf(a)} из 32767. Вы слышали голос?"
        } finally { Duck.restore(ctx) }
    }
}
