package com.babelo.app.sv

import com.babelo.app.R

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioManager
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.Spannable
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.googlecode.tesseract.android.TessBaseAPI
import java.util.Locale

/** Читает область экрана (MediaProjection), распознаёт текст (Tesseract), при необходимости переводит (ML Kit) и озвучивает (TextToSpeech). */
class SubtitleService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var thread: HandlerThread? = null
    private var worker: Handler? = null
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var tess: TessBaseAPI? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var translator: Translator? = null
    private var translatorReady = false
    companion object { @Volatile var active = false }
    @Volatile private var running = false
        set(v) { field = v; active = v }
    @Volatile private var paused = false
    @Volatile private var picking = false
    private var cand = ""
    private var candCount = 0
    private var last = ""
    private var ttsLang = "ru"
    private var wantTrans = false                    // нужен ли перевод (онлайн — Google, офлайн — ML Kit)
    @Volatile private var piperTrack: android.media.AudioTrack? = null
    @Volatile private var piperGen = 0
    private var sw = 0
    private var sh = 0
    private lateinit var wm: WindowManager
    private lateinit var prefs: SharedPreferences
    private var panel: LinearLayout? = null
    private var picker: PickerView? = null
    private var trView: TextView? = null
    private var dot: StatusDot? = null
    @Volatile private var curBox: Rect? = null
    @Volatile private var curLineH = 0
    private var trText = ""
    private var emptyCount = 0
    private var uttN = 0
    private var ttsA: TextToSpeech? = null          // голос языка оригинала (режимы «оригинал, затем перевод»)
    private var ttsAReady = false
    private var ocrCode = "en"
    private var speakCode = "ru"
    private class Item(val text: String, val orig: Boolean, val plate: String?, val below: Boolean)
    private val q = ArrayDeque<Item>()
    private var cur: Item? = null
    private var curId = ""
    private var curStart = 0L
    @Volatile private var textGone = false
    private var chip: TextView? = null
    private var chipLp: WindowManager.LayoutParams? = null
    private var menuView: LinearLayout? = null
    private var offerView: LinearLayout? = null
    private var pickNew = false
    private var panelLp: WindowManager.LayoutParams? = null
    private var lagSince = 0L
    private var lagCool = 0L
    private var videoPaused = false
    private var pausedAt = 0L
    private var drainedSince = 0L

    private fun toast(t: String) = main.post { Toast.makeText(applicationContext, t, Toast.LENGTH_LONG).show() }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    override fun attachBaseContext(newBase: Context) { super.attachBaseContext(wrapUi(newBase)) }
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") { stopSelf(); return START_NOT_STICKY }
        if (running) return START_NOT_STICKY
        startFg()
        val code = intent?.getIntExtra("code", 0) ?: 0
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) intent?.getParcelableExtra("data", Intent::class.java)
        else @Suppress("DEPRECATION") intent?.getParcelableExtra("data")
        if (data == null) { stopSelf(); return START_NOT_STICKY }
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        prefs = getSharedPreferences("cfg", MODE_PRIVATE)
        val ocr = LANGS.firstOrNull { it.code == prefs.getString("ocr", "en") } ?: LANGS[11]
        ttsLang = prefs.getString("tts", "ru") ?: "ru"
        val wantTr = prefs.getBoolean("translate", true) && ocr.code != ttsLang
        val speakCode = if (wantTr || prefs.getBoolean("translate", true)) ttsLang else ocr.code
        val also = prefs.getBoolean("ocr2", false) && ocr.tess != "eng"
        val tessLang = if (also) ocr.tess + "+eng" else ocr.tess
        val (w, h) = realSize(this); sw = w; sh = h
        running = true
        thread = HandlerThread("ocr").also { it.start() }
        worker = Handler(thread!!.looper)

        ocrCode = ocr.code
        this.speakCode = speakCode
        tts = makeTts(speakCode, true) { ttsReady = true }
        if (ocr.code != speakCode) ttsA = makeTts(ocr.code, false) { ttsAReady = true } else ttsA = null
        wantTrans = wantTr
        if (wantTr) setupTranslator(ocr.code, ttsLang)
        if (com.babelo.app.Cfg.offline(this)) prepareOfflineVoices(setOf(speakCode, ocr.code))
        main.post { addPanel(); addChip(); lagLoop() }

        worker!!.post {
            try {
                if (!downloadTess(this, ocr.tess) || (also && !downloadTess(this, "eng"))) {
                    toast(getString(R.string.data_fail)); main.post { stopSelf() }; return@post
                }
                val api = TessBaseAPI()
                if (!api.init(filesDir.absolutePath, tessLang)) { toast(getString(R.string.ocr_fail)); main.post { stopSelf() }; return@post }
                api.pageSegMode = TessBaseAPI.PageSegMode.PSM_AUTO
                tess = api
                startProjection(code, data)
                toast(getString(R.string.running))
                loop()
            } catch (e: Exception) {
                toast(getString(R.string.err, e.message ?: "")); main.post { stopSelf() }
            }
        }
        return START_NOT_STICKY
    }

    private fun makeTts(code: String, useVoice: Boolean, ready: () -> Unit): TextToSpeech {
        val holder = arrayOfNulls<TextToSpeech>(1)
        holder[0] = TextToSpeech(this) { st ->
            val t = holder[0]
            if (st == TextToSpeech.SUCCESS && t != null) {
                val tag = LANGS.firstOrNull { it.code == code }?.tag ?: code
                val r = t.setLanguage(Locale.forLanguageTag(tag))
                if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED)
                    toast(getString(R.string.tts_missing, code))
                val vn = prefs.getString("voice", "") ?: ""
                if (useVoice && vn.isNotEmpty()) {
                    val vo = t.voices?.firstOrNull { it.name == vn }
                    if (vo != null) t.setVoice(vo)
                }
                t.setSpeechRate(prefs.getInt("rate", 100) / 100f)
                t.setPitch(prefs.getInt("pitch", 100) / 100f)
                t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) { main.post { utteranceDone(id) } }
                    @Deprecated("Deprecated in Java") override fun onError(id: String?) { main.post { utteranceDone(id) } }
                    override fun onRangeStart(id: String?, start: Int, end: Int, frame: Int) {
                        if (id == curId) main.post { if (id == curId) highlight(start, end) }
                    }
                })
                ready()
            } else toast(getString(R.string.tts_fail))
        }
        return holder[0]!!
    }

    private fun startFg() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel("sv", getString(R.string.app_title), NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 1, Intent(this, SubtitleService::class.java).setAction("STOP"), PendingIntent.FLAG_IMMUTABLE)
        val n: Notification = NotificationCompat.Builder(this, "sv")
            .setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
            .setContentIntent(PendingIntent.getActivity(this, 11, Intent(this, SvActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text))
            .addAction(0, getString(R.string.notif_stop), stop).setOngoing(true).build()
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
        ServiceCompat.startForeground(this, 1, n, type)
    }

    /** Офлайн-режим: общая с Video Translation база. Голоса Piper для языков озвучки выбираем и скачиваем сами. */
    private fun prepareOfflineVoices(langs: Set<String>) {
        Thread {
            try {
                com.babelo.app.ModelStore.loadCatalog(applicationContext)
                val bp = com.babelo.app.Cfg.p(this)
                for (l in langs) {
                    if (!bp.contains("voice_$l")) com.babelo.app.ModelStore.voicesFor(l).firstOrNull()?.let { bp.edit().putString("voice_$l", it.id).apply() }
                    if (!com.babelo.app.ModelStore.isSystemVoice(this, l) && !com.babelo.app.ModelStore.voiceReady(this, l)) {
                        toast("Скачиваю голос для языка $l (один раз)…")
                        com.babelo.app.ModelStore.download(applicationContext, l, false) { _, _ -> }
                        toast("Голос $l готов")
                    }
                }
            } catch (e: Exception) { toast("Голос не скачан: " + (e.message ?: "")) }
        }.start()
    }

    private fun setupTranslator(src: String, dst: String) {
        val s = TranslateLanguage.fromLanguageTag(src); val d = TranslateLanguage.fromLanguageTag(dst)
        if (!com.babelo.app.Cfg.offline(this)) {                // онлайн: языковые пакеты не качаем; если уже стоят — это запасной вариант
            if (s != null && d != null) {
                val mm = com.google.mlkit.common.model.RemoteModelManager.getInstance()
                mm.isModelDownloaded(com.google.mlkit.nl.translate.TranslateRemoteModel.Builder(s).build()).addOnSuccessListener { a ->
                    mm.isModelDownloaded(com.google.mlkit.nl.translate.TranslateRemoteModel.Builder(d).build()).addOnSuccessListener { b ->
                        if (a && b) {
                            translator = Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(s).setTargetLanguage(d).build())
                            translatorReady = true
                        }
                    }
                }
            }
            return
        }
        if (s == null || d == null) { toast(getString(R.string.tr_unsupported)); return }
        val t = Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(s).setTargetLanguage(d).build())
        translator = t
        toast(getString(R.string.tr_loading))
        t.downloadModelIfNeeded().addOnSuccessListener { translatorReady = true; toast(getString(R.string.tr_ready)) }
            .addOnFailureListener { toast(getString(R.string.tr_fail)) }
    }

    private fun startProjection(code: Int, data: Intent) {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = mpm.getMediaProjection(code, data)
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { main.post { stopSelf() } }
        }, main)
        projection = mp
        val r = ImageReader.newInstance(sw, sh, PixelFormat.RGBA_8888, 2)
        reader = r
        display = mp.createVirtualDisplay("sv", sw, sh, resources.displayMetrics.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, null)
    }

    private fun loop() {
        if (!running) return
        try { tick() } catch (e: Exception) { /* пропускаем кадр */ }
        worker?.postDelayed({ loop() }, prefs.getInt("interval", 700).toLong().coerceIn(200, 3000))
    }

    /** Область субтитров в пикселях экрана: нарисованный прямоугольник или полоса по ползункам. */
    private fun region(): Rect {
        val rl = prefs.getInt("rl", -1); val rt = prefs.getInt("rt", -1)
        val rr = prefs.getInt("rr", -1); val rb = prefs.getInt("rb", -1)
        val r = if (rr > rl && rb > rt && rl >= 0 && rt >= 0) Rect(rl, rt, rr, rb) else {
            val top = prefs.getInt("top", 70); val hp = prefs.getInt("h", 25)
            Rect(0, sh * top / 100, sw, sh * (top + hp).coerceAtMost(100) / 100)
        }
        r.left = r.left.coerceIn(0, sw - 4); r.top = r.top.coerceIn(0, sh - 4)
        r.right = r.right.coerceIn(r.left + 4, sw); r.bottom = r.bottom.coerceIn(r.top + 4, sh)
        return r
    }

    private fun tick() {
        if (paused || picking) return
        // перевод закрывает оригинал: на долю секунды делаем его прозрачным, чтобы увидеть, что под ним
        val ov = trView
        val covering = ov != null && ov.visibility == View.VISIBLE && ov.alpha > 0.5f
        if (covering) { main.post { ov?.alpha = 0f }; try { Thread.sleep(140) } catch (_: Exception) {} }
        val img = reader?.acquireLatestImage()
        if (img == null) { if (covering) main.post { ov?.alpha = 1f }; return }
        var rx = 0; var ry = 0
        val bmp: Bitmap
        try {
            val pl = img.planes[0]
            val pad = pl.rowStride - pl.pixelStride * img.width
            val full = Bitmap.createBitmap(img.width + pad / pl.pixelStride, img.height, Bitmap.Config.ARGB_8888)
            full.copyPixelsFromBuffer(pl.buffer)
            val r = region()
            val x = r.left.coerceIn(0, img.width - 4); val y = r.top.coerceIn(0, img.height - 4)
            rx = x; ry = y
            bmp = Bitmap.createBitmap(full, x, y, r.width().coerceAtMost(img.width - x), r.height().coerceAtMost(img.height - y))
        } finally { img.close(); if (covering) main.post { ov?.alpha = 1f } }
        val api = tess ?: return
        api.setImage(bmp)
        val text = (api.getUTF8Text() ?: "").replace(Regex("\\s+"), " ").trim()
        if (text.length < 3 || text.count { it.isLetter() } * 2 < text.length) {
            cand = ""; candCount = 0
            if (++emptyCount >= 2) {
                emptyCount = 0; last = ""; textGone = true
                main.post { if (cur == null && q.isEmpty()) hideOverlay() }
            }
            return
        }
        emptyCount = 0; textGone = false
        val sim = prefs.getInt("sim", 80) / 100.0
        if (dice(text, last) > sim) return
        if (dice(text, cand) > 0.8) candCount++ else { cand = text; candCount = 1 }
        if (candCount >= prefs.getInt("stable", 2)) {
            last = text; cand = ""; candCount = 0
            if (prefs.getBoolean("ovtr", true)) textBox(api, rx, ry)
            say(text)
        }
    }

    /** Рамка распознанных строк (в координатах экрана) и средняя высота строки: сюда ляжет перевод. */
    private fun textBox(api: TessBaseAPI, ox: Int, oy: Int) {
        try {
            val it = api.resultIterator ?: return
            var u: Rect? = null; var n = 0; var hs = 0
            it.begin()
            do {
                val r = it.getBoundingRect(TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE)
                val conf = it.confidence(TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE)
                if (r != null && conf >= 40 && r.width() > 8 && r.height() > 8) {
                    val rr = Rect(r.left + ox, r.top + oy, r.right + ox, r.bottom + oy)
                    if (u == null) u = rr else u.union(rr)
                    n++; hs += r.height()
                }
            } while (it.next(TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE))
            it.delete()
            curBox = u; curLineH = if (n > 0) hs / n else 0
        } catch (_: Exception) { curBox = null }
    }

    private fun dice(a: String, b: String): Double {
        if (a.length < 2 || b.length < 2) return if (a == b) 1.0 else 0.0
        val x = a.lowercase().windowed(2).groupingBy { it }.eachCount()
        val y = b.lowercase().windowed(2).groupingBy { it }.eachCount()
        var common = 0
        for ((k, v) in x) common += minOf(v, y[k] ?: 0)
        return 2.0 * common / (a.length - 1 + b.length - 1)
    }

    private fun curMode() = prefs.getString("submode", Areas.DEFAULT_MODE) ?: Areas.DEFAULT_MODE

    private fun splitUnits(src: String, mode: String): List<String> {
        fun sents() = src.split(Regex("(?<=[.!?…])\\s+")).map { it.trim() }.filter { it.isNotEmpty() }
        return when (mode) {
            "sent" -> sents()
            "phrase" -> src.split(Regex("(?<=[,;:.!?…])\\s+|\\s+[—–-]\\s+")).map { it.trim() }.filter { it.isNotEmpty() }
            else -> {
                val w = Regex("[\\p{L}\\p{N}]+(?:['’\\-][\\p{L}\\p{N}]+)*").findAll(src).map { it.value }.toList()
                if (w.size > 40) sents() else w
            }
        }
    }

    /** Один перевод: онлайн (Google) — запасной вариант ML Kit, если пакеты скачаны; офлайн — ML Kit. */
    private fun trOne(text: String, ok: (String) -> Unit, fail: () -> Unit) {
        val local = {
            val t = translator
            if (t != null && translatorReady) t.translate(text).addOnSuccessListener { ok(it) }.addOnFailureListener { fail() } else fail()
        }
        if (com.babelo.app.Cfg.offline(this)) { local(); return }
        Thread {
            val r = runCatching { com.babelo.app.Online.translate(text, ocrCode, ttsLang) }.getOrNull()
            main.post { if (!r.isNullOrBlank()) ok(r) else local() }
        }.start()
    }

    private fun say(text: String) {
        val mode = curMode()
        if (!wantTrans || mode == "orig") { done(text, null, mode, null, null); return }
        if (com.babelo.app.Cfg.offline(this) && (translator == null || !translatorReady)) { done(text, null, mode, null, null); return }
        if (mode == "word" || mode == "phrase" || mode == "sent") {
            val units = splitUnits(text, mode).take(60)
            if (units.isEmpty()) { done(text, null, mode, null, null); return }
            val res = arrayOfNulls<String>(units.size)
            val left = java.util.concurrent.atomic.AtomicInteger(units.size)
            units.forEachIndexed { i, u ->
                trOne(u, { res[i] = it; if (left.decrementAndGet() == 0) done(text, null, mode, units, res.map { it ?: "" }) },
                         { res[i] = u; if (left.decrementAndGet() == 0) done(text, null, mode, units, res.map { it ?: "" }) })
            }
        } else {
            trOne(text, { done(text, it, mode, null, null) }, { done(text, null, mode, null, null) })
        }
    }

    /** Строит очередь озвучки для выбранного режима: что произнести, каким голосом и что показать на плашке. */
    private fun done(orig: String, tr: String?, mode: String, units: List<String>?, trUnits: List<String>?) {
        val ovOn = prefs.getBoolean("ovtr", true)
        val hl = prefs.getBoolean("ovhl", true)
        val items = mutableListOf<Item>()
        val hasTr = tr != null && tr != orig
        if (units != null && trUnits != null) {
            LogStore.add(orig + "\n→ " + trUnits.joinToString(" "))
            for (i in units.indices) {
                items.add(Item(units[i], true, if (ovOn) units[i] else null, true))
                if (trUnits[i].isNotBlank()) items.add(Item(trUnits[i], false, if (ovOn) trUnits[i] else null, true))
            }
        } else if (!hasTr) {
            LogStore.add(orig)
            items.add(Item(orig, true, if (ovOn && hl) orig else null, false))
        } else {
            LogStore.add("$orig\n→ $tr")
            when (mode) {
                "keep" -> items.add(Item(tr!!, false, if (ovOn) tr else null, true))
                "all" -> { items.add(Item(orig, true, if (ovOn) orig else null, true)); items.add(Item(tr!!, false, if (ovOn) tr else null, true)) }
                else -> items.add(Item(tr!!, false, if (ovOn) tr else null, false))
            }
        }
        dot?.flash()
        main.post { enqueue(items) }
    }

    // ---- очередь озвучки: свой порядок, чтобы читать оригинал и перевод разными голосами ----
    private fun engine(orig: Boolean): TextToSpeech? =
        if (orig && ttsA != null) (if (ttsAReady) ttsA else null) else (if (ttsReady) tts else null)

    private fun enqueue(items: List<Item>) {
        if (prefs.getBoolean("interrupt", true)) {
            q.clear()
            if (cur != null) { try { tts?.stop(); ttsA?.stop(); stopPiper() } catch (_: Exception) {}; cur = null; curId = "" }
        }
        q.addAll(items)
        if (cur == null) playNext()
    }

    private fun playNext() {
        if (!running || paused) return
        while (true) {
            val item = q.removeFirstOrNull()
            if (item == null) {
                cur = null; curId = ""
                if (textGone) hideOverlay()
                return
            }
            val lang = if (item.orig) ocrCode else speakCode
            val piper = com.babelo.app.Cfg.offline(this) && !com.babelo.app.ModelStore.isSystemVoice(this, lang) && com.babelo.app.ModelStore.voiceReady(this, lang)
            val e = engine(item.orig)
            if (e == null && !piper) continue
            cur = item; uttN++; curId = "sv$uttN"; curStart = System.currentTimeMillis()
            if (item.plate != null) showTranslation(item.plate, item.below) else trText = ""
            if (piper) { speakPiper(item.text, lang, curId); return }
            val b = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, prefs.getInt("vol", 100) / 100f) }
            e!!.speak(item.text, TextToSpeech.QUEUE_FLUSH, b, curId)
            return
        }
    }

    /** Нейроголос Piper из общей базы моделей: озвучка на телефоне без интернета. */
    private fun speakPiper(text: String, lang: String, id: String) {
        val gen = ++piperGen
        Thread {
            try {
                com.babelo.app.Engines.initTts(applicationContext)
                val a = kotlinx.coroutines.runBlocking { com.babelo.app.Engines.tts.synth(com.babelo.app.cleanTts(text), lang) }
                if (gen != piperGen || a.pcm.isEmpty()) { main.post { utteranceDone(id) }; return@Thread }
                val at = android.media.AudioTrack.Builder()
                    .setAudioAttributes(android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setAudioFormat(android.media.AudioFormat.Builder().setSampleRate(a.rate).setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO).build())
                    .setBufferSizeInBytes(a.pcm.size * 2).setTransferMode(android.media.AudioTrack.MODE_STATIC).build()
                at.write(a.pcm, 0, a.pcm.size); at.setVolume(prefs.getInt("vol", 100) / 100f)
                runCatching { at.setPreferredDevice(com.babelo.app.Route.best(this)) }            // Bluetooth-гарнитура, если подключена
                piperTrack = at; at.play()
                // подсветка слов: границы слов по длине аудио (Piper не сообщает позиции слов)
                val spans = Regex("\\S+").findAll(text).map { it.range.first to it.range.last + 1 }.toList()
                val cum = DoubleArray(spans.size + 1)
                spans.forEachIndexed { i, sp -> val w = text.substring(sp.first, sp.second); cum[i + 1] = cum[i] + w.length + 1 + (if (w.last() in ",;:.!?…") 3 else 0) }
                var shown = -1
                while (gen == piperGen && at.playState == android.media.AudioTrack.PLAYSTATE_PLAYING && at.playbackHeadPosition < a.pcm.size) {
                    if (spans.isNotEmpty() && cum.last() > 0) {
                        val frac = at.playbackHeadPosition.toDouble() / a.pcm.size
                        var idx = 0; while (idx < spans.size - 1 && cum[idx + 1] / cum.last() <= frac) idx++
                        if (idx != shown) { shown = idx; val sp = spans[idx]; main.post { if (id == curId) highlight(sp.first, sp.second) } }
                    }
                    Thread.sleep(25)
                }
                runCatching { at.stop() }; at.release()
            } catch (e: Exception) { LogStore.add("Piper: " + e.message) }
            main.post { utteranceDone(id) }
        }.start()
    }
    private fun stopPiper() { piperGen++; runCatching { piperTrack?.stop() } }

    private fun utteranceDone(id: String?) {
        if (id != curId) return
        cur = null; curId = ""
        highlight(-1, -1)
        playNext()
    }

    private fun backlog() = q.size + (if (cur != null) 1 else 0)

    // ---- быстрые меню поверх экрана: режимы озвучки и области ----
    private fun closeMenu() { try { menuView?.let { wm.removeView(it) } } catch (_: Exception) {}; menuView = null }

    private fun showMenu(entries: List<Pair<String, () -> Unit>>, x: Int, y: Int, checked: Int) {
        closeMenu()
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.argb(235, 20, 40, 28)); setPadding(dp(2), dp(2), dp(2), dp(2)) }
        entries.forEachIndexed { i, e ->
            col.addView(TextView(this).apply {
                text = (if (i == checked) "✔ " else "    ") + e.first
                textSize = 14f; setTextColor(if (i == checked) Color.rgb(255, 214, 0) else Color.WHITE)
                setPadding(dp(12), dp(9), dp(12), dp(9)); maxWidth = (sw * 0.9f).toInt()
                setOnClickListener { closeMenu(); e.second() }
            })
        }
        val lp = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT)
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = x.coerceAtLeast(0); lp.y = y.coerceAtLeast(0)
        try { wm.addView(col, lp); menuView = col } catch (_: Exception) { return }
        main.postDelayed({ if (menuView === col) closeMenu() }, 10000)
    }

    private fun chipText(): String {
        val mode = curMode()
        val trOn = translator != null && mode != "orig"
        val l1 = if (trOn) getString(R.string.chip_tr_on, speakCode) else getString(R.string.chip_tr_off)
        return l1 + "\n▾ " + getString(Areas.modeRes(mode))
    }

    private fun updateChip() { chip?.text = chipText() }

    private fun addChip() {
        try {
            val tv = TextView(this).apply {
                textSize = 12f; setTextColor(Color.WHITE); setBackgroundColor(Color.argb(215, 20, 40, 28))
                setPadding(dp(10), dp(6), dp(10), dp(6)); maxWidth = (sw * 0.78f).toInt()
                setTypeface(null, android.graphics.Typeface.BOLD)
                setOnClickListener { toggleModeMenu() }
            }
            val lp = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT)
            lp.gravity = Gravity.TOP or Gravity.START; lp.x = dp(8); lp.y = dp(36)
            tv.text = chipText()
            wm.addView(tv, lp); chip = tv; chipLp = lp
        } catch (_: Exception) {}
    }

    private fun toggleModeMenu() {
        if (menuView != null) { closeMenu(); return }
        val cur = Areas.MODES.indexOf(curMode())
        val entries = Areas.MODES.map { m -> getString(Areas.modeRes(m)) to { setMode(m) } }
        val lp = chipLp
        showMenu(entries, lp?.x ?: dp(8), (lp?.y ?: dp(36)) + (chip?.height ?: dp(40)) + dp(2), cur)
    }

    private fun setMode(m: String) {
        Areas.setMode(this, prefs, m)
        last = ""; cand = ""
        updateChip()
    }

    private fun showAreaMenu() {
        if (menuView != null) { closeMenu(); return }
        val list = Areas.ensure(this, prefs)
        val idx = Areas.index(prefs, list.size)
        val entries = list.mapIndexed { i, a -> a.name to { selectArea(i) } }.toMutableList()
        entries.add(getString(R.string.area_menu_new) to { startPicker(true) })
        showMenu(entries, (sw * 0.15f).toInt(), (panelLp?.y ?: sh / 4), idx)
    }

    private fun selectArea(i: Int) {
        val list = Areas.ensure(this, prefs)
        Areas.apply(prefs, list, i)
        last = ""; cand = ""
        updateChip()
        toast(getString(R.string.area_selected, list[i.coerceIn(0, list.size - 1)].name))
    }

    // ---- отставание озвучки от субтитров ----
    private fun lagLoop() {
        if (!running) return
        try { lagCheck() } catch (_: Exception) {}
        main.postDelayed({ lagLoop() }, 500)
    }

    private fun mediaKey(code: Int) {
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        } catch (_: Exception) {}
    }

    private fun lagCheck() {
        val now = System.currentTimeMillis()
        // зависшая фраза (синтезатор не сообщил об окончании)
        if (cur != null && now - curStart > 25000) { cur = null; curId = ""; playNext() }
        val bl = backlog()
        if (videoPaused) {
            if (bl == 0) { if (drainedSince == 0L) drainedSince = now } else drainedSince = 0L
            if ((drainedSince != 0L && now - drainedSince >= 1500) || now - pausedAt > 90000) resumeVideo()
            return
        }
        if (bl >= 3) {
            if (lagSince == 0L) lagSince = now
            if (now - lagSince >= 2500 && now > lagCool) { lagSince = 0L; onLag() }
        } else {
            lagSince = 0L
            if (bl <= 1) hideOffer()
        }
    }

    private fun onLag() {
        val act = prefs.getString("lag", "ask") ?: "ask"
        if (act == "none") return
        if (act == "faster") {
            if (prefs.getInt("rate", 100) < 250) { faster(15); lagCool = System.currentTimeMillis() + 8000 } else pauseVideo()
        } else if (act == "pause") pauseVideo()
        else {
            showOffer(getString(R.string.lag_title), listOf(
                getString(R.string.lag_faster) to { faster(25); hideOffer() },
                getString(R.string.lag_pause) to { hideOffer(); pauseVideo() },
                getString(R.string.lag_dismiss) to { hideOffer() }))
            lagCool = System.currentTimeMillis() + 45000
        }
    }

    private fun faster(step: Int) {
        val v = (prefs.getInt("rate", 100) + step).coerceAtMost(250)
        prefs.edit().putInt("rate", v).apply()
        tts?.setSpeechRate(v / 100f); ttsA?.setSpeechRate(v / 100f)
    }

    private fun pauseVideo() {
        mediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
        videoPaused = true; pausedAt = System.currentTimeMillis(); drainedSince = 0L; lagSince = 0L
        showOffer(getString(R.string.lag_paused_msg), listOf(getString(R.string.lag_resume) to { resumeVideo() }))
    }

    private fun resumeVideo() {
        if (!videoPaused) return
        videoPaused = false; drainedSince = 0L; lagCool = System.currentTimeMillis() + 10000
        mediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)
        hideOffer()
    }

    private fun hideOffer() { try { offerView?.let { wm.removeView(it) } } catch (_: Exception) {}; offerView = null }

    private fun showOffer(title: String, buttons: List<Pair<String, () -> Unit>>) {
        hideOffer()
        try {
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.argb(235, 74, 42, 20)); setPadding(dp(8), dp(8), dp(8), dp(8)) }
            col.addView(TextView(this).apply { text = title; textSize = 14f; setTextColor(Color.rgb(255, 179, 90)); setTypeface(null, android.graphics.Typeface.BOLD); setPadding(dp(4), 0, dp(4), dp(6)) })
            for (b in buttons) col.addView(TextView(this).apply {
                text = b.first; textSize = 14f; setTextColor(Color.rgb(255, 214, 0)); setBackgroundColor(Color.rgb(122, 63, 26))
                setPadding(dp(12), dp(10), dp(12), dp(10)); setOnClickListener { b.second() }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
            val lp = WindowManager.LayoutParams((sw * 0.8f).toInt(), WindowManager.LayoutParams.WRAP_CONTENT, overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT)
            lp.gravity = Gravity.TOP or Gravity.START; lp.x = (sw * 0.1f).toInt(); lp.y = dp(120)
            wm.addView(col, lp); offerView = col
        } catch (_: Exception) {}
    }

    // ---- перевод на экране: чёрная плашка поверх оригинала, белый текст, жёлтое озвучиваемое слово ----
    private fun overlayType() = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY

    private fun showTranslation(text: String, below: Boolean = false) {
        val box = curBox
        val lineH = curLineH
        main.post {
            try {
                val r = region()
                trText = text
                var v = trView
                if (v == null) {
                    v = TextView(this).apply {
                        setTextColor(Color.WHITE); setBackgroundColor(Color.BLACK)
                        typeface = android.graphics.Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
                    }
                    val lp = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, overlayType(),
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT)
                    lp.gravity = Gravity.TOP or Gravity.START
                    wm.addView(v, lp); trView = v
                }
                val pad = dp(6)
                val b = box ?: Rect(r.left, r.top, r.right, r.bottom)
                // размер шрифта: как у оригинала (высота строки) x настройка
                val pct = prefs.getInt("ovfont", 100).coerceIn(30, 400) / 100f
                val base = if (lineH > 0) lineH * 0.8f else dp(18).toFloat()
                v.setTextSize(TypedValue.COMPLEX_UNIT_PX, (base * pct).coerceAtLeast(dp(8).toFloat()))
                v.setPadding(pad, pad, pad, pad)
                val w = (b.width() * 1.25f + 2 * pad).toInt().coerceIn(dp(120), r.width().coerceAtLeast(dp(120)))
                val lp = v.layoutParams as WindowManager.LayoutParams
                lp.width = w
                lp.x = (b.centerX() - w / 2).coerceIn(0, (sw - w).coerceAtLeast(0))
                val est = b.height() + 2 * pad
                lp.y = if (below) {
                    (if (b.bottom + est + pad <= sh) b.bottom + pad / 2 else b.top - est - pad).coerceIn(0, (sh - dp(24)).coerceAtLeast(0))
                } else (b.top - pad).coerceIn(0, (sh - dp(24)).coerceAtLeast(0))
                v.minHeight = est
                v.maxWidth = w
                v.text = text
                v.alpha = 1f
                v.visibility = View.VISIBLE
                wm.updateViewLayout(v, lp)
            } catch (e: Exception) { /* нет разрешения «поверх других приложений» */ }
        }
    }

    /** Жёлтым подсвечивается слово, которое сейчас произносит синтезатор. */
    private fun highlight(start: Int, end: Int) {
        val v = trView ?: return
        if (trText.isEmpty()) return
        if (start < 0 || end <= start || end > trText.length || !prefs.getBoolean("ovhl", true)) {
            v.text = trText; return
        }
        val sp = SpannableString(trText)
        sp.setSpan(ForegroundColorSpan(Color.rgb(255, 214, 0)), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        v.text = sp
    }

    private fun hideOverlay() { trView?.visibility = View.GONE; trText = "" }

    // ---- плавающая панель: пауза, выбор области, стоп ----
    private fun addPanel() {
        try { dot = StatusDot(this, wm, main).also { it.show() } } catch (_: Exception) {}
        try {
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.argb(190, 20, 20, 20)) }
            fun btn(t: String, f: (TextView) -> Unit) = TextView(this).apply {
                text = t; textSize = 22f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
                setPadding(dp(10), dp(8), dp(10), dp(8)); setOnClickListener { f(this) }
            }
            val lp = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT)
            lp.gravity = Gravity.TOP or Gravity.START; lp.x = sw - dp(56); lp.y = sh / 4
            val handle = TextView(this).apply { text = "⠿"; textSize = 20f; setTextColor(Color.LTGRAY); gravity = Gravity.CENTER; setPadding(dp(10), dp(4), dp(10), dp(4)) }
            var dx = 0f; var dy = 0f; var sx = 0; var sy = 0
            handle.setOnTouchListener { _, e ->
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> { dx = e.rawX; dy = e.rawY; sx = lp.x; sy = lp.y }
                    MotionEvent.ACTION_MOVE -> { lp.x = sx + (e.rawX - dx).toInt(); lp.y = sy + (e.rawY - dy).toInt(); try { wm.updateViewLayout(col, lp) } catch (_: Exception) {} }
                }
                true
            }
            col.addView(handle)
            col.addView(btn("⏸") { b ->
                paused = !paused
                dot?.setBase(if (paused) DOT_ORANGE else DOT_GREEN)
                b.text = if (paused) "▶" else "⏸"
                if (paused) { q.clear(); cur = null; curId = ""; try { tts?.stop(); ttsA?.stop(); stopPiper() } catch (_: Exception) {} }
                toast(getString(if (paused) R.string.paused_msg else R.string.resumed_msg))
            })
            col.addView(btn("📍") { showAreaMenu() })
            col.addView(btn("⛶") { startPicker(false) })
            col.addView(btn("✕") { stopSelf() })
            wm.addView(col, lp); panel = col; panelLp = lp
        } catch (e: Exception) { toast(getString(R.string.overlay_perm)) }
    }

    private fun startPicker(newArea: Boolean) {
        if (picker != null) return
        pickNew = newArea
        picking = true
        panel?.visibility = View.GONE
        trView?.visibility = View.GONE
        val pv = PickerView(this, getString(R.string.region_pick_hint)) { rect ->
            if (rect != null) {
                if (pickNew) {
                    val list = Areas.ensure(this, prefs)
                    list.add(Areas.Area(Areas.nextName(this, list), rect.left, rect.top, rect.right, rect.bottom, curMode()))
                    Areas.save(prefs, list)
                    Areas.apply(prefs, list, list.size - 1)
                } else Areas.setRect(this, prefs, rect.left, rect.top, rect.right, rect.bottom)
                updateChip()
                last = ""; cand = ""
                toast(getString(R.string.region_done))
            }
            try { picker?.let { wm.removeView(it) } } catch (_: Exception) {}
            picker = null; picking = false
            panel?.visibility = View.VISIBLE
        }
        val lp = WindowManager.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT, overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT)
        lp.gravity = Gravity.TOP or Gravity.START
        try { wm.addView(pv, lp); picker = pv } catch (e: Exception) { picking = false; panel?.visibility = View.VISIBLE }
    }

    override fun onDestroy() {
        running = false
        if (::wm.isInitialized) {
            try { panel?.let { wm.removeView(it) } } catch (_: Exception) {}
            try { picker?.let { wm.removeView(it) } } catch (_: Exception) {}
            try { trView?.let { wm.removeView(it) } } catch (_: Exception) {}
            try { chip?.let { wm.removeView(it) } } catch (_: Exception) {}
            closeMenu(); hideOffer()
            dot?.remove()
        }
        try { display?.release() } catch (_: Exception) {}
        try { reader?.close() } catch (_: Exception) {}
        try { projection?.stop() } catch (_: Exception) {}
        try { tess?.recycle() } catch (_: Exception) {}
        try { tts?.stop(); tts?.shutdown() } catch (_: Exception) {}
        try { ttsA?.stop(); ttsA?.shutdown() } catch (_: Exception) {}
        try { translator?.close() } catch (_: Exception) {}
        thread?.quitSafely()
        super.onDestroy()
    }
}

/** Затемнённый экран: пользователь проводит прямоугольник по области субтитров. */
class PickerView(ctx: Context, private val hint: String, private val onDone: (Rect?) -> Unit) : View(ctx) {
    private var x0 = 0f; private var y0 = 0f; private var x1 = 0f; private var y1 = 0f
    private var drawing = false
    private val dim = Paint().apply { color = Color.argb(110, 0, 0, 0) }
    private val clear = Paint().apply { color = Color.argb(60, 255, 255, 255) }
    private val stroke = Paint().apply { style = Paint.Style.STROKE; strokeWidth = 5f; color = Color.rgb(255, 225, 77) }
    private val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 48f; textAlign = Paint.Align.CENTER }

    override fun onDraw(c: Canvas) {
        c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dim)
        if (drawing) {
            val l = minOf(x0, x1); val t = minOf(y0, y1); val r = maxOf(x0, x1); val b = maxOf(y0, y1)
            c.drawRect(l, t, r, b, clear); c.drawRect(l, t, r, b, stroke)
        } else c.drawText(hint, width / 2f, height / 2f, tp)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.action) {
            MotionEvent.ACTION_DOWN -> { x0 = e.x; y0 = e.y; x1 = e.x; y1 = e.y; drawing = true; invalidate() }
            MotionEvent.ACTION_MOVE -> { x1 = e.x; y1 = e.y; invalidate() }
            MotionEvent.ACTION_UP -> {
                x1 = e.x; y1 = e.y; drawing = false
                val r = Rect(minOf(x0, x1).toInt(), minOf(y0, y1).toInt(), maxOf(x0, x1).toInt(), maxOf(y0, y1).toInt())
                onDone(if (r.width() > 40 && r.height() > 20) r else null)
            }
        }
        return true
    }
}
