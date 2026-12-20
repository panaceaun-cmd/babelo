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
        val am = ctx.getSystemService(AudioManager::class.java); val sp = Cfg.p(ctx)
        if (!sp.contains("muted_vol")) {
            sp.edit().putInt("muted_vol", am.getStreamVolume(AudioManager.STREAM_MUSIC)).commit()
            runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0) }
        }
        if (ch == 1 && !sp.contains("saved_alarm")) {         // "Громкость перевода" sets the alarm-stream level
            sp.edit().putInt("saved_alarm", am.getStreamVolume(AudioManager.STREAM_ALARM)).commit()
            val max = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            runCatching { am.setStreamVolume(AudioManager.STREAM_ALARM, max, 0) }   // level of the translation is set by gain (dub_vol %), the side buttons change it
        }
        if (Route.isBt(Route.best(ctx))) {                    // Bluetooth: the translation is on the call channel of the headset
            if (!sp.contains("saved_call")) sp.edit().putInt("saved_call", am.getStreamVolume(AudioManager.STREAM_VOICE_CALL)).commit()
            runCatching { am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL), 0) }
        }
        if (ch == 1) runCatching {                            // the level may have been changed meanwhile: translation must never stay silent
            val max = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            if (am.getStreamVolume(AudioManager.STREAM_ALARM) < max) am.setStreamVolume(AudioManager.STREAM_ALARM, max, 0)
        }
    }

    fun restore(ctx: Context) {
        val am = ctx.getSystemService(AudioManager::class.java); val sp = Cfg.p(ctx)
        if (sp.contains("muted_vol")) {
            runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, sp.getInt("muted_vol", 0), 0) }
            sp.edit().remove("muted_vol").commit()
        }
        if (sp.contains("saved_call")) {
            runCatching { am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, sp.getInt("saved_call", 0), 0) }
            sp.edit().remove("saved_call").commit()
        }
        if (sp.contains("saved_alarm")) {
            runCatching { am.setStreamVolume(AudioManager.STREAM_ALARM, sp.getInt("saved_alarm", 0), 0) }
            sp.edit().remove("saved_alarm").commit()
        }
    }

    /** Side volume buttons while translating: changes the translation volume (dub_vol, %) in steps of 10. Returns the new value. */
    fun step(ctx: Context, up: Boolean): Int {
        val v = Cfg.dubVolPct(ctx)
        val n = (if (up) Math.min(100, (v / 10) * 10 + 10) else Math.max(10, (Math.ceil(v / 10.0).toInt() - 1) * 10)).coerceIn(10, 100)
        Cfg.p(ctx).edit().putInt("dub_vol", n).apply()
        return n
    }
}
