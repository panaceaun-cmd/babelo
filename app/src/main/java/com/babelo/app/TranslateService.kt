package com.babelo.app

import android.app.*
import android.content.ComponentName
import android.content.Intent
import android.media.*
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.IBinder
import android.service.quicksettings.TileService
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlin.math.abs

interface Stt { suspend fun transcribe(pcm: ShortArray, rate: Int, hint: String?): Pair<String, String> } // text, lang
interface Translator { suspend fun translate(text: String, from: String, to: String): String }
class Audio(val pcm: ShortArray, val rate: Int, val src: String = "")
interface Tts { suspend fun synth(text: String, lang: String): Audio }

/**
 * Two levels:  "armed" = capture permission alive (asked once, quiet notification);
 *              "running" = actually translating (started/stopped instantly, no dialog).
 */
class TranslateService : Service() {
    companion object {
        const val ACTION_START = "start"; const val ACTION_STOP = "stop"; const val ACTION_QUIT = "quit"
        const val RATE = 16000              // what Whisper uses
        const val CAP = 48000               // playback capture only supports stereo at 44.1/48 kHz
        @Volatile var running = false
        @Volatile var armed = false
        var projectionData: Intent? = null  // filled by MainActivity after the one-time consent
        var projectionCode = 0
        var targetLang = "ru"; var sourceLang: String? = null // null = auto-detect
        lateinit var stt: Stt; lateinit var translator: Translator; lateinit var tts: Tts
    }
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var job: Job? = null
    private var projection: MediaProjection? = null
    private var recRef: AudioRecord? = null
    private val dub by lazy { DubPlayer(this) }
    private var mutedVol = -1
    private var releaseJob: Job? = null

    private fun notifyState() {
        GestureService.instance?.refresh()
        runCatching { TileService.requestListeningState(this, ComponentName(this, BabeloTile::class.java)) }
    }

    private fun channel(): String {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("b", "Babelo", NotificationManager.IMPORTANCE_LOW))
        return "b"
    }
    private fun notif(text: String) = Notification.Builder(this, channel()).setSmallIcon(R.drawable.ic_tile)
        .setContentTitle("Babelo").setContentText(text).setOngoing(true).build()
    private fun updateNotif(text: String) =
        runCatching { getSystemService(NotificationManager::class.java).notify(1, notif(text)) }

    private fun restoreVolume() {
        if (mutedVol >= 0) { runCatching { getSystemService(AudioManager::class.java).setStreamVolume(AudioManager.STREAM_MUSIC, mutedVol, 0) }; mutedVol = -1 }
    }

    /** Never crash: remember the error (shown in the app), tell the user, switch translation off cleanly. */
    private fun fail(t: Throwable) {
        getSharedPreferences("b", MODE_PRIVATE).edit()
            .putString("last_error", "${t.javaClass.simpleName}: ${t.message}").apply()
        runCatching { stopTranslating() }
        if (!armed) runCatching { quit() }
        SubtitleOverlay.show(this, "Babelo: ошибка (${t.javaClass.simpleName}). Подробности — в приложении", 6000, true)
    }

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        when (i?.action) {
            ACTION_QUIT -> { quit(); return START_NOT_STICKY }
            ACTION_STOP -> { stopTranslating(); if (!Cfg.keepReady(this)) quit(); return START_NOT_STICKY }
        }
        if (running) return START_NOT_STICKY
        try {
            if (projection == null && projectionData == null) {          // no permission yet: ask (first time only)
                startActivity(Toggle.consentIntent(this)); quit(); return START_NOT_STICKY
            }
            startForeground(1, notif("Babelo готов"), android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            if (projection == null) {
                val data = projectionData!!; projectionData = null          // Android 14+: consent token is single-use
                projection = getSystemService(MediaProjectionManager::class.java).getMediaProjection(projectionCode, data)
                projection!!.registerCallback(object : MediaProjection.Callback() {
                    override fun onStop() {                                    // user/system ended the permission
                        if (projection != null) { projection = null; armed = false; stopTranslating(); quit() }
                    }
                }, null)
                armed = true
            }
            startTranslating()
        } catch (t: Throwable) { fail(t) }
        return START_NOT_STICKY
    }

    private fun chunks(t: String) = t.split(Regex("(?<=[.!?…。！？])\\s+")).filter { it.isNotBlank() }

    private fun startTranslating() {
        releaseJob?.cancel()
        targetLang = Cfg.targetLang(this); sourceLang = Cfg.sourceLang(this)
        SubtitleOverlay.enabled = true
        SubtitleOverlay.show(this, "Babelo: перевод включён", 2500)
        // our own dubbing is excluded from capture (no feedback loop), whatever channel it plays on
        val cfg = AudioPlaybackCaptureConfiguration.Builder(projection!!)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .excludeUid(android.os.Process.myUid()).build()
        val capFmt = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(CAP).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build()
        val rec = AudioRecord.Builder().setAudioFormat(capFmt).setAudioPlaybackCaptureConfig(cfg)
            .setBufferSizeInBytes(CAP * 8).build()
        recRef = rec
        val am = getSystemService(AudioManager::class.java)
        val player = MediaBridge.session(this)           // null without Notification access -> media keys only
        val seekable = MediaBridge.canSeek(player)
        MediaBridge.play(this, player)                    // the video starts by itself
        running = true; notifyState(); updateNotif("Babelo: перевод идёт")

        job = scope.launch(CoroutineExceptionHandler { _, t -> fail(t) }) {
            if (ModelStore.missing(this@TranslateService, targetLang).isNotEmpty()) {
                stopTranslating()
                SubtitleOverlay.show(this@TranslateService, "Babelo: модели ещё не скачаны, откройте приложение", 4000, true)
                return@launch
            }
            // models load in parallel with listening: the video plays, first phrases are buffered
            val eng = async { Engines.init(applicationContext); stt = Engines.stt; translator = Engines.translator; tts = Engines.tts }
            rec.startRecording()
            val raw = ShortArray(CAP / 10 * 2); val cur = ArrayList<Short>()
            var silent = 0; var startPos: Long? = null; var loaded = false
            val tmp = ShortArray(CAP / 5)
            try {
                while (isActive) {
                    val n = rec.read(raw, 0, raw.size); if (n <= 0) continue
                    val m = toMono16k(raw, n)
                    val loud = m.map { abs(it.toInt()) }.average() > 400
                    if (loud) { if (cur.isEmpty()) startPos = MediaBridge.position(player)?.minus(100); silent = 0 } else silent++
                    if (cur.isNotEmpty() || loud) cur.addAll(m.asList())
                    val maxSamples = Cfg.phraseSec(this@TranslateService) * RATE        // live settings (menu sliders)
                    val pauseFrames = (Cfg.pauseMs(this@TranslateService) / 100).coerceAtLeast(1)
                    if (cur.isEmpty() || (silent < pauseFrames && cur.size <= maxSamples)) continue

                    // ---- phrase finished ----
                    val pcm = cur.toShortArray(); cur.clear(); silent = 0
                    if (pcm.size < RATE * 4 / 10) continue                 // ignore short noises
                    if (!loaded) { SubtitleOverlay.show(this@TranslateService, "Babelo: загрузка моделей…"); eng.await(); loaded = true }
                    val endPos = MediaBridge.position(player)
                    MediaBridge.pause(this@TranslateService, player)
                    val (text, lang) = stt.transcribe(pcm, RATE, sourceLang)
                    val secs = pcm.size / RATE.toFloat()
                    // empty, already in target language, or a Whisper "hallucination" (far too much text for the sound)
                    if (text.isBlank() || lang == targetLang || text.length > secs * 25 + 40) { MediaBridge.play(this@TranslateService, player); continue }
                    SubtitleOverlay.show(this@TranslateService, "⏳ перевод…")
                    val tr = translator.translate(text, lang, targetLang).let { if (it.length > 500) it.take(500) else it }

                    // synthesize sentence by sentence; playback starts as soon as the FIRST sentence is ready
                    val q = Channel<Audio>(2)
                    val prod = launch { try { for (c in chunks(tr)) q.send(tts.synth(c, targetLang)) } finally { q.close() } }
                    val first = q.receiveCatching().getOrNull()
                    if (first != null) {
                        val replay = seekable && startPos != null && endPos != null
                        val mute = replay && Cfg.dubChannel(this@TranslateService) != 0   // only possible on a separate stream
                        if (mute) { mutedVol = am.getStreamVolume(AudioManager.STREAM_MUSIC); am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0) }
                        if (replay) { player?.transportControls?.seekTo(startPos!!); MediaBridge.play(this@TranslateService, player) }
                        SubtitleOverlay.show(this@TranslateService, tr)
                        dub.write(first); for (a in q) dub.write(a)
                        dub.finish()
                        if (replay) {
                            MediaBridge.pause(this@TranslateService, player)
                            restoreVolume()
                            player?.transportControls?.seekTo(endPos!!)                  // continue after the phrase
                        }
                        SubtitleOverlay.hide(this@TranslateService)
                    } else {
                        getSharedPreferences("b", MODE_PRIVATE).edit().putString("dub_info", "голос не вернул звук для: $tr").apply()
                    }
                    prod.join()
                    while (rec.read(tmp, 0, tmp.size, AudioRecord.READ_NON_BLOCKING) > 0) { }   // drop audio heard meanwhile
                    MediaBridge.play(this@TranslateService, player)
                }
            } finally { dub.release(); restoreVolume(); runCatching { rec.stop(); rec.release() } }
        }
    }

    private fun stopTranslating() {
        val was = running
        running = false
        job?.cancel(); job = null
        runCatching { recRef?.stop(); recRef?.release() }; recRef = null
        restoreVolume(); dub.release()
        SubtitleOverlay.enabled = false; SubtitleOverlay.hide(this); MenuOverlay.hide(this)
        if (was) {
            notifyState(); updateNotif("Babelo готов — нажмите кнопку или сделайте жест")
            releaseJob = scope.launch { delay(180_000); if (!running) Engines.release() }   // free memory when idle
        }
    }

    private fun quit() {
        stopTranslating()
        val p = projection; projection = null; armed = false
        runCatching { p?.stop() }
        notifyState()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }; stopSelf()
    }

    override fun onBind(i: Intent?): IBinder? = null
    override fun onDestroy() { restoreVolume(); armed = false; running = false; scope.cancel(); Engines.release() }
}

/** Streams dubbing audio at its native sample rate and waits until it has really finished playing. */
class DubPlayer(private val ctx: android.content.Context) {
    private var track: AudioTrack? = null
    private var rate = 0
    private var frames = 0L
    private var first = true

    fun write(a: Audio) {
        if (first) {                                                      // diagnostics shown on the main screen
            first = false
            var peak = 0; for (s in a.pcm) peak = maxOf(peak, abs(s.toInt()))
            ctx.getSharedPreferences("b", android.content.Context.MODE_PRIVATE).edit().putString("dub_info",
                "${a.src}, канал ${Cfg.dubChannel(ctx)}, ${a.rate} Гц, ${a.pcm.size * 1000 / a.rate / 1000.0} с, пик $peak из 32767").apply()
        }
        if (track == null || rate != a.rate) {
            release(); rate = a.rate
            val usage = when (Cfg.dubChannel(ctx)) {
                1 -> AudioAttributes.USAGE_ALARM
                2 -> AudioAttributes.USAGE_VOICE_COMMUNICATION
                else -> AudioAttributes.USAGE_MEDIA
            }
            track = AudioTrack.Builder()
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setAudioAttributes(AudioAttributes.Builder().setUsage(usage)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setBufferSizeInBytes(rate * 2 * 8).setTransferMode(AudioTrack.MODE_STREAM).build()
            track!!.setVolume(1f); track!!.play(); frames = 0
        }
        val g = Cfg.dubVolPct(ctx) / 100f                                  // live setting from the menus
        track!!.setVolume(g.coerceAtMost(1f))
        val pcm = if (g > 1.01f)                                           // above 100 %: boost with soft limiting
            ShortArray(a.pcm.size) { (kotlin.math.tanh(a.pcm[it] / 32768.0 * g) / kotlin.math.tanh(g.toDouble()) * 32767).toInt().toShort() }
        else a.pcm
        track!!.write(pcm, 0, pcm.size); frames += pcm.size
    }
    suspend fun finish() {
        val t = track ?: run { first = true; return }
        val limit = System.currentTimeMillis() + frames * 1000 / rate + 2500
        while (t.playbackHeadPosition.toLong() < frames && System.currentTimeMillis() < limit) delay(20)
        delay(60); release()
    }
    fun release() { track?.let { runCatching { it.stop(); it.release() } }; track = null; first = true }
}

/** Stereo 48 kHz -> mono 16 kHz (average channels, average every 3 frames). */
private fun toMono16k(raw: ShortArray, n: Int): ShortArray {
    val frames = n / 2; val out = ShortArray(frames / 3)
    for (i in out.indices) {
        var sum = 0
        for (k in 0 until 3) { val f = (i * 3 + k) * 2; sum += raw[f] + raw[f + 1] }
        out[i] = (sum / 6).toShort()
    }
    return out
}
