package com.babelo.app

import android.content.Context
import android.media.AudioManager

/** «Проверить голос»: произносит тестовую фразу тем же голосом, что и перевод. Играет через собственный AudioTrack — слышно и в динамике, и в гарнитуре. */
object VoiceTest {
    suspend fun run(ctx: Context, lang: String): String {
        Engines.initTts(ctx)
        val text = when (lang) { "ru" -> "Привет! Это проверка голоса Super Translation Panacea."; "es" -> "¡Hola! Esta es una prueba de voz de Super Translation Panacea."
            else -> "Hello! This is a Super Translation Panacea voice test." }
        val am = ctx.getSystemService(AudioManager::class.java)
        val dev = Route.best(ctx)
        // громкость нужного потока не должна быть нулевой: иначе тест «молчит»
        val stream = if (dev != null || Cfg.dubChannel(ctx) == 0) AudioManager.STREAM_MUSIC
                     else if (Cfg.dubChannel(ctx) == 1) AudioManager.STREAM_ALARM else AudioManager.STREAM_VOICE_CALL
        val old = am.getStreamVolume(stream); val max = am.getStreamMaxVolume(stream)
        var raised = false
        if (old * 100 < max * 40) { runCatching { am.setStreamVolume(stream, (max * 0.6).toInt().coerceAtLeast(1), 0); raised = true } }
        try {
            val a = try {
                if (Engines.isSystemVoice(ctx, lang)) Engines.sysSynth(ctx, text, lang) else Engines.tts.synth(cleanTts(text), lang)
            } catch (e: Exception) {
                if (!Engines.isSystemVoice(ctx, lang)) throw e
                Engines.speakSystem(ctx, text, lang)                       // запасной путь: системный голос играет сам
                return "Проверка: системный голос произнёс фразу напрямую. Звук: ${Route.name(dev)}. Вы слышали голос?"
            }
            val dub = DubPlayer(ctx.applicationContext)
            dub.write(a); dub.finish()
            val info = Cfg.p(ctx).getString("dub_info", "") ?: ""
            return "Проверка: ${a.src}, ${a.rate} Гц, ${a.pcm.size * 10 / a.rate / 10.0} с, пик ${peakOf(a)} из 32767. Звук идёт на: ${Route.name(dev)}." +
                (if (raised) " Громкость была тихой — я её поднял." else "") + " Вы слышали голос?\n" + info
        } finally { if (raised) runCatching { am.setStreamVolume(stream, old, 0) } }
    }
}
