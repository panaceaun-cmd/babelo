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
        if (ch == 1 && Route.isBt(Route.best(ctx)) && !Cfg.muteOrig(ctx)) {         // Bluetooth-гарнитура: громкость у A2DP одна на все потоки, поэтому «выключить оригинал громкостью» нельзя —
            duckFocus(ctx, am)                                // перевод идёт в гарнитуру как обычный звук, а плееры (YouTube, TikTok) просим приглушить оригинал
            return
        }
        if (!sp.contains("muted_vol")) {
            sp.edit().putInt("muted_vol", am.getStreamVolume(AudioManager.STREAM_MUSIC)).commit()
            runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0) }
        }
        if (ch == 1 && !sp.contains("saved_alarm")) {         // "Громкость перевода" sets the alarm-stream level
            sp.edit().putInt("saved_alarm", am.getStreamVolume(AudioManager.STREAM_ALARM)).commit()
            val max = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            runCatching { am.setStreamVolume(AudioManager.STREAM_ALARM, max, 0) }   // level of the translation is set by gain (dub_vol %), the side buttons change it
        }
        if (ch == 2 && Route.isBt(Route.best(ctx))) {         // Bluetooth: the translation is on the call channel of the headset
            if (!sp.contains("saved_call")) sp.edit().putInt("saved_call", am.getStreamVolume(AudioManager.STREAM_VOICE_CALL)).commit()
            runCatching { am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL), 0) }
        }
        if (ch == 1) runCatching {                            // the level may have been changed meanwhile: translation must never stay silent
            val max = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            if (am.getStreamVolume(AudioManager.STREAM_ALARM) < max) am.setStreamVolume(AudioManager.STREAM_ALARM, max, 0)
        }
    }

    private var focus: android.media.AudioFocusRequest? = null
    private fun duckFocus(ctx: Context, am: AudioManager) {
        if (focus != null) return
        val req = android.media.AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setWillPauseWhenDucked(false).setAcceptsDelayedFocusGain(false).setOnAudioFocusChangeListener { }.build()
        runCatching { am.requestAudioFocus(req); focus = req }
    }

    fun restore(ctx: Context) {
        focus?.let { f -> runCatching { ctx.getSystemService(AudioManager::class.java).abandonAudioFocusRequest(f) }; focus = null }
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

    /** Быстро выключить/включить звук оригинала видео. Возвращает true, если оригинал теперь выключен. */
    fun toggleOriginal(ctx: Context): Boolean {
        val am = ctx.getSystemService(AudioManager::class.java); val sp = Cfg.p(ctx)
        if (sp.contains("muted_vol")) { restore(ctx); return false }
        sp.edit().putInt("muted_vol", am.getStreamVolume(AudioManager.STREAM_MUSIC)).commit()
        runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0) }
        return true
    }

    /** Side volume buttons while translating: changes the translation volume (dub_vol, %) in steps of 10. Returns the new value. */
    fun step(ctx: Context, up: Boolean): Int {
        val v = Cfg.dubVolPct(ctx)
        val n = (if (up) Math.min(100, (v / 10) * 10 + 10) else Math.max(10, (Math.ceil(v / 10.0).toInt() - 1) * 10)).coerceIn(10, 100)
        Cfg.p(ctx).edit().putInt("dub_vol", n).apply()
        return n
    }
}
