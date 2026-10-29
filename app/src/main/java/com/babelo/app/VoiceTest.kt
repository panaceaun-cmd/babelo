package com.babelo.app

import android.content.Context

/** "Check voice" button: speaks a test phrase with the chosen voice, independent of the translation pipeline. */
object VoiceTest {
    suspend fun run(ctx: Context, lang: String): String {
        Engines.initTts(ctx)
        val text = when (lang) { "ru" -> "Привет! Это проверка голоса Babelo."; "en" -> "Hello! This is a Babelo voice test."
            else -> "Hello! This is a Babelo voice test." }
        val a = Engines.tts.synth(text, lang)
        val dub = DubPlayer(ctx.applicationContext)
        dub.write(a); dub.finish()
        return "Проверка: ${a.src}, ${a.rate} Гц, ${a.pcm.size * 10 / a.rate / 10.0} с, пик ${peakOf(a)} из 32767. Вы слышали голос?"
    }
}
