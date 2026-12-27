package com.babelo.app

import android.app.*
import android.content.ComponentName
import android.content.Intent
import android.media.*
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.os.IBinder
import android.service.quicksettings.TileService
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

interface Stt { suspend fun transcribe(pcm: ShortArray, rate: Int, hint: String?): Pair<String, String> } // text, lang
interface Translator { suspend fun translate(text: String, from: String, to: String): String }
class Audio(val pcm: ShortArray, val rate: Int, val src: String = "", var text: String? = null, var lang: String? = null)
interface Tts { suspend fun synth(text: String, lang: String): Audio }

/** Growable sample buffer (no boxing, no garbage per audio block). */
private class ShortBuf {
    var a = ShortArray(TranslateService.RATE * 30); var n = 0
    fun add(m: ShortArray) {
        if (n + m.size > a.size) a = a.copyOf(maxOf(a.size * 2, n + m.size))
        System.arraycopy(m, 0, a, n, m.size); n += m.size
    }
    fun clear() { n = 0 }
    fun toArray() = a.copyOf(n)
}

/** One translated phrase of the synchronous mode, with its place in the video (milliseconds). */
private class SyncItem(val start: Long, val end: Long, val text: String, val orig: String = "")

/**
 * Two levels:  "armed" = capture permission alive (asked once, quiet notification);
 *              "running" = actually translating (started/stopped instantly, no dialog).
 * Modes:  normal (phrase by phrase)  and  "synchronous" (a block of the video is prepared first, then played with the dub).
 */
class TranslateService : Service() {
    companion object {
        const val ACTION_START = "start"; const val ACTION_STOP = "stop"; const val ACTION_QUIT = "quit"; const val ACTION_SYNC = "sync"
        const val PH_OFF = 0; const val PH_PREP = 1; const val PH_PLAY = 2
        const val RATE = 16000              // what Whisper uses
        const val CAP = 48000               // playback capture only supports stereo at 44.1/48 kHz
        @Volatile var running = false
        @Volatile var armed = false
        @Volatile var syncOn = false
        var projectionData: Intent? = null  // filled by the consent window after the one-time consent
        var projectionCode = 0
        var targetLang = "ru"; var sourceLang: String? = null // null = auto-detect
        lateinit var stt: Stt; lateinit var translator: Translator; lateinit var tts: Tts
    }
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var job: Job? = null
    private var syncJob: Job? = null
    private var projection: MediaProjection? = null
    private var recRef: AudioRecord? = null
    private val dub by lazy { DubPlayer(this) }
    private var releaseJob: Job? = null
    @Volatile private var paused = false            // true while WE have paused the video
    private var playerRef: MediaController? = null
    private var seekableRef = false
    @Volatile private var phase = PH_OFF
    @Volatile private var gate = false              // true = captured sound is thrown away (our own dubbing / replay is playing)
    private val syncItems = CopyOnWriteArrayList<SyncItem>()
    private val pending = AtomicInteger(0)          // phrases of the prepared block still being translated
    private val loudFrames = AtomicInteger(0)
    private class Phrase(val pcm: ShortArray, val startPos: Long?, val endPos: Long?, val t: Long, val prep: Boolean)
    // counters: 0 heard, 1 recognised, 2 translated, 3 spoken, 4 errors, 5 empty, 6 same language, 7 junk/unsupported, 8 stale
    private val st = IntArray(9)
    private val tm = LongArray(6)                    // суммы и счётчики времени: 0/1 распознавание, 2/3 перевод, 4/5 озвучка (мс)
    private suspend fun <T> timed(i: Int, f: suspend () -> T): T { val t0 = System.currentTimeMillis(); try { return f() } finally { tm[i] += System.currentTimeMillis() - t0; tm[i + 1]++ } }

    private fun pauseVid(p: MediaController?) { MediaBridge.pause(this, p); paused = true }
    private fun playVid(p: MediaController?) { MediaBridge.play(this, p); paused = false }

    private fun saveStats(last: String? = null) {
        val e = getSharedPreferences("b", MODE_PRIVATE).edit().putString("stats",
            "услышано ${st[0]}, распознано ${st[1]}, переведено ${st[2]}, озвучено ${st[3]}; пропущено: пусто ${st[5]}, " +
            "тот же язык ${st[6]}, мусор/язык ${st[7]}, устарело ${st[8]}; ошибок ${st[4]}\nсреднее время, мс: распознавание ${if (tm[1] > 0) tm[0] / tm[1] else 0}, перевод ${if (tm[3] > 0) tm[2] / tm[3] else 0}, озвучка ${if (tm[5] > 0) tm[4] / tm[5] else 0}")
        last?.let { e.putString("last_phrase", it) }
        e.apply()
    }
    /** Whisper and some players return markers instead of speech: [BLANK_AUDIO], (music), ♪ - they are not translated or spoken. */
    private fun stripNoise(t: String) = t.replace(Regex("""\[[^\]]*\]|\([^)]*\)|[♪♫*]+"""), " ").replace(Regex("\\s+"), " ").trim()

    private fun lastError(t: Throwable) =
        getSharedPreferences("b", MODE_PRIVATE).edit().putString("last_error", "${t.javaClass.simpleName}: ${t.message}").apply()

    private fun notifyState() {
        runCatching { TileService.requestListeningState(this, ComponentName(this, BabeloTile::class.java)) }
    }

    private fun channel(): String {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("b", "Super Translation Panacea", NotificationManager.IMPORTANCE_LOW))
        return "b"
    }
    private fun notif(text: String) = Notification.Builder(this, channel()).setSmallIcon(R.drawable.ic_tile)
        .setContentIntent(PendingIntent.getActivity(this, 12, Intent(this, MainActivity::class.java).setAction(Intent.ACTION_MAIN).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        .setContentTitle("Super Translation Panacea").setContentText(text).setOngoing(true).build()
    private fun updateNotif(text: String) =
        runCatching { getSystemService(NotificationManager::class.java).notify(1, notif(text)) }

    private fun restoreVolume() { if (!Cfg.muteOrig(this)) Duck.restore(this) }      // режим «без оригинала»: оригинал молчит всё время перевода, громкость возвращается только в конце

    /** Fatal error only (capture dead etc.): remember it, tell the user, switch translation off — and RESUME the video. */
    private fun fail(t: Throwable) {
        lastError(t)
        AutoLink.info(this, "служба: ОШИБКА ${t.javaClass.simpleName}: ${t.message} @ ${t.stackTrace.firstOrNull()}")
        runCatching { stopTranslating() }
        if (!armed) runCatching { quit() }
        SubtitleOverlay.show(this, "Super Translation Panacea остановлен: ${t.message ?: t.javaClass.simpleName}".take(120), 6000, true)
    }

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        when (i?.action) {
            ACTION_QUIT -> { quit(); return START_NOT_STICKY }
            ACTION_STOP -> { stopTranslating(); if (!Cfg.keepReady(this)) quit(); return START_NOT_STICKY }
            ACTION_SYNC -> { toggleSync(); return START_NOT_STICKY }
        }
        if (running) return START_NOT_STICKY
        AutoLink.info(this, "служба: запуск перевода (проекция=${projection != null}, разрешение=${projectionData != null})")
        try {
            if (projection == null && projectionData == null) {          // no permission yet: ask (first time only)
                startActivity(Toggle.consentIntent(this)); quit(); return START_NOT_STICKY
            }
            startForeground(1, notif("Super Translation Panacea готов"), android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            if (projection == null) {
                val data = projectionData!!; projectionData = null          // Android 14+: consent token is single-use
                projection = getSystemService(MediaProjectionManager::class.java).getMediaProjection(projectionCode, data)
                projection!!.registerCallback(object : MediaProjection.Callback() {
                    override fun onStop() {                                    // user/system ended the permission
                        if (projection != null) {
                            getSharedPreferences("b", MODE_PRIVATE).edit().putString("last_error",
                                "Android остановил захват (обычно — экран заблокировался или разрешение отозвано)").apply()
                            projection = null; armed = false; stopTranslating(); quit()
                        }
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
        releaseJob?.cancel(); st.fill(0); saveStats("—"); gate = false; phase = PH_OFF; syncOn = false
        targetLang = Cfg.targetLang(this); sourceLang = Cfg.sourceLang(this)
        SubtitleOverlay.enabled = true
        SubtitleOverlay.show(this, "Super Translation Panacea: перевод включён", 2500)
        ModeButton.show(this)
        if (Cfg.muteOrig(this)) Duck.apply(this)                         // режим «без оригинала»: оригинал молчит с самого начала
        // our own AudioTrack is excluded from capture (no feedback loop); gate handles the phone's own speech engine
        val cfg = AudioPlaybackCaptureConfiguration.Builder(projection!!)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .apply { if (!OwnPlayerActivity.isActive()) excludeUid(android.os.Process.myUid()) }.build()   // own video window: its sound must be captured
        val capFmt = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(CAP).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build()
        val rec = AudioRecord.Builder().setAudioFormat(capFmt).setAudioPlaybackCaptureConfig(cfg)
            .setBufferSizeInBytes(CAP * 8).build()
        recRef = rec
        val player = MediaBridge.session(this)           // null without Notification access
        playerRef = player
        seekableRef = MediaBridge.canSeek(player)
        MediaBridge.play(this, player)                    // the video starts by itself
        running = true; notifyState(); updateNotif("Super Translation Panacea: перевод идёт")
        AutoLink.info(this, "служба: захват звука начат, перевод идёт")

        job = scope.launch(CoroutineExceptionHandler { _, t -> fail(t) }) {
            if (ModelStore.missing(this@TranslateService, targetLang).isNotEmpty()) {
                stopTranslating()
                SubtitleOverlay.show(this@TranslateService, "Super Translation Panacea: модели ещё не скачаны, откройте приложение", 4000, true)
                return@launch
            }
            // models load in parallel with listening: the video plays, first phrases wait in the queue
            val eng = async { Engines.init(applicationContext); stt = Engines.stt; translator = Engines.translator; tts = Engines.tts }
            rec.startRecording()
            var loaded = false
            val langHist = ArrayList<String>()
            /** Auto language: very short phrases are often mis-detected, so follow the language of the last phrases. */
            fun smoothLang(detected: String, secs: Float): String {
                sourceLang?.let { return it }
                val maj = langHist.groupingBy { it }.eachCount().maxByOrNull { it.value }
                val res = if (secs < 4f && maj != null && maj.value >= 2) maj.key else detected
                langHist.add(res); if (langHist.size > 5) langHist.removeAt(0)
                return res
            }

            // ---- speaker: speaks translations one after another while the next phrase is already being recognised ----
            class Say(val text: String, val orig: String, val t: Long, val direct: Boolean = true)
            val speakQ = Channel<Say>(Channel.UNLIMITED); val speakPending = AtomicInteger(0)
            val speaker = launch {
                for (s in speakQ) {
                    try {
                        if (System.currentTimeMillis() - s.t > 25000) { st[8]++; continue }          // совсем старые фразы пропускаем, остальные говорим все
                        Cfg.speedBoost = when { speakPending.get() >= 4 -> 1.5f; speakPending.get() >= 3 -> 1.3f; speakPending.get() >= 2 -> 1.15f; else -> 1f }   // очередь копится — говорим быстрее, чтобы успеть
                        if (Cfg.dubChannel(this@TranslateService) == 0) gate = true
                        Duck.apply(this@TranslateService)
                        SubtitleOverlay.showSub(this@TranslateService, s.orig, s.text, "tr")
                        if (s.direct) timed(4) { Engines.speakSystem(this@TranslateService, s.text, targetLang) }
                        else supervisorScope {                                            // голос Piper: следующая фраза распознаётся, пока эта звучит
                            val q = Channel<Audio>(2)
                            val prod = async { try { for (c in chunks(s.text)) if (c.any { it.isLetter() }) q.send(tts.synth(c, targetLang)) } finally { q.close() } }
                            val first = q.receiveCatching().getOrNull()
                            if (first != null) { dub.write(first); for (a in q) dub.write(a); dub.finish() }
                            prod.await()
                        }
                        st[3]++; saveStats()
                    } catch (e: CancellationException) { throw e
                    } catch (t: Throwable) { st[4]++; lastError(t); saveStats()
                    } finally {
                        if (speakPending.decrementAndGet() == 0) {
                            SubtitleOverlay.hide(this@TranslateService)
                            restoreVolume()
                            withContext(NonCancellable) { delay(400) }
                            if (speakPending.get() == 0) gate = false
                        }
                    }
                }
            }

            /** Synchronous mode, preparation: recognise + translate only (nothing is spoken). */
            suspend fun prepare(ph: Phrase) {
                try {
                    if (!loaded) { eng.await(); loaded = true }
                    val (rawText, detected) = timed(0) { stt.transcribe(ph.pcm, RATE, sourceLang) }; val text = stripNoise(rawText)
                    val secs = ph.pcm.size / RATE.toFloat()
                    val from = smoothLang(detected, secs)
                    when {
                        text.isBlank() -> { st[5]++; return }
                        from == targetLang -> { st[6]++; return }
                        text.length > secs * 25 + 40 || !mlKitSupports(from) -> { st[7]++; return }
                    }
                    st[1]++
                    val tr = timed(2) { withTimeoutOrNull(15000) { translator.translate(text, from, targetLang) } }
                        ?: throw IllegalStateException("перевод не ответил: нужен языковой пакет «$from» (интернет один раз)")
                    val trc = cleanTts(if (tr.length > 500) tr.take(500) else tr)
                    if (trc.none { it.isLetter() }) { st[7]++; return }
                    st[2]++
                    if (ph.startPos != null && ph.endPos != null) syncItems.add(SyncItem(ph.startPos, ph.endPos, trc, text))
                    saveStats("[синхр.] [$from→$targetLang] ${text.take(40)} → ${trc.take(40)}")
                } catch (e: CancellationException) { throw e
                } catch (t: Throwable) { st[4]++; lastError(t); saveStats() }
            }

            /** Normal mode: everything that happens to ONE phrase. Any error here only skips this phrase. */
            suspend fun process(ph: Phrase) {
                if (ph.prep) { try { prepare(ph) } finally { pending.decrementAndGet() }; return }
                if (phase != PH_OFF) return                                      // synchronous mode owns the sound
                if (System.currentTimeMillis() - ph.t > (if (Cfg.effectiveMode(this@TranslateService) == "interrupted") 45000 else 20000)) { st[8]++; saveStats("(фраза устарела, пропущена)"); return }
                // pausing only makes sense for a player we control; radio / live streams / no access -> keep playing
                val canPause = Cfg.effectiveMode(this@TranslateService) == "interrupted" && player != null && ph.endPos != null
                var pipelined = false
                if (canPause) gate = true
                try {
                    if (!loaded) { SubtitleOverlay.show(this@TranslateService, "⏳ Подождите: загружаю модели распознавания и перевода (первый раз — до минуты). Скоро начнётся перевод"); eng.await(); SubtitleOverlay.show(this@TranslateService, "✅ Модели загружены — перевод начинается", 2500); loaded = true }
                    if (canPause) pauseVid(player)
                    val (rawText, detected) = timed(0) { stt.transcribe(ph.pcm, RATE, sourceLang) }; val text = stripNoise(rawText)
                    val secs = ph.pcm.size / RATE.toFloat()
                    val from = smoothLang(detected, secs)
                    when {
                        text.isBlank() -> { st[5]++; saveStats("(речь не распознана)"); return }
                        from == targetLang -> { st[6]++; saveStats("[$from] ${text.take(60)} — язык уже целевой, пропуск"); return }
                        text.length > secs * 25 + 40 || !mlKitSupports(from) -> {
                            st[7]++; saveStats("[$from] «${text.take(60)}» — отброшено (мусор или язык не поддерживается)"); return
                        }
                    }
                    st[1]++
                    SubtitleOverlay.show(this@TranslateService, "⏳ перевод…")
                    val tr = timed(2) { withTimeoutOrNull(15000) { translator.translate(text, from, targetLang) } }
                        ?: throw IllegalStateException("перевод не ответил: нужен языковой пакет «$from» (интернет один раз)")
                    val trc = cleanTts(if (tr.length > 500) tr.take(500) else tr)
                    if (trc.none { it.isLetter() }) { st[7]++; saveStats("[$from] ${text.take(40)} — перевод без слов, пропуск"); return }
                    st[2]++; saveStats("[$from→$targetLang] ${text.take(50)} → ${trc.take(50)}")

                    val direct = Engines.isSystemVoice(this@TranslateService, targetLang)
                    val replay = canPause && seekableRef && ph.startPos != null && ph.endPos != null
                    if (!canPause) {                                             // speed: the next phrase is recognised while this one is spoken
                        pipelined = true
                        speakPending.incrementAndGet(); speakQ.trySend(Say(trc, text, System.currentTimeMillis(), direct))
                        return
                    }
                    // media channel: our dubbing would be captured too -> ignore sound meanwhile;
                    // other channels: the original is silenced completely (media stream to 0) while we speak
                    if (Cfg.dubChannel(this@TranslateService) == 0) gate = true
                    Duck.apply(this@TranslateService)
                    if (replay && direct) {
                        runRepeats(ph, text, trc, player!!)                          // прерывистый режим: повторы и паузы
                        st[3]++
                    } else if (direct) {
                        if (replay) { player?.transportControls?.seekTo(ph.startPos!!); playVid(player) }
                        SubtitleOverlay.showSub(this@TranslateService, text, trc, "tr")
                        Engines.speakSystem(this@TranslateService, trc, targetLang)
                        st[3]++
                    } else {
                        // Piper: synthesize sentence by sentence; playback starts as soon as the FIRST one is ready
                        supervisorScope {
                            val q = Channel<Audio>(2)
                            val prod = async {
                                try { for (c in chunks(trc)) if (c.any { it.isLetter() }) q.send(tts.synth(c, targetLang)) }
                                finally { q.close() }
                            }
                            val first = q.receiveCatching().getOrNull()
                            if (first != null) {
                                if (replay) { player?.transportControls?.seekTo(ph.startPos!!); playVid(player) }
                                SubtitleOverlay.showSub(this@TranslateService, text, trc, "tr")
                                dub.write(first); for (a in q) dub.write(a)
                                dub.finish()
                                st[3]++
                            } else {
                                getSharedPreferences("b", MODE_PRIVATE).edit().putString("dub_info", "голос не вернул звук для: $trc").apply()
                            }
                            prod.await()                                  // a TTS failure surfaces here, not as a crash
                        }
                    }
                    if (replay) {
                        pauseVid(player)
                        player?.transportControls?.seekTo(ph.endPos!!)                       // continue after the phrase
                    }
                    SubtitleOverlay.hide(this@TranslateService)
                    saveStats()
                } catch (e: CancellationException) { throw e
                } catch (t: Throwable) {                                  // one bad phrase must never stop the translation
                    st[4]++; lastError(t); saveStats()
                    dub.release()
                    SubtitleOverlay.show(this@TranslateService, "⚠ " + (t.message ?: t.javaClass.simpleName).take(80), 3500)
                } finally {
                    if (paused) playVid(player)                           // never leave the video frozen
                    if (!pipelined && speakPending.get() == 0) {
                        restoreVolume()
                        withContext(NonCancellable) { delay(400) }        // let the tail of our own sound pass
                        if (speakPending.get() == 0 && phase == PH_OFF) gate = false
                    }
                }
            }

            val modeWatch = launch {                                       // режим «непрерывный» включает подгрузку сам
                var lastMode = ""
                while (isActive) {
                    val m = Cfg.effectiveMode(this@TranslateService)
                    if (m != lastMode) {
                        lastMode = m
                        if (m == "continuous") startSync() else if (syncOn) stopSync()
                    }
                    delay(400)
                }
            }
            val queue = Channel<Phrase>(64, BufferOverflow.DROP_OLDEST)   // stale phrases are dropped by age
            val gatePar = kotlinx.coroutines.sync.Semaphore(3)                // online: up to 3 phrases of the prepared block are recognised and translated at once
            val consumer = launch {
                for (ph in queue) {
                    if (ph.prep && !Cfg.offline(this@TranslateService)) launch { gatePar.withPermit { process(ph) } } else process(ph)
                }
            }
            val raw = ShortArray(CAP / 10 * 2); val buf = ShortBuf()
            var silent = 0; var startPos: Long? = null
            try {
                while (isActive) {
                    val n = rec.read(raw, 0, raw.size)
                    if (n < 0) throw IllegalStateException("запись звука прервалась (код $n)")
                    if (n == 0) { delay(10); continue }
                    if (gate) { buf.clear(); silent = 0; continue }
                    val m = toMono16k(raw, n)
                    var sum = 0L; for (x in m) sum += abs(x.toInt())
                    val loud = m.isNotEmpty() && sum / m.size > 400
                    val prep = phase == PH_PREP
                    if (loud) { if (prep) loudFrames.incrementAndGet(); if (buf.n == 0) startPos = MediaBridge.position(player)?.minus(100); silent = 0 } else silent++
                    if (buf.n > 0 || loud) buf.add(m)
                    // the prepared block uses longer phrases: fewer recogniser calls (faster) and more context (better)
                    val maxSec = if (prep) maxOf(Cfg.phraseSec(this@TranslateService), 12) else Cfg.phraseSec(this@TranslateService)
                    val maxSamples = maxSec * RATE
                    val pauseFrames = (Cfg.pauseMs(this@TranslateService) / 100).coerceAtLeast(1)
                    if (buf.n == 0 || (silent < pauseFrames && buf.n <= maxSamples)) continue

                    // ---- phrase finished: hand it over, keep listening ----
                    val pcm = buf.toArray(); buf.clear(); silent = 0
                    if (pcm.size < RATE * 4 / 10) continue                 // ignore short noises
                    st[0]++
                    if (queue.trySend(Phrase(pcm, startPos, MediaBridge.position(player), System.currentTimeMillis(), prep)).isSuccess && prep)
                        pending.incrementAndGet()
                }
            } finally { modeWatch.cancel(); speaker.cancel(); consumer.cancel(); dub.release(); Duck.restore(this@TranslateService); runCatching { rec.stop(); rec.release() } }
        }
    }

    // ================= synchronous translation =================
    private fun toggleSync() {
        if (!running) { if (!armed) stopSelf(); return }
        if (syncOn) stopSync() else startSync()
    }

    private fun startSync() {
        val p = playerRef
        if (p == null || !seekableRef || MediaBridge.position(p) == null) {
            SubtitleOverlay.show(this, "Открываю видео в окне программы…", 3000)
            if (AutoLink.fresh()) OwnPlayerActivity.open(applicationContext, null, true) else AutoLink.start(applicationContext)
            return
        }
        syncOn = true
        syncJob = scope.launch(CoroutineExceptionHandler { _, t -> lastError(t); syncCleanup() }) { syncLoop(p) }
    }

    private fun stopSync() { syncJob?.cancel(); syncJob = null; syncCleanup() }

    private fun syncCleanup() {
        syncOn = false; phase = PH_OFF; gate = false
        Engines.stopSpeaking(); restoreVolume(); SubtitleOverlay.hide(this)
        runCatching { MediaBridge.play(this, playerRef) }
    }

    private fun rateFor(item: SyncItem): Float {
        val win = maxOf(1.0, (item.end - item.start) / 1000.0)
        val need = (item.text.length / (13.0 * win)).toFloat()               // ~13 characters per second at normal speed
        return maxOf(Cfg.speedPct(this) / 100f, need).coerceAtMost(2.2f)
    }

    /**
     * Block by block: 1) the block is played silently once while it is recognised and translated,
     * 2) it is rewound and played with ONLY the translation audible, every phrase starting exactly with the video.
     */
    private class SyncRestart(msg: String) : Exception(msg)

    private fun isPlaying(p: MediaController) = p.playbackState?.state == PlaybackState.STATE_PLAYING

    /** Замечает, что видео перемотали или запустили заново (свои команды не считает). */
    private inner class SyncWatch(private val player: MediaController) {
        private var lastPos: Long? = MediaBridge.position(player)
        private var lastT = System.currentTimeMillis()
        private var wasPlaying = isPlaying(player)
        private var guardUntil = 0L
        fun guard(ms: Long = 2500) { guardUntil = System.currentTimeMillis() + ms }
        fun check(): String? {
            val now = System.currentTimeMillis()
            val pos = MediaBridge.position(player)
            val playing = isPlaying(player)
            var r: String? = null
            if (now >= guardUntil) {
                val lp = lastPos
                if (playing && !wasPlaying) r = "видео запущено"
                else if (wasPlaying && playing && pos != null && lp != null && abs(pos - (lp + (now - lastT))) > 2500) r = "видео перемотано"
            }
            lastPos = pos; lastT = now; wasPlaying = playing
            return r
        }
    }

    /** Перемотка с проверкой: false, если плеер остался на прежнем месте. */
    private suspend fun seekAndWait(player: MediaController, ms: Long): Boolean {
        val t0 = System.currentTimeMillis()
        var last = 0L
        while (System.currentTimeMillis() - t0 < 15000) {             // a video from the net needs time to re-buffer after a rewind
            if (System.currentTimeMillis() - last > 3500) { player.transportControls.seekTo(ms); last = System.currentTimeMillis() }
            val p = MediaBridge.position(player)
            if (p != null && abs(p - ms) < 1500) return true
            delay(60)
        }
        return false
    }

    /** true — дошли до конца отрезка; false — пользователь поставил паузу. */
    private suspend fun playUntil(player: MediaController, endMs: Long): Boolean {
        val t0 = System.currentTimeMillis()
        val limit = (endMs - (MediaBridge.position(player) ?: endMs)).coerceAtLeast(0) + 4000
        while (System.currentTimeMillis() - t0 < limit) {
            val p = MediaBridge.position(player)
            if (p != null && p >= endMs) return true
            if (System.currentTimeMillis() - t0 > 800 && !isPlaying(player)) return false
            delay(30)
        }
        return true
    }

    private suspend fun waitPlaying(player: MediaController) {
        while (!isPlaying(player)) delay(100)
    }

    /** Прерывистый режим: оригинал уже прозвучал -> пауза -> тот же отрывок с переводом; повторы и паузы из настроек.
     *  Если пользователь ставит паузу, стоим на паузе, а после «Пуск» отрывок с переводом звучит заново, целиком. */
    private suspend fun runRepeats(ph: Phrase, text: String, trc: String, player: MediaController) {
        val n = Cfg.repeats(this).coerceIn(1, 10)
        val gap = Cfg.pauseS(this).coerceIn(0, 10) * 1000L
        val st0 = ph.startPos!!
        val en0 = ph.endPos!!
        for (r in 0 until n) {
            if (r > 0) {                                                       // оригинал ещё раз, со звуком
                SubtitleOverlay.showSub(this, text, trc, "orig")
                Duck.restore(this)
                var okOrig = false
                while (!okOrig) {
                    if (!seekAndWait(player, st0)) throw IllegalStateException("перемотка плеера не сработала")
                    playVid(player)
                    okOrig = playUntil(player, en0)
                    if (!okOrig) waitPlaying(player)
                }
                pauseVid(player)
            }
            delay(gap)
            SubtitleOverlay.showSub(this, text, trc, "tr")
            Duck.apply(this)                                                   // оригинал выключен, остаётся голос перевода
            var done = false
            while (!done) {
                if (!seekAndWait(player, st0)) throw IllegalStateException("перемотка плеера не сработала")
                coroutineScope {
                    val sp = async { Engines.speakSystem(this@TranslateService, trc, targetLang) }
                    playVid(player)
                    done = playUntil(player, en0)
                    if (done) {
                        pauseVid(player)
                        sp.await()
                    } else {                                                   // пауза пользователя: речь стоп, ждём «Пуск», заново
                        Engines.stopSpeaking()
                        sp.cancel()
                        waitPlaying(player)
                    }
                }
            }
            Duck.restore(this)
            delay(gap)
        }
        SubtitleOverlay.hide(this)
    }

    /**
     * Непрерывный режим, отрезок за отрезком: подгрузка (первый отрезок со слышимым оригиналом, дальше без звука)
     * -> возврат на начало -> показ только с переводом. Следующий отрезок начинается там, где кончился этот.
     * Перемотка, обновление и повторный запуск видео начинают подгрузку заново.
     */
    private suspend fun syncLoop(player: MediaController) {
        var first = true
        var next: Long? = null
        try {
            while (true) {
                try {
                    next = syncCycle(player, first, next)
                    first = false
                } catch (e: SyncRestart) {
                    first = true; next = null
                    Engines.stopSpeaking(); Duck.restore(this); gate = false; phase = PH_OFF
                    SubtitleOverlay.show(this, "🔄 " + (e.message ?: "видео изменилось").replaceFirstChar { it.uppercase() } + " — подгрузка начинается заново, подождите")
                    delay(600)
                }
            }
        } finally { syncCleanup() }
    }

    private suspend fun syncCycle(player: MediaController, first: Boolean, startAt: Long?): Long {
        val fullMs = Cfg.syncSec(this).coerceAtLeast(1) * 1000L
        val blockMs = if (first) minOf(fullMs, 15000L) else fullMs            // the first block is short: the translation starts after ~15 s
        val watch = SyncWatch(player)
        if (startAt != null) {
            val cur = MediaBridge.position(player)
            if (cur != null && abs(cur - startAt) > 800) {
                watch.guard(4000)
                if (!seekAndWait(player, startAt)) throw IllegalStateException("перемотка плеера не сработала")
            }
        }
        val p0 = startAt ?: (MediaBridge.position(player) ?: throw IllegalStateException("не удалось узнать позицию видео"))
        syncItems.clear(); pending.set(0); loudFrames.set(0)
        gate = false; phase = PH_PREP
        if (first) { Duck.restore(this); watch.guard(2500); MediaBridge.play(this, player) }
        Duck.apply(this)                                                  // the original is silent from the very start (recording does not depend on the volume)
        val fast = Cfg.prepSpeed(this)
        if (fast > 1.01f) { watch.guard(1500); runCatching { player.transportControls.setPlaybackSpeed(fast) } }   // quicker preparation of the block (own player and players that allow it)
        var unmuted = false
        var played = 0L
        var lastT = System.currentTimeMillis()
        while (true) {
            val now = System.currentTimeMillis()
            watch.check()?.let { throw SyncRestart(it) }
            val playingNow = isPlaying(player)
            if (playingNow) played += now - lastT else Engines.stopSpeaking()
            lastT = now
            val pos = MediaBridge.position(player) ?: p0
            if (pos >= p0 + blockMs || played > blockMs * 2 + 30000) break
            val pct = ((pos - p0) * 100 / blockMs).toInt().coerceIn(0, 100)
            val leftS = ((p0 + blockMs - pos) / 1000).coerceAtLeast(0)
            SubtitleOverlay.show(this, if (playingNow)
                "⏳ Подождите, скоро начнётся перевод\nподгрузка $pct % · осталось ≈ $leftS с · " + (if (first) "оригинал слышно один раз" else "видео идёт без звука")
                else "⏸ Видео на паузе — нажмите Play, подгрузка продолжится\n(сейчас $pct %)")
            if (!unmuted && pos - p0 > 6000 && loudFrames.get() == 0) { Duck.restore(this); unmuted = true }   // без звука запись ничего не слышит
            delay(150)
        }
        var w = 0
        while (pending.get() > 0 && syncItems.isEmpty() && w < 40) {                       // ждём только первые фразы
            SubtitleOverlay.show(this, "⏳ Перевожу первые фразы — подождите, перевод вот-вот начнётся\nосталось фраз в очереди: ${pending.get()}")
            delay(200); w++
        }
        runCatching { player.transportControls.setPlaybackSpeed(1f) }
                SubtitleOverlay.show(this, "▶ Подгрузка завершена — возвращаюсь к началу отрезка, сейчас пойдёт перевод")
        phase = PH_PLAY; gate = true
        Duck.apply(this)
        watch.guard(4000)
        if (!seekAndWait(player, p0)) throw IllegalStateException("перемотка плеера не сработала: вернуться к началу отрезка не удалось")
        SubtitleOverlay.show(this, "▶ Идёт перевод (голос и субтитры)")
        var userPaused = false
        val spoken = HashSet<SyncItem>()
        var shown: SyncItem? = null
        var held = false; var heldAt = 0L; var overSince = 0L; var lastHint = 0L
        val atmo = Cfg.atmosphere(this) && Cfg.dubChannel(this) != 0       // на канале «медиа» оригинал и перевод не разделить
        var origOff = true; var toggledAt = 0L
        played = 0L
        lastT = System.currentTimeMillis()
        while (true) {
            val now = System.currentTimeMillis()
            watch.check()?.let { throw SyncRestart(it) }
            if (isPlaying(player)) played += now - lastT
            lastT = now
            val pos = MediaBridge.position(player) ?: break
            if (pos >= p0 + blockMs || played > blockMs * 2 + 30000) break
            if (atmo && now - toggledAt > 400) {
                val talking = Engines.isSpeaking() || syncItems.any { pos >= it.start - 350 && pos <= it.end + 500 }
                if (talking && !origOff) { Duck.apply(this); origOff = true; toggledAt = now }          // говорит человек или голос перевода
                else if (!talking && origOff) { Duck.restore(this); origOff = false; toggledAt = now }   // пауза в речи — слышна атмосфера видео
            }
            for (item in syncItems.sortedBy { it.start }) {                              // фразы, что ещё доделываются, берутся по мере готовности
                if (item in spoken || pos < item.start - 250) continue
                spoken.add(item)
                if (pos <= item.end + 5000) {                                // a late phrase is still better than a lost one
                    shown = item
                    SubtitleOverlay.showSub(this, item.orig, item.text, "tr")
                    Engines.sayQueued(this, item.text, targetLang, rateFor(item))        // договаривается до конца, не перебивается
                }
            }
            if (!held && !isPlaying(player)) {
                if (!userPaused) { userPaused = true; SubtitleOverlay.show(this, "⏸ Видео на паузе — перевод ждёт. Нажмите Play, и перевод продолжится") }
            } else if (userPaused) { userPaused = false; SubtitleOverlay.show(this, "▶ Идёт перевод (голос и субтитры)") }
            val speaking = Engines.isSpeaking()
            val sh = shown
            val over = speaking && sh != null && pos > sh.end + 200
            if (over) {
                if (overSince == 0L) overSince = now
                if (Cfg.pauseSpeech(this)) {                                                 // «видео ждёт, пока фраза договорит»
                    if (!held) { held = true; heldAt = now; watch.guard(3000); pauseVid(player); SubtitleOverlay.show(this, "⏸ Короткая пауза: жду, пока договорит фразу перевода") }
                    else if (now - heldAt > 40000) Engines.stopSpeaking()
                } else if (now - overSince > 2500 && Cfg.speedHint(this) && now - lastHint > 60000) {
                    lastHint = now
                    SubtitleOverlay.show(this, "Не успевает озвучивать: ускорьте озвучку ползунком «Скорость озвучки» в меню или включите «Видео ждёт, пока фраза договорит».")
                }
            } else {
                overSince = 0L
                if (held) { held = false; watch.guard(3000); playVid(player); SubtitleOverlay.show(this, "▶ Идёт перевод (голос и субтитры)") }
            }
            if (sh != null && pos > sh.end + 300 && !speaking) { SubtitleOverlay.show(this, "▶ Идёт перевод (голос и субтитры)"); shown = null }
            delay(40)
        }
        st[3] += spoken.size
        saveStats("отрезок: фраз ${spoken.size}")
        if (held) { watch.guard(3000); playVid(player) }
        if (atmo && !origOff) Duck.apply(this)                                           // договаривающий голос — без оригинала
        var wt = 0
        while (Engines.isSpeaking() && wt < 250) { delay(100); wt++ }                    // последняя фраза договаривается до конца
        Engines.stopSpeaking(); SubtitleOverlay.show(this, "✔ Отрезок переведён — подгружаю следующий")
        return p0 + blockMs
    }

    private fun stopTranslating() {
        val was = running
        running = false
        Cfg.liveSession = false
        stopSync()
        job?.cancel(); job = null
        runCatching { recRef?.stop(); recRef?.release() }; recRef = null
        restoreVolume(); dub.release(); Engines.stopSpeaking()
        if (paused) { runCatching { MediaBridge.play(this, playerRef) }; paused = false }   // resume the video we paused
        SubtitleOverlay.enabled = false; SubtitleOverlay.hide(this); MenuOverlay.hide(this); ModeButton.refresh(this)     // панель с кнопками остаётся: можно сразу начать снова
        if (was) {
            notifyState(); updateNotif("Super Translation Panacea готов — нажмите кнопку 🌐")
            releaseJob = scope.launch { delay(180_000); if (!running) Engines.release() }   // free memory when idle
        }
    }

    private fun quit() {
        stopTranslating()
        ModeButton.hide(this)
        val p = projection; projection = null; armed = false
        runCatching { p?.stop() }
        notifyState()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }; stopSelf()
    }

    override fun onBind(i: Intent?): IBinder? = null
    override fun onDestroy() { restoreVolume(); armed = false; running = false; syncOn = false; scope.cancel(); Engines.release() }
}

/** Streams dubbing audio at its native sample rate and waits until it has really finished playing. */
class DubPlayer(private val ctx: android.content.Context, private val forceCh: Int? = null) {
    private fun usageNow() = forcedUsage ?: (if (forceCh != null) Route.usageFor(ctx, forceCh) else Route.usage(ctx))
    private val pending = ArrayList<ShortArray>()                          // звук текущей фразы: если трек «встал», проиграем его другим способом
    companion object { @Volatile var forcedUsage: Int? = null; @Volatile var forcedNoPref = false }
    private var track: AudioTrack? = null
    private var rate = 0
    private var frames = 0L
    private var first = true
    private var usedUsage = -1
    private var devCb: android.media.AudioDeviceCallback? = null

    private var lastText: String? = null
    private var lastLang: String? = null
    private fun head(t: AudioTrack): Int = try { t.playbackHeadPosition } catch (e: Throwable) { Int.MAX_VALUE }   // трек уже закрыт — фраза считается проигранной (раньше это роняло озвучку и фраза говорилась дважды)
    fun write(a: Audio) {
        if (a.text != null) { lastText = a.text; lastLang = a.lang }
        if (first) {                                                      // diagnostics shown on the main screen
            first = false
            var peak = 0; for (s in a.pcm) peak = maxOf(peak, abs(s.toInt()))
            ctx.getSharedPreferences("b", android.content.Context.MODE_PRIVATE).edit().putString("dub_info",
                "${a.src}, канал ${Cfg.dubChannel(ctx)}, ${a.rate} Гц, ${a.pcm.size * 1000 / a.rate / 1000.0} с, пик $peak из 32767").apply()
        }
        if (track != null && usedUsage != usageNow()) release()           // гарнитуру подключили/отключили: следующая фраза пойдёт на новый выход
        if (track == null || rate != a.rate) {
            release(); rate = a.rate
            val usage = usageNow(); usedUsage = usage
            if (usage == AudioAttributes.USAGE_VOICE_COMMUNICATION) Route.enterComm(ctx)
            track = AudioTrack.Builder()
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setAudioAttributes(AudioAttributes.Builder().setUsage(usage)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setBufferSizeInBytes(rate * 2 * 8).setTransferMode(AudioTrack.MODE_STREAM).build()
            track!!.setVolume(1f)
            if (android.os.Build.VERSION.SDK_INT >= 31) runCatching { track!!.setStartThresholdInFrames(maxOf(1, rate / 20)) }   // Android 12+: иначе трек ждёт, пока заполнится весь буфер (8 с), и короткая фраза не звучит вовсе
            if (!forcedNoPref) {
                runCatching { track!!.setPreferredDevice(Route.target(ctx)) }          // Bluetooth-гарнитура или наушники, если подключены
                devCb = Route.watch(ctx) { runCatching { track?.setPreferredDevice(Route.target(ctx)) } }
            }
            track!!.play(); frames = 0
        }
        val g = Cfg.dubVolPct(ctx) / 100f                                  // live setting from the menus
        track!!.setVolume(g.coerceAtMost(1f))
        val pcm = if (g > 1.01f)                                           // above 100 %: boost with soft limiting
            ShortArray(a.pcm.size) { (kotlin.math.tanh(a.pcm[it] / 32768.0 * g) / kotlin.math.tanh(g.toDouble()) * 32767).toInt().toShort() }
        else a.pcm
        pending.add(a.pcm); track!!.write(pcm, 0, pcm.size); frames += pcm.size
    }
    suspend fun finish() {
        val t0 = track ?: run { first = true; return }
        val limit = System.currentTimeMillis() + frames * 1000 / rate + 2500
        var t = t0
        var note = ""
        delay(700)
        if (head(t) == 0 && forcedUsage == null) {            // Android 17 / гарнитура: трек создан, но звук не идёт — пробуем другие способы вывода
            val tries = listOf(AudioAttributes.USAGE_MEDIA to true, AudioAttributes.USAGE_GAME to true, AudioAttributes.USAGE_ALARM to true, AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE to true)
            for ((u, np) in tries) {
                val data = ArrayList(pending)
                release(); forcedUsage = u; forcedNoPref = np
                for (d in data) write(Audio(d, rate, "повтор"))
                t = track ?: break
                delay(700)
                note += " [способ usage=$u: " + (if (head(t) > 0) "играет" else "нет") + "]"
                if (head(t) > 0) break
                forcedUsage = null; forcedNoPref = false
            }
            if (head(t) == 0) {
                forcedUsage = null; forcedNoPref = false
                val act = runCatching { ctx.getSystemService(AudioManager::class.java).activePlaybackConfigurations.size }.getOrDefault(-1)
                note += " [состояние трека ${t.playState}, активных потоков $act — звук не пошёл ни одним способом; аварийно: системный голос, канал перевода → медиа]"
                Cfg.p(ctx).edit().putInt("dub_ch", 0).putBoolean("dub_ch_auto", true).apply()          // дальше оригинал не глушим, перевод идёт обычным звуком: слышно всегда
                Duck.restore(ctx)
                val txt = lastText; val lg = lastLang
                release()
                if (txt != null && lg != null) runCatching { Engines.lastResort(ctx, txt, lg) }
                val sp0 = ctx.getSharedPreferences("b", android.content.Context.MODE_PRIVATE)
                sp0.edit().putString("dub_info", (sp0.getString("dub_info", "") ?: "") + note).apply()
                return
            }
        }
        while (head(t).toLong() < frames && System.currentTimeMillis() < limit) delay(20)
        val am = ctx.getSystemService(AudioManager::class.java)
        val route = runCatching { t.routedDevice?.type }.getOrNull()
        val sp = ctx.getSharedPreferences("b", android.content.Context.MODE_PRIVATE)
        sp.edit().putString("dub_info", (sp.getString("dub_info", "") ?: "") +
            ", вывод: ${Route.name(Route.best(ctx))} (тип ${route ?: "?"}), медиа ${am.getStreamVolume(AudioManager.STREAM_MUSIC)}/${am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}, " +
            "проиграно ${head(t)}/$frames$note").apply()
        delay(60); release()
    }
    fun release() { pending.clear(); Route.leaveComm(ctx); Route.unwatch(ctx, devCb); devCb = null; track?.let { runCatching { it.stop(); it.release() } }; track = null; first = true }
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
