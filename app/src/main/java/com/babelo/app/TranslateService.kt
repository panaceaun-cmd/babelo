package com.babelo.app

import android.app.*
import android.content.Intent
import android.media.*
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.IBinder
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlin.math.abs

// ---- Pluggable engines: implement with on-device Whisper/NLLB/Piper (offline) or cloud APIs ----
interface Stt { suspend fun transcribe(pcm: ShortArray, rate: Int, hint: String?): Pair<String, String> } // text, lang
interface Translator { suspend fun translate(text: String, from: String, to: String): String }
interface Tts { suspend fun synth(text: String, lang: String): ShortArray }

data class Dub(val subtitle: String, val audio: ShortArray, val srcStartMs: Long)

class TranslateService : Service() {
    companion object {
        const val ACTION_TOGGLE = "toggle"
        const val RATE = 16000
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

    /** Never crash: remember the error (shown in the app), tell the user, switch everything off cleanly. */
    private fun fail(t: Throwable) {
        getSharedPreferences("b", MODE_PRIVATE).edit()
            .putString("last_error", "${t.javaClass.simpleName}: ${t.message}").apply()
        SubtitleOverlay.show(this, "Babelo: ошибка (${t.javaClass.simpleName}). Подробности — в приложении", 6000)
        runCatching { stop() }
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

    private fun start() {
        val data = projectionData ?: run {   // token missing/used: ask once, activity restarts us
            startActivity(Intent(this, MainActivity::class.java).putExtra("consent", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            stop(); return
        }
        projectionData = null                // Android 14+: consent token is single-use
        SubtitleOverlay.show(this, "Babelo: перевод включён. Между фразами возможны короткие паузы", 3500)
        projection = getSystemService(MediaProjectionManager::class.java).getMediaProjection(projectionCode, data)
        projection!!.registerCallback(object : MediaProjection.Callback() {}, null)   // required on Android 14+
        // NOTE: VOICE_COMMUNICATION is NOT captured, because our dubbing plays on that stream (no feedback loop)
        val cfg = AudioPlaybackCaptureConfiguration.Builder(projection!!)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build()
        val fmt = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build()
        val rec = AudioRecord.Builder().setAudioFormat(fmt).setAudioPlaybackCaptureConfig(cfg)
            .setBufferSizeInBytes(RATE * 4).build()
        recRef = rec
        val am = getSystemService(AudioManager::class.java)
        val player = MediaBridge.active(this)           // needs Notification-access permission
        val seekable = MediaBridge.canSeek(player)

        running = true
        job = scope.launch(CoroutineExceptionHandler { _, t -> fail(t) }) {
            if (ModelStore.missing(this@TranslateService, targetLang).isNotEmpty()) {
                SubtitleOverlay.show(this@TranslateService, "Babelo: модели ещё загружаются, откройте приложение", 4000)
                stop(); return@launch
            }
            SubtitleOverlay.show(this@TranslateService, "Babelo: загрузка моделей…")
            Engines.init(applicationContext); stt = Engines.stt; translator = Engines.translator; tts = Engines.tts
            val track = AudioTrack.Builder().setAudioFormat(fmt)
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).build()) // separate volume from music
                .setBufferSizeInBytes(RATE * 4).build()
            rec.startRecording()
            val buf = ShortArray(RATE / 10); val cur = ArrayList<Short>()
            var silent = 0; var startPos: Long? = null
            while (isActive) {
                val n = rec.read(buf, 0, buf.size); if (n <= 0) continue
                val loud = buf.take(n).map { abs(it.toInt()) }.average() > 400
                if (loud) { if (cur.isEmpty()) startPos = MediaBridge.position(player)?.minus(100); silent = 0 } else silent++
                if (cur.isNotEmpty() || loud) cur.addAll(buf.take(n))
                if (cur.isNotEmpty() && (silent >= 4 || cur.size > RATE * 12)) {
                    // ---- original phrase ended: freeze the source and build the dub ----
                    val pcm = cur.toShortArray(); cur.clear(); silent = 0
                    val endPos = MediaBridge.position(player)
                    player?.transportControls?.pause()
                    val (text, lang) = stt.transcribe(pcm, RATE, sourceLang)
                    if (text.isBlank() || lang == targetLang) { player?.transportControls?.play(); continue }
                    SubtitleOverlay.show(this@TranslateService, "⏳ перевод…")
                    val tr = translator.translate(text, lang, targetLang)
                    val dub = tts.synth(tr, targetLang)
                    // ---- replay the same fragment with translated voice + subtitles ----
                    if (seekable && startPos != null && endPos != null) {
                        val vol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                        am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)        // mute original voice
                        player?.transportControls?.seekTo(startPos!!); player?.transportControls?.play()
                        SubtitleOverlay.show(this@TranslateService, tr)
                        track.play(); track.write(dub, 0, dub.size)                 // blocking write ~ dub length
                        delay(dub.size * 1000L / RATE)
                        player?.transportControls?.pause()
                        am.setStreamVolume(AudioManager.STREAM_MUSIC, vol, 0)
                        player?.transportControls?.seekTo(endPos)                   // continue after the phrase
                        SubtitleOverlay.hide(this@TranslateService)
                    } else { /* no seek: dub only (live streams, some messengers) */
                        track.play(); track.write(dub, 0, dub.size)
                    }
                    player?.transportControls?.play()
                    delay(300); rec.read(ShortArray(RATE), 0, RATE) // drop audio captured during replay
                }
            }
            runCatching { rec.stop(); rec.release() }
        }
    }

    private fun stop() { running = false; runCatching { recRef?.stop(); recRef?.release() }; recRef = null; SubtitleOverlay.hide(this); job?.cancel(); projection?.stop(); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
    override fun onBind(i: Intent?): IBinder? = null
    override fun onDestroy() { scope.cancel() }
}
