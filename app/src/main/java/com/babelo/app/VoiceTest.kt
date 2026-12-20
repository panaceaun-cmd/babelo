package com.babelo.app

import android.content.Context
import android.media.AudioManager

/**
 * «Проверить голос»: фраза звучит по очереди на трёх каналах (будильник, связь, медиа), и каждый канал называет себя голосом.
 * Что слышно — то и выбирается в окне после проверки (канал сохраняется для перевода).
 */
object VoiceTest {
    private fun stream(ch: Int) = when (ch) { 1 -> AudioManager.STREAM_ALARM; 2 -> AudioManager.STREAM_VOICE_CALL; else -> AudioManager.STREAM_MUSIC }

    suspend fun run(ctx: Context, lang: String): String {
        Engines.initTts(ctx)
        val am = ctx.getSystemService(AudioManager::class.java)
        val dev = Route.best(ctx)
        val names = when (lang) { "ru" -> listOf("будильник", "связь", "медиа"); "es" -> listOf("alarma", "llamada", "multimedia"); else -> listOf("alarm", "call", "media") }
        val chs = if (dev != null) listOf(if (Route.isBt(dev)) 2 else 1) else listOf(1, 2, 0)   // Bluetooth: канал связи гарнитуры (у A2DP громкость одна на всё)
        val report = StringBuilder("Проверка голоса. Звук на: ${Route.name(dev)}.\n")
        for ((k, ch) in chs.withIndex()) {
            val n = names[listOf(1, 2, 0).indexOf(ch)]
            val text = when (lang) { "ru" -> "Проверка голоса. Канал: $n."; "es" -> "Prueba de voz. Canal: $n."; else -> "Voice test. Channel: $n." }
            val st = stream(ch); val old = am.getStreamVolume(st); val max = am.getStreamMaxVolume(st)
            var raised = false
            if (old * 100 < max * 60) { runCatching { am.setStreamVolume(st, (max * 0.7).toInt().coerceAtLeast(1), 0); raised = true } }
            try {
                if (Engines.isSystemVoice(ctx, lang)) {                       // exactly the path translation uses: the phone's engine plays by itself
                    val prev = Cfg.dubChannel(ctx)
                    Cfg.p(ctx).edit().putInt("dub_ch", ch).commit()
                    try { Engines.speakSystem(ctx, text, lang) } finally { Cfg.p(ctx).edit().putInt("dub_ch", prev).commit() }
                    report.append("${k + 1}) канал «$n»: системный голос произнёс фразу\n")
                } else {
                    val a = Engines.tts.synth(cleanTts(text), lang)
                    val dub = DubPlayer(ctx.applicationContext, ch)
                    dub.write(a); dub.finish(); dub.release()
                    report.append("${k + 1}) канал «$n»: Piper, ${a.pcm.size * 10 / a.rate / 10.0} с, пик ${peakOf(a)}\n")
                }
            } catch (e: Throwable) {
                report.append("${k + 1}) канал «$n»: ошибка ${e.message}\n")
            } finally { if (raised) runCatching { am.setStreamVolume(st, old, 0) } }
            kotlinx.coroutines.delay(500)
        }
        return report.toString()
    }
}
