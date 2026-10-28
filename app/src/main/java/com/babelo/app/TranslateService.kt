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
class Audio(val pcm: ShortArray, val rate: Int)
interface Tts { suspend fun synth(text: String, lang: String): Audio }

class TranslateService : Service() {
    companion object {
        const val ACTION_TOGGLE = "toggle"
        const val RATE = 16000              // what Whisper uses
        const val CAP = 48000               // playback capture only supports stereo at 44.1/48 kHz
        @Volatile var running = false
        var projectionData: Intent? = null  // filled by MainActivity after user consent
        var projectionCode = 0
        var targetLang = "ru"; var sourceLang: String? = null // null = auto-detect
        lateinit var stt: Stt; lateinit var translator: Translator; lateinit var tts: Tts
    }
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var job: Job? = null
    private var projection: MediaProjection? = null
    private var recRef: AudioRecord? = null
    private val dub = DubPlayer()

    private fun notifyState() {
        GestureService.instance?.refresh()
        runCatching { TileService.requestListeningState(this, ComponentName(this, BabeloTile::class.java)) }
    }

    /** Never crash: remember the error (shown in the app), tell the user, switch everything off cleanly. */
    private fun fail(t: Throwable) {
        getSharedPreferences("b", MODE_PRIVATE).edit()
            .putString("last_error", "${t.javaClass.simpleName}: ${t.message}").apply()
        runCatching { stop() }
        SubtitleOverlay.show(this, "Babelo: ошибка (${t.javaClass.simpleName}). Подробности — в приложении", 6000, true)
    }

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        if (job?.isActive == true) { stop(); return START_NOT_STICKY }   // second gesture / tap = switch off
        try {
            startForeground(1, Notification.Builder(this, channel()).setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("Babelo").build(),
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            start()
        } catch (t: Throwable) { fail(t) }
        return START_NOT_STICKY
    }

    private fun channel(): String {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("b", "Babelo", NotificationManager.IMPORTANCE_LOW))
        return "b"
    }

    private fun chunks(t: String) = t.split(Regex("(?<=[.!?…。！？])\\s+")).filter { it.isNotBlank() }

    private fun start() {
        targetLang = Cfg.targetLang(this); sourceLang = Cfg.sourceLang(this)
        val data = projectionData ?: run {
            startActivity(Intent(this, MainActivity::class.java).putExtra("consent", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            stop(); return
        }
        projectionData = null                // Android 14+: consent token is single-use
        SubtitleOverlay.enabled = true
        SubtitleOverlay.show(this, "Babelo: перевод включён. Между фразами возможны короткие паузы", 3500)
        projection = getSystemService(MediaProjectionManager::class.java).getMediaProjection(projectionCode, data)
        projection!!.registerCallback(object : MediaProjection.Callback() {}, null)   // required on Android 14+
        // VOICE_COMMUNICATION is NOT captured, because our dubbing plays on that stream (no feedback loop)
        val cfg = AudioPlaybackCaptureConfiguration.Builder(projection!!)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build()
        val capFmt = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(CAP).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build()
        val rec = AudioRecord.Builder().setAudioFormat(capFmt).setAudioPlaybackCaptureConfig(cfg)
            .setBufferSizeInBytes(CAP * 8).build()
        recRef = rec
        val am = getSystemService(AudioManager::class.java)
        val player = MediaBridge.active(this)           // null without Notification access -> dub only
        val seekable = MediaBridge.canSeek(player)
        val maxSamples = Cfg.phraseSec(this) * RATE      // user setting: how long to listen to one phrase
        val pauseFrames = (Cfg.pauseMs(this) / 100).coerceAtLeast(1)

        running = true; notifyState()
        job = scope.launch(CoroutineExceptionHandler { _, t -> fail(t) }) {
            if (ModelStore.missing(this@TranslateService, targetLang).isNotEmpty()) {
                stop()
                SubtitleOverlay.show(this@TranslateService, "Babelo: модели ещё не скачаны, откройте приложение", 4000, true)
                return@launch
            }
            SubtitleOverlay.show(this@TranslateService, "Babelo: загрузка моделей…")
            Engines.init(applicationContext); stt = Engines.stt; translator = Engines.translator; tts = Engines.tts
            rec.startRecording()
            val raw = ShortArray(CAP / 10 * 2); val cur = ArrayList<Short>()
            var silent = 0; var startPos: Long? = null
            val tmp = ShortArray(CAP / 5)
            try {
                while (isActive) {
                    val n = rec.read(raw, 0, raw.size); if (n <= 0) continue
                    val m = toMono16k(raw, n)
                    val loud = m.map { abs(it.toInt()) }.average() > 400
                    if (loud) { if (cur.isEmpty()) startPos = MediaBridge.position(player)?.minus(100); silent = 0 } else silent++
                    if (cur.isNotEmpty() || loud) cur.addAll(m.asList())
                    if (cur.isEmpty() || (silent < pauseFrames && cur.size <= maxSamples)) continue

                    // ---- phrase finished ----
                    val pcm = cur.toShortArray(); cur.clear(); silent = 0
                    if (pcm.size < RATE * 4 / 10) continue                 // ignore short noises
                    val endPos = MediaBridge.position(player)
                    player?.transportControls?.pause()
                    val (text, lang) = stt.transcribe(pcm, RATE, sourceLang)
                    if (text.isBlank() || lang == targetLang) { player?.transportControls?.play(); continue }
                    SubtitleOverlay.show(this@TranslateService, "⏳ перевод…")
                    val tr = translator.translate(text, lang, targetLang)

                    // synthesize sentence by sentence; playback starts as soon as the FIRST sentence is ready
                    val q = Channel<Audio>(2)
                    val prod = launch { try { for (c in chunks(tr)) q.send(tts.synth(c, targetLang)) } finally { q.close() } }
                    val first = q.receiveCatching().getOrNull()
                    if (first != null) {
                        val replay = seekable && startPos != null && endPos != null
                        val vol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                        if (replay) {
                            am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)         // mute original voice
                            player?.transportControls?.seekTo(startPos!!); player?.transportControls?.play()
                        }
                        SubtitleOverlay.show(this@TranslateService, tr)
                        dub.write(first); for (a in q) dub.write(a)
                        dub.finish()
                        if (replay) {
                            player?.transportControls?.pause()
                            am.setStreamVolume(AudioManager.STREAM_MUSIC, vol, 0)
                            player?.transportControls?.seekTo(endPos!!)                  // continue after the phrase
                        }
                        SubtitleOverlay.hide(this@TranslateService)
                    }
                    prod.join()
                    while (rec.read(tmp, 0, tmp.size, AudioRecord.READ_NON_BLOCKING) > 0) { }   // drop audio heard meanwhile
                    player?.transportControls?.play()
                }
            } finally { dub.release(); runCatching { rec.stop(); rec.release() } }
        }
    }

    private fun stop() {
        running = false; notifyState()
        runCatching { recRef?.stop(); recRef?.release() }; recRef = null
        SubtitleOverlay.enabled = false; SubtitleOverlay.hide(this)
        job?.cancel(); projection?.stop()
        stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
    }
    override fun onBind(i: Intent?): IBinder? = null
    override fun onDestroy() { scope.cancel() }
}

/** Streams dubbing audio at its native sample rate and waits until it has really finished playing. */
private class DubPlayer {
    private var track: AudioTrack? = null
    private var rate = 0
    private var frames = 0L
    fun write(a: Audio) {
        if (track == null || rate != a.rate) {
            release(); rate = a.rate
            track = AudioTrack.Builder()
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).build())
                .setBufferSizeInBytes(rate * 2 * 8).setTransferMode(AudioTrack.MODE_STREAM).build()
            track!!.play(); frames = 0
        }
        track!!.write(a.pcm, 0, a.pcm.size); frames += a.pcm.size
    }
    suspend fun finish() {
        val t = track ?: return
        val limit = System.currentTimeMillis() + frames * 1000 / rate + 2500
        while (t.playbackHeadPosition.toLong() < frames && System.currentTimeMillis() < limit) delay(20)
        delay(60); release()
    }
    fun release() { track?.let { runCatching { it.stop(); it.release() } }; track = null }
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
