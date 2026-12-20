package com.babelo.app

import android.content.Context
import android.media.AudioManager

/**
 * Silences the ORIGINAL sound while the translation speaks.
 * The translation plays on its own stream (alarm/communication), so the media stream can be set to 0.
 * The old levels are saved to settings first, so they are always restored (even after a crash, see App).
 */
object Duck {
    fun apply(ctx: Context) {
        val ch = Cfg.dubChannel(ctx)
        if (ch == 0) return                                   // media channel: same stream as the original, cannot be separated
        if (Route.best(ctx) != null) return                   // гарнитура: перевод идёт как медиа, заглушать медиа нельзя — не будет слышно
        val am = ctx.getSystemService(AudioManager::class.java); val sp = Cfg.p(ctx)
        if (!sp.contains("muted_vol")) {
            sp.edit().putInt("muted_vol", am.getStreamVolume(AudioManager.STREAM_MUSIC)).commit()
            runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0) }
        }
        if (ch == 1 && !sp.contains("saved_alarm")) {         // "Громкость перевода" sets the alarm-stream level
            sp.edit().putInt("saved_alarm", am.getStreamVolume(AudioManager.STREAM_ALARM)).commit()
            val max = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            val lvl = Math.round(max * (Cfg.dubVolPct(ctx) / 100f).coerceIn(0.1f, 1f)).coerceAtLeast(1)
            runCatching { am.setStreamVolume(AudioManager.STREAM_ALARM, lvl, 0) }
        }
    }

    fun restore(ctx: Context) {
        val am = ctx.getSystemService(AudioManager::class.java); val sp = Cfg.p(ctx)
        if (sp.contains("muted_vol")) {
            runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, sp.getInt("muted_vol", 0), 0) }
            sp.edit().remove("muted_vol").commit()
        }
        if (sp.contains("saved_alarm")) {
            runCatching { am.setStreamVolume(AudioManager.STREAM_ALARM, sp.getInt("saved_alarm", 0), 0) }
            sp.edit().remove("saved_alarm").commit()
        }
    }
}
