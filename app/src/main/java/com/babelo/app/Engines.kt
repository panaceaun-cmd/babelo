package com.babelo.app

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.google.mlkit.nl.translate.*
import com.k2fsa.sherpa.onnx.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

fun mlKitSupports(tag: String) = TranslateLanguage.fromLanguageTag(tag) != null

/** Keeps letters, digits and plain punctuation: odd symbols can upset speech engines. */
fun cleanTts(t: String) = t.replace(Regex("[^\\p{L}\\p{N}\\s.,!?;:'\"()\\-–—…]"), " ").replace(Regex("\\s+"), " ").trim()

fun peakOf(a: Audio): Int { var p = 0; for (s in a.pcm) p = maxOf(p, kotlin.math.abs(s.toInt())); return p }

/** One instance of each engine at a time; old ones are released (no memory build-up when switching models). */
object Engines {
    lateinit var stt: Stt; lateinit var translator: Translator; lateinit var tts: Tts
    private var sttObj: SherpaStt? = null
    private var sttKey: String? = null
    private var piper: SherpaTts? = null
    private var sys: SystemTtsEngine? = null
    private var ttsObj: Tts? = null

    @Synchronized fun initTts(ctx: Context) {
        if (ttsObj != null) return
        val app = ctx.applicationContext
        piper = SherpaTts(File(ModelStore.root(app), "espeak-ng-data"), { Cfg.speedPct(app) / 100f * Cfg.speedBoost }, app) { l -> ModelStore.voiceDir(app, l) }
        sys = SystemTtsEngine(app)
        ttsObj = RouterTts(app, piper!!, sys!!); tts = ttsObj!!
    }

    private var mlkit: MlKitTranslator? = null
    @Synchronized fun init(ctx: Context) {
        val app = ctx.applicationContext
        if (Cfg.offline(app)) {
            val size = Cfg.whisper(app); val key = "$size/${Cfg.threads(app)}"
            if (sttKey != key) {
                sttObj?.release(); sttObj = null; sttKey = null
                sttObj = SherpaStt(File(ModelStore.root(app), "whisper"), size, Cfg.threads(app)); sttKey = key
            }
            stt = sttObj!!
            if (mlkit == null) mlkit = MlKitTranslator()
            translator = mlkit!!
        } else {                                              // онлайн: тяжёлые модели в память не грузим
            stt = FallbackStt(app); translator = FallbackTranslator(app)     // онлайн; если нет ответа — локальные модели (если скачаны)
        }
        initTts(app)
    }

    /** Локальные модели для запасного варианта (создаются только когда понадобились). */
    @Synchronized fun localStt(app: Context): Stt {
        val size = Cfg.whisper(app); val key = "$size/${Cfg.threads(app)}"
        if (sttKey != key || sttObj == null) {
            sttObj?.release(); sttObj = null; sttKey = null
            sttObj = SherpaStt(File(ModelStore.root(app), "whisper"), size, Cfg.threads(app)); sttKey = key
        }
        return sttObj!!
    }
    @Synchronized fun localTranslator(): Translator { if (mlkit == null) mlkit = MlKitTranslator(); return mlkit!! }

    fun isSystemVoice(ctx: Context, lang: String) = Cfg.voiceId(ctx, lang)?.startsWith("sys") == true
    suspend fun speakSystem(ctx: Context, text: String, lang: String) { initTts(ctx); sys!!.speak(text, lang) }
    /** Последняя надежда: системный синтезатор говорит сам, обычным звуком (канал «медиа»). */
    suspend fun lastResort(ctx: Context, text: String, lang: String) { initTts(ctx); sys!!.lastResort(text, lang) }
    suspend fun sysSynth(ctx: Context, text: String, lang: String): Audio { initTts(ctx); return sys!!.synth(text, lang) }
    suspend fun sayNow(ctx: Context, text: String, lang: String, rate: Float) { initTts(ctx); sys!!.say(text, lang, rate) }
    /** Фраза ставится в очередь: договаривается до конца, следующая звучит после неё. */
    suspend fun sayQueued(ctx: Context, text: String, lang: String, rate: Float) { initTts(ctx); sys!!.say(text, lang, rate, true) }
    fun isSpeaking(): Boolean = sys?.speaking() == true
    fun stopSpeaking() { runCatching { sys?.stop() } }

    @Synchronized fun release() {
        runCatching { sttObj?.release() }; sttObj = null; sttKey = null
        runCatching { piper?.release() }; piper = null
        runCatching { sys?.shutdown() }; sys = null; ttsObj = null
    }
}

class SherpaStt(dir: File, size: String, threads: Int) : Stt {
    private val rec: OfflineRecognizer = OfflineRecognizer(config = OfflineRecognizerConfig(
        featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
        modelConfig = OfflineModelConfig(
            whisper = OfflineWhisperModelConfig(
                encoder = File(dir, "$size-encoder.int8.onnx").path, decoder = File(dir, "$size-decoder.int8.onnx").path,
                language = "", task = "transcribe"),          // "" = auto-detect language
            tokens = File(dir, "$size-tokens.txt").path, numThreads = threads, provider = "cpu")))
    override suspend fun transcribe(pcm: ShortArray, rate: Int, hint: String?): Pair<String, String> {
        val st = rec.createStream()
        st.acceptWaveform(FloatArray(pcm.size) { pcm[it] / 32768f }, rate)
        rec.decode(st)
        val r = rec.getResult(st); st.release()
        return r.text.trim() to r.lang.replace(Regex("[^a-zA-Z-]"), "").ifBlank { hint ?: "en" }
    }
    fun release() = rec.release()
}

class MlKitTranslator : Translator {
    private val cache = HashMap<String, com.google.mlkit.nl.translate.Translator>()
    override suspend fun translate(text: String, from: String, to: String): String {
        val src = TranslateLanguage.fromLanguageTag(from) ?: return text
        val dst = TranslateLanguage.fromLanguageTag(to) ?: return text
        val t = cache.getOrPut("$src>$dst") {
            Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(src).setTargetLanguage(dst).build())
        }
        t.downloadModelIfNeeded().await()    // instant when the pack is already on the device
        return t.translate(text).await()
    }
    /** Download both language packs of a pair (needs internet once). */
    suspend fun prepare(from: String, to: String) {
        val s = TranslateLanguage.fromLanguageTag(from) ?: return
        val d = TranslateLanguage.fromLanguageTag(to) ?: return
        val c = Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(s).setTargetLanguage(d).build())
        c.downloadModelIfNeeded().await(); c.close()
    }
}

/** Piper voices at their NATIVE sample rate (no resampling). */
class SherpaTts(private val espeak: File, private val speed: () -> Float, private val ctx: Context, private val voiceDir: (String) -> File) : Tts {
    private val cache = HashMap<String, OfflineTts>()
    private val verified = HashSet<String>()
    private fun engine(lang: String): OfflineTts {
        val d = voiceDir(lang)
        return cache.getOrPut(d.path) {
            OfflineTts(config = OfflineTtsConfig(model = OfflineTtsModelConfig(
                vits = OfflineTtsVitsModelConfig(model = "${d.path}/model.onnx", tokens = "${d.path}/tokens.txt",
                    dataDir = espeak.path, noiseScale = 0.5f, noiseScaleW = 0.6f),
                numThreads = 4)))
        }
    }
    override suspend fun synth(text: String, lang: String): Audio {
        // Страховка от аварии голоса: перед первым использованием голоса в процессе помечаем его; если процесс упал (сбой в нативной библиотеке), при следующем запуске голос сбрасывается на голос телефона
        val vkey = lang + "|" + voiceDir(lang).name
        val first = verified.add(vkey)
        if (first) Cfg.p(ctx).edit().putString("voice_trial", "$lang|${Cfg.voiceId(ctx, lang)}").commit()
        val a = engine(lang).generate(text, sid = 0, speed = speed())
        if (first) Cfg.p(ctx).edit().remove("voice_trial").commit()
        var peak = 0f; for (x in a.samples) peak = maxOf(peak, kotlin.math.abs(x))
        val gain = if (peak > 0.001f) (0.95f / peak).coerceIn(0.5f, 8f) else 1f     // normalise loudness
        return Audio(ShortArray(a.samples.size) { (a.samples[it] * gain).coerceIn(-1f, 1f).times(32767).toInt().toShort() },
            a.sampleRate, "Piper")
    }
    fun release() { cache.values.forEach { runCatching { it.release() } }; cache.clear() }
}

/** The phone's own speech engine (Google / Samsung): always available fallback, also selectable as a voice. */
class SystemTtsEngine(private val ctx: Context) {
    private var tts: TextToSpeech? = null
    private val viaScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
    private var viaJob: kotlinx.coroutines.Job? = null
    private var viaPlayer: DubPlayer? = null

    /** Гарнитура подключена: системный голос синтезируется в аудио и играет нашим проигрывателем прямо в гарнитуру. */
    private suspend fun playViaTrack(text: String, lang: String, rate: Float?) {
        val t = ensure(); configure(t, lang); if (rate != null) t.setSpeechRate(rate)
        val a = synth(text, lang)
        val d = DubPlayer(ctx); viaPlayer = d
        try { d.write(a); d.finish() } finally { d.release() }
    }

    private suspend fun ensure(): TextToSpeech {
        tts?.let { return it }
        val d = CompletableDeferred<Boolean>()
        val t = TextToSpeech(ctx) { st -> d.complete(st == TextToSpeech.SUCCESS) }
        if (withTimeoutOrNull(8000) { d.await() } != true) {
            runCatching { t.shutdown() }
            throw IllegalStateException("системный синтезатор речи не запустился")
        }
        tts = t; return t
    }

    private fun configure(t: TextToSpeech, lang: String) {
        val r = t.setLanguage(Locale.forLanguageTag(lang))
        if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED)
            throw IllegalStateException("в системном синтезаторе нет языка $lang (Настройки → Общие → Синтез речи)")
        val want = Cfg.voiceId(ctx, lang)?.removePrefix("sys")?.removePrefix(":")
        if (!want.isNullOrBlank()) t.voices?.firstOrNull { it.name == want }?.let { t.setVoice(it) }
        t.setSpeechRate(Cfg.speedPct(ctx) / 100f)
    }

    /** The phone's engine plays by itself (its own audio path) and we wait until it has finished. */
    suspend fun speak(text: String, lang: String) {
        try { speakDirect(text, lang) }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Throwable) {                                        // direct playback failed: new synthesizer + our own player
            Cfg.p(ctx).edit().putString("dub_info", "прямой голос не сработал (${e.message}) — запасной путь через свой плеер").apply()
            runCatching { tts?.shutdown() }; tts = null
            playViaTrack(text, lang, null)
        }
    }

    /** Системный голос напрямую, обычным звуком: канал «медиа», оригинал не глушится. */
    suspend fun lastResort(text: String, lang: String) {
        val t = ensure(); configure(t, lang)
        t.setAudioAttributes(android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_MEDIA)
            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
        val done = CompletableDeferred<Boolean>(); val id = "r" + System.nanoTime()
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(u: String?) {}
            override fun onDone(u: String?) { if (u == id) done.complete(true) }
            override fun onError(u: String?) { if (u == id) done.complete(false) }
            override fun onError(u: String?, code: Int) { if (u == id) done.complete(false) }
        })
        if (t.speak(text, TextToSpeech.QUEUE_FLUSH, Bundle(), id) == TextToSpeech.SUCCESS) withTimeoutOrNull(30000) { done.await() }
    }

    private suspend fun speakDirect(text: String, lang: String) {
        playViaTrack(text, lang, null); return                      // всегда через свой проигрыватель: так видно, пошёл ли звук, и есть запасные пути
        @Suppress("UNREACHABLE_CODE")
        if (Route.best(ctx) != null) { playViaTrack(text, lang, null); return }
        val t = ensure()
        configure(t, lang)
        val usage = Route.usage(ctx)
        t.setAudioAttributes(android.media.AudioAttributes.Builder().setUsage(usage)
            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
        val done = CompletableDeferred<Boolean>(); val id = "s" + System.nanoTime()
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(u: String?) {}
            override fun onDone(u: String?) { if (u == id) done.complete(true) }
            override fun onError(u: String?) { if (u == id) done.complete(false) }
            override fun onError(u: String?, code: Int) { if (u == id) done.complete(false) }
        })
        val params = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, (Cfg.dubVolPct(ctx) / 100f).coerceIn(0.05f, 1f)) }
        val am = ctx.getSystemService(android.media.AudioManager::class.java)
        ctx.getSharedPreferences("b", Context.MODE_PRIVATE).edit().putString("dub_info",
            "системный голос напрямую, канал ${Cfg.dubChannel(ctx)}, медиа ${am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)}/${am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)}").apply()
        try {
            if (t.speak(text, TextToSpeech.QUEUE_FLUSH, params, id) != TextToSpeech.SUCCESS) throw IllegalStateException("синтезатор отклонил запрос")
            val ok = withTimeoutOrNull(60000) { done.await() }
            if (ok == null) throw IllegalStateException("озвучка не завершилась за 60 с")
            if (!ok) throw IllegalStateException("системный синтезатор не смог озвучить фразу")
        } finally { if (!done.isCompleted) runCatching { t.stop() } }
    }
    /** Starts speaking at once and returns (the synchronous mode schedules phrases by video time). */
    suspend fun say(text: String, lang: String, rate: Float, queued: Boolean = false) {
        if (true) {
            val prev = viaJob
            if (!queued) { prev?.cancel(); viaPlayer?.release() }
            viaJob = viaScope.launch { if (queued) prev?.join(); runCatching { playViaTrack(text, lang, rate) } }
            return
        }
        val t = ensure()
        configure(t, lang)
        t.setSpeechRate(rate)
        val usage = Route.usage(ctx)
        t.setAudioAttributes(android.media.AudioAttributes.Builder().setUsage(usage)
            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
        val params = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, (Cfg.dubVolPct(ctx) / 100f).coerceIn(0.05f, 1f)) }
        if (t.speak(text, if (queued) TextToSpeech.QUEUE_ADD else TextToSpeech.QUEUE_FLUSH, params, "y" + System.nanoTime()) != TextToSpeech.SUCCESS)
            throw IllegalStateException("синтезатор отклонил запрос")
    }
    fun stop() { runCatching { tts?.stop() }; viaJob?.cancel(); runCatching { viaPlayer?.release() } }
    fun speaking(): Boolean = runCatching { tts?.isSpeaking == true }.getOrDefault(false) || viaJob?.isActive == true

    suspend fun synth(text: String, lang: String): Audio {
        val t = ensure()
        configure(t, lang)
        val f = File(ctx.cacheDir, "sys_tts.wav"); f.delete()
        val done = CompletableDeferred<Boolean>(); val id = "b" + System.nanoTime()
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(u: String?) {}
            override fun onDone(u: String?) { if (u == id) done.complete(true) }
            override fun onError(u: String?) { if (u == id) done.complete(false) }
            override fun onError(u: String?, code: Int) { if (u == id) done.complete(false) }
        })
        if (t.synthesizeToFile(text, Bundle(), f, id) != TextToSpeech.SUCCESS) throw IllegalStateException("синтезатор отклонил запрос")
        if (withTimeoutOrNull(25000) { done.await() } != true) throw IllegalStateException("системный синтез не завершился")
        return readWav(f).also { it.text = text; it.lang = lang }
    }

    private fun readWav(f: File): Audio {
        val b = f.readBytes()
        require(b.size > 44) { "системный синтезатор вернул пустой файл" }
        val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        var p = 12; var rate = 22050; var ch = 1; var bits = 16; var off = -1; var len = 0
        while (p + 8 <= b.size) {
            val id = String(b, p, 4); val l = bb.getInt(p + 4)
            if (id == "fmt ") { ch = bb.getShort(p + 10).toInt(); rate = bb.getInt(p + 12); bits = bb.getShort(p + 22).toInt() }
            else if (id == "data") { off = p + 8; len = if (l <= 0 || off + l > b.size) b.size - off else l; break }
            p += 8 + l + (l and 1)
        }
        require(off >= 0 && bits == 16 && ch >= 1) { "неподдерживаемый формат звука системного синтезатора" }
        val n = len / 2 / ch
        val pcm = ShortArray(n) { i ->
            if (ch == 1) bb.getShort(off + i * 2)
            else ((bb.getShort(off + i * 2 * ch).toInt() + bb.getShort(off + i * 2 * ch + 2).toInt()) / 2).toShort()
        }
        var peak = 0; for (s in pcm) peak = maxOf(peak, kotlin.math.abs(s.toInt()))
        val gain = if (peak > 100) (30000f / peak).coerceIn(0.5f, 6f) else 1f
        return Audio(ShortArray(n) { (pcm[it] * gain).toInt().coerceIn(-32768, 32767).toShort() }, rate, "системный голос")
    }

    fun shutdown() { runCatching { tts?.shutdown() }; tts = null }
}

/** Chosen voice -> its engine. If a Piper voice gives silence or fails, the phone's own voice speaks instead. */
class RouterTts(private val ctx: Context, private val piper: SherpaTts, private val sys: SystemTtsEngine) : Tts {
    override suspend fun synth(text: String, lang: String): Audio {
        val id = Cfg.voiceId(ctx, lang)
        if (id != null && id.startsWith("sys")) return sys.synth(text, lang)
        val a = runCatching { piper.synth(text, lang) }.getOrNull()
        if (a != null && a.pcm.size > a.rate / 10 && peakOf(a) > 300) { a.text = text; a.lang = lang; return a }
        val s = sys.synth(text, lang)
        return Audio(s.pcm, s.rate, "системный голос (Piper не дал звук)")
    }
}
