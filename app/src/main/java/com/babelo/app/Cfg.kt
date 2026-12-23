package com.babelo.app

import android.content.Context

/** All user-tunable settings (saved instantly from the settings screen). */
object Cfg {
    fun p(c: Context) = c.getSharedPreferences("b", Context.MODE_PRIVATE)
    fun phraseSec(c: Context) = p(c).getInt("phrase_sec", 5)          // max length of one phrase, seconds
    fun pauseMs(c: Context) = p(c).getInt("pause_ms", 400)            // silence that ends a phrase
    fun atmosphere(c: Context) = p(c).getBoolean("atmosphere", false)          // звуки видео звучат, пока никто не говорит
    fun pauseSpeech(c: Context) = p(c).getBoolean("pause_speech", false)     // пауза видео, пока фраза не договорит
    fun speedHint(c: Context) = p(c).getBoolean("speed_hint", true)          // подсказка «не успевает озвучивать»
    @Volatile var speedBoost = 1f                                    // временное ускорение речи, пока накопилась очередь фраз
    fun speedPct(c: Context) = p(c).getInt("speed_pct", 100)          // dubbing speed, %
    fun offline(c: Context) = p(c).getBoolean("offline", false)       // по умолчанию онлайн: ничего скачивать не нужно
    fun whisper(c: Context) = p(c).getString("whisper", "small") ?: "small"
    fun voiceId(c: Context, lang: String): String? = p(c).getString("voice_$lang", "sys")   // default: phone's own voice
    fun targetLang(c: Context) = p(c).getString("dst_code", "ru") ?: "ru"
    fun sourceLang(c: Context): String? = p(c).getString("src_code", null)
    fun dubChannel(c: Context) = p(c).getInt("dub_ch", 1)             // 0 media, 1 alarm (original silenced), 2 communication
    fun dubVolPct(c: Context) = p(c).getInt("dub_vol", 40)          // volume of the dubbing, %
    fun pauseVideo(c: Context) = p(c).getBoolean("pause_video", true)   // pause the video while a phrase is translated
    fun prepSpeed(c: Context) = p(c).getInt("prep_speed", 15) / 10f          // playback speed while the next block is being prepared
    fun syncSec(c: Context) = p(c).getInt("sync_sec", 30)             // length of one block of "synchronous translation"
    fun threads(c: Context) = p(c).getInt("threads", 4)               // CPU threads of speech recognition
    fun closed(c: Context) = p(c).getBoolean("closed", false)         // "full close": everything stays off until Super Translation Panacea is opened
    // режима «Обычный» больше нет: только continuous (непрерывный) или interrupted (прерывистый); старое значение — непрерывный
    fun mode(c: Context): String = if (p(c).getString("mode", "continuous") == "interrupted") "interrupted" else "continuous"
    /** true — этот сеанс идёт «вживую»: видео из приложения без ссылки (TikTok и т. п.) переводится по звуку, без перемотки и своего окна. */
    /** «Непрерывный без оригинала»: звук оригинала выключен на всё время перевода. */
    fun muteOrig(c: Context) = p(c).getBoolean("mute_orig", false)
    @Volatile var liveSession = false
    fun effectiveMode(c: Context): String = if (liveSession) "live" else mode(c)
    fun pauseS(c: Context) = p(c).getInt("pause_s", 2)                    // interrupted: pause between phrase and translation, s
    fun repeats(c: Context) = p(c).getInt("repeats", 1)                   // interrupted: how many times original+translation repeat
    fun subs(c: Context) = p(c).getString("subs", "translated") ?: "translated"   // off / translated / original / both
    fun keepReady(c: Context) = p(c).getBoolean("keep_ready", true)  // keep capture permission alive (ask only once)
}
