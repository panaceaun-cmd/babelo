package com.babelo.app.st

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.babelo.app.Launcher
import com.babelo.app.sv.LANGS
import com.babelo.app.sv.OcrItem
import com.babelo.app.sv.ResultView
import com.babelo.app.sv.downloadTess
import com.babelo.app.sv.realSize
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.googlecode.tesseract.android.TessBaseAPI
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * ScreenTranslator (4th direction) on Android: reads all text on the screen (Tesseract, several languages at once),
 * translates it (Google online; the built-in ML Kit translator when there is no internet) and draws the translation
 * over the original. A floating bar: 📸 one snapshot (like F9), ▶ live translation (like F8), ◀ back to the 4-program menu, ✕ close.
 */
class ScreenTranslatorService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager
    private var thread: HandlerThread? = null
    private var worker: Handler? = null
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    @Volatile private var frame: Bitmap? = null
    private var lastConv = 0L
    private var tess: TessBaseAPI? = null
    private var bar: LinearLayout? = null
    private var barLp: WindowManager.LayoutParams? = null
    private var liveBtn: Button? = null
    private var resultView: ResultView? = null
    private var snapBar: LinearLayout? = null
    @Volatile private var busy = false
    @Volatile private var alive = false
    @Volatile private var live = false
    private var showTr = true
    private var sw = 0
    private var sh = 0
    private var dst = "ru"
    private val kit = HashMap<String, Translator>()
    private val cache = HashMap<String, String>()
    private val pool = Executors.newFixedThreadPool(6)

    companion object { @Volatile var active = false }

    private fun toast(t: String) = main.post { Toast.makeText(applicationContext, t, Toast.LENGTH_LONG).show() }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun overlayType() = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching { StLog.add(applicationContext, "СБОЙ в ${t.name}: ${e}\n" + e.stackTrace.take(4).joinToString(" | ")) }
            prev?.uncaughtException(t, e)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return try { start(intent) } catch (e: Throwable) {
            StLog.add(applicationContext, "ОШИБКА запуска: $e"); toast("ScreenTranslator: $e"); stopSelf(); START_NOT_STICKY }
    }

    private fun start(intent: Intent?): Int {
        if (intent?.action == "STOP") { stopSelf(); return START_NOT_STICKY }
        if (intent?.action == "WAKE") { if (alive) wake(); return START_NOT_STICKY }
        if (alive) return START_NOT_STICKY
        startFg()
        val code = intent?.getIntExtra("code", 0) ?: 0
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) intent?.getParcelableExtra("data", Intent::class.java)
        else @Suppress("DEPRECATION") intent?.getParcelableExtra("data")
        if (data == null) { stopSelf(); return START_NOT_STICKY }
        alive = true; active = true
        StLog.add(this, "Запуск: экран ${resources.displayMetrics.widthPixels}x${resources.displayMetrics.heightPixels}")
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val p = getSharedPreferences("cfg", MODE_PRIVATE)
        val srcCodes = listOf(p.getString("st_l1", "en"), p.getString("st_l2", "es"), p.getString("st_l3", ""))
            .filterNotNull().filter { c -> c.isNotEmpty() && LANGS.any { it.code == c } }.distinct()
        val sources = srcCodes.mapNotNull { c -> LANGS.firstOrNull { it.code == c } }.ifEmpty { listOf(LANGS.first { it.code == "en" }) }
        dst = p.getString("st_dst", "") .let { if (it.isNullOrEmpty()) com.babelo.app.sv.uiCode(this) else it }
        StLog.add(this, "Языки текста: ${sources.joinToString { it.code }} → перевод на $dst")
        val wantLive = p.getBoolean("st_live", false)
        val (w, h) = realSize(this); sw = w; sh = h
        thread = HandlerThread("stsvc").also { it.start() }
        worker = Handler(thread!!.looper)
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mp = mpm.getMediaProjection(code, data)
            mp.registerCallback(object : MediaProjection.Callback() { override fun onStop() { main.post { stopSelf() } } }, main)
            projection = mp
            val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
            reader = r
            r.setOnImageAvailableListener({ rd -> onFrame(rd) }, worker)
            display = mp.createVirtualDisplay("stsvc", w, h, resources.displayMetrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, null)
        } catch (e: Exception) { toast("Ошибка: ${e.message}"); stopSelf(); return START_NOT_STICKY }
        worker!!.post {
            val tags = ArrayList<String>()
            for (l in sources) if (downloadTess(this, l.tess)) tags.add(l.tess)
            if (tags.isEmpty()) { toast("Не удалось скачать словари распознавания текста — проверьте интернет"); main.post { stopSelf() }; return@post }
            val api = TessBaseAPI()
            if (!api.init(filesDir.absolutePath, tags.joinToString("+"))) { toast("Не удалось запустить распознавание текста"); main.post { stopSelf() }; return@post }
            api.pageSegMode = TessBaseAPI.PageSegMode.PSM_SPARSE_TEXT
            tess = api
            StLog.add(this, "Распознавание готово (${tags.joinToString("+")})")
            prepareOffline(sources.map { it.code })
            if (wantLive) main.post { setLive(true) }
        }
        main.post { try { addBar(); StLog.add(this, "Панель показана") } catch (e: Throwable) { StLog.add(this, "ОШИБКА панели: $e"); toast("ScreenTranslator: $e") } }
        return START_NOT_STICKY
    }

    private fun startFg() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel("stsvc", "ScreenTranslator", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 3, Intent(this, ScreenTranslatorService::class.java).setAction("STOP"), PendingIntent.FLAG_IMMUTABLE)
        val n: Notification = NotificationCompat.Builder(this, "stsvc")
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setContentTitle("ScreenTranslator")
            .setContentText("Кнопки 📸 и ▶ — перевод экрана")
            .addAction(0, "Стоп", stop).setOngoing(true).build()
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
        ServiceCompat.startForeground(this, 3, n, type)
    }

    // ---- screen frames ----
    private fun onFrame(rd: ImageReader) {
        val img = try { rd.acquireLatestImage() } catch (e: Exception) { null } ?: return
        try {
            val now = System.currentTimeMillis()
            if (now - lastConv < 250) return
            lastConv = now
            val pl = img.planes[0]
            val pad = pl.rowStride - pl.pixelStride * img.width
            val full = Bitmap.createBitmap(img.width + pad / pl.pixelStride, img.height, Bitmap.Config.ARGB_8888)
            full.copyPixelsFromBuffer(pl.buffer)
            frame = if (pad > 0) Bitmap.createBitmap(full, 0, 0, img.width, img.height) else full
        } catch (e: Exception) {
        } finally { img.close() }
    }

    // ---- two small buttons at the very top: "Перевести экран" (like F8) and "Распознать/копировать" (like F9) ----
    private var btnLive: TextView? = null
    private var btnRec: TextView? = null
    private val BLACK = Color.argb(235, 0, 0, 0)
    private val GREEN = Color.rgb(31, 170, 75)

    private fun chip(t: String, f: () -> Unit) = TextView(this).apply {
        text = t; textSize = 13f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
        setPadding(dp(12), dp(6), dp(12), dp(6)); setOnClickListener { f() }
        paint(this, false)
    }

    private fun paint(v: TextView, on: Boolean) {
        v.background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(if (on) GREEN else BLACK) }
    }

    /** Прячет панель и перевод, но держит захват экрана: следующий запуск ScreenTranslator идёт без вопроса системы. */
    private fun sleep() {
        if (live) setLive(false)
        closeMenu()
        removeResults()
        try { bar?.let { wm.removeView(it) } } catch (_: Exception) {}
        bar = null
        StLog.add(this, "Панель спрятана, захват экрана сохранён")
    }

    private fun wake() {
        if (bar == null) { addBar(); StLog.add(this, "Панель показана снова без запроса разрешения") }
    }

    private fun addBar() {
        val b = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        fun gap() = View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(6), 1) }
        val back = chip("◀") { sleep(); Launcher.show(applicationContext) }
        val live = chip("Перевести экран") { setLive(!live) }
        val rec = chip("Распознать/копировать") { recognize() }
        val menu = chip("Меню") { toggleMenu() }
        val close = chip("✕") { sleep() }
        btnLive = live; btnRec = rec
        for ((i, v) in listOf(back, live, rec, menu, close).withIndex()) { if (i > 0) b.addView(gap()); b.addView(v) }
        val lp = WindowManager.LayoutParams(-2, -2, overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT)
        lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        lp.y = if (id > 0) resources.getDimensionPixelSize(id) else dp(24)
        try { wm.addView(b, lp); bar = b; barLp = lp } catch (e: Exception) { toast("Разрешите показ поверх других окон"); stopSelf() }
    }

    // ---- "Меню": all functions of the program under the buttons ----
    private var menuView: View? = null
    private fun closeMenu() { try { menuView?.let { wm.removeView(it) } } catch (_: Exception) {}; menuView = null }

    private fun toggleMenu() {
        if (menuView != null) { closeMenu(); return }
        val p = getSharedPreferences("cfg", MODE_PRIVATE)
        val items = ArrayList<Pair<String, () -> Unit>>()
        items.add(Pair("⚙ Настройки (языки текста, офлайн-режим, журнал)") { closeMenu(); stopSelf()
            startActivity(Intent(this, StActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) })
        items.add(Pair("🌐 Язык перевода: ${LANGS.firstOrNull { it.code == dst }?.name ?: dst} ▸") { closeMenu(); languageList() })
        items.add(Pair((if (p.getBoolean("st_offline_first", true)) "✓ " else "✗ ") + "Сначала встроенный офлайн-переводчик") {
            p.edit().putBoolean("st_offline_first", !p.getBoolean("st_offline_first", true)).apply(); synchronized(cache) { cache.clear() }; closeMenu(); toggleMenu() })
        items.add(Pair("📋 Копировать журнал") { closeMenu(); copy(StLog.text(this)) })
        items.add(Pair("◀ Меню 4 программ") { closeMenu(); sleep(); Launcher.show(applicationContext) })
        items.add(Pair("⟳ Обновить программу") { closeMenu(); stopSelf()
            startActivity(Intent(this, com.babelo.app.MainActivity::class.java).putExtra("do_update", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) })
        items.add(Pair("✖ Полное закрытие программы") { closeMenu(); com.babelo.app.FullClose.run(this); stopSelf() })
        items.add(Pair("✕ Спрятать (следующий запуск без разрешения)") { closeMenu(); sleep() })
        items.add(Pair("⏻ Выключить полностью (потом система спросит разрешение)") { closeMenu(); stopSelf() })
        showPanel(items)
    }

    private fun languageList() {
        val items = LANGS.map { l -> Pair(l.name + if (l.code == dst) "  ✓" else "") {
            dst = l.code; getSharedPreferences("cfg", MODE_PRIVATE).edit().putString("st_dst", l.code).apply()
            synchronized(cache) { cache.clear() }
            runCatching { prepareOffline(listOf(getSharedPreferences("cfg", MODE_PRIVATE).getString("st_l1", "en") ?: "en")) }
            closeMenu(); toast("Перевод на: ${l.name}"); Unit } }
        showPanel(items)
    }

    private fun showPanel(items: List<Pair<String, () -> Unit>>) {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(6), dp(6), dp(6), dp(6)) }
        for ((t, f) in items) col.addView(TextView(this).apply {
            text = t; textSize = 15f; setTextColor(Color.WHITE); setPadding(dp(14), dp(11), dp(14), dp(11)); setOnClickListener { f() } },
            LinearLayout.LayoutParams(-1, -2))
        val sv = android.widget.ScrollView(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = dp(16).toFloat(); setColor(Color.argb(240, 0, 0, 0)); setStroke(dp(1), Color.rgb(70, 110, 190)) }
            addView(col) }
        val lp = WindowManager.LayoutParams((resources.displayMetrics.widthPixels * 0.86).toInt(), minOf((resources.displayMetrics.heightPixels * 0.7).toInt(), dp(48) * items.size + dp(20)),
            overlayType(), WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT)
        lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        lp.y = (barLp?.y ?: 0) + dp(44)
        try { closeMenu(); wm.addView(sv, lp); menuView = sv } catch (e: Exception) { toast("Ошибка меню: ${e.message}") }
    }

    // ---- "Распознать/копировать" (F9): recognize the text, tap a line to copy it, translate on demand ----
    private fun recognize() {
        if (busy || tess == null) return
        if (live) setLive(false)
        busy = true
        removeResults()
        btnRec?.let { paint(it, true) }
        bar?.alpha = 0f
        main.postDelayed({ worker?.post { val items = scan(); main.post { bar?.alpha = 1f; busy = false
            if (items.isEmpty()) { btnRec?.let { paint(it, false) }; toast("Текст на экране не найден") } else showResults(items, true) } } }, 400)
    }

    // ---- "Перевести экран" (F8): live translation ----
    private fun setLive(on: Boolean) {
        if (on == live) return
        live = on
        btnLive?.let { paint(it, on) }
        if (on) {
            removeResults()
            btnRec?.let { paint(it, false) }
            Toast.makeText(applicationContext, "Живой перевод включён", Toast.LENGTH_SHORT).show()
            worker?.post { liveLoop() }
        } else removeResults()
    }

    private fun liveLoop() {
        if (!live || !alive) return
        if (tess == null) { worker?.postDelayed({ liveLoop() }, 500); return }
        main.post { resultView?.alpha = 0f; bar?.alpha = 0f }
        Thread.sleep(350)
        val items = translateItems(scan())
        main.post {
            bar?.alpha = 1f
            if (live) { if (items.isEmpty()) removeResults() else showResults(items, false) }
        }
        worker?.postDelayed({ liveLoop() }, 600)
    }

    // ---- recognition (worker thread): all lines of the screen, no translation yet ----
    private fun scan(): List<OcrItem> {
        val bmp = frame
        val api = tess
        if (bmp == null || api == null) { StLog.add(this, "Кадра экрана нет (frame=${bmp != null}, ocr=${api != null})"); return emptyList() }
        val t0 = System.currentTimeMillis()
        val items = ArrayList<OcrItem>()
        try {
            api.setImage(bmp)
            api.getUTF8Text()
            val it = api.resultIterator
            if (it != null) {
                it.begin()
                do {
                    val txt = (it.getUTF8Text(TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE) ?: "").replace(Regex("\\s+"), " ").trim()
                    val r = it.getBoundingRect(TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE)
                    val conf = it.confidence(TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE)
                    if (r != null && conf >= 50 && txt.length >= 2 && txt.any { c -> c.isLetter() } && r.width() > 10 && r.height() > 10) {
                        val rr = Rect(r)
                        val bg = sampleBg(bmp, rr)
                        val lum = (0.299 * Color.red(bg) + 0.587 * Color.green(bg) + 0.114 * Color.blue(bg))
                        items.add(OcrItem(rr, txt, null, bg, if (lum > 140) Color.BLACK else Color.WHITE))
                    }
                } while (it.next(TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE))
                it.delete()
            }
        } catch (e: Throwable) { StLog.add(this, "ОШИБКА распознавания: $e"); toast("Ошибка: ${e.message}") }
        StLog.add(this, "Кадр ${bmp.width}x${bmp.height}: найдено строк ${items.size} за ${System.currentTimeMillis() - t0} мс")
        return items
    }

    /** Translates the lines (offline first, then Google); returns only those that really changed. */
    private fun translateItems(items: List<OcrItem>): List<OcrItem> {
        if (items.isEmpty()) return items
        val futures = items.map { item -> pool.submit<String?> { translateLine(item.text) } }
        val out = ArrayList<OcrItem>()
        for ((i, f) in futures.withIndex()) {
            val tr = try { f.get(40, TimeUnit.SECONDS) } catch (e: Exception) { null }
            if (tr != null && !tr.equals(items[i].text, ignoreCase = true)) { items[i].tr = tr; out.add(items[i]) }
        }
        StLog.add(this, "Переведено строк: ${out.size} из ${items.size}" + (out.firstOrNull()?.let { " (пример: «${it.text.take(30)}» → «${it.tr?.take(30)}»)" } ?: ""))
        return out
    }

    private fun sampleBg(bmp: Bitmap, r: Rect): Int {
        return try {
            val x = r.left.coerceIn(0, bmp.width - 2); val y = r.top.coerceIn(0, bmp.height - 2)
            val w = r.width().coerceIn(1, bmp.width - x); val h = r.height().coerceIn(1, bmp.height - y)
            val one = Bitmap.createScaledBitmap(Bitmap.createBitmap(bmp, x, y, w, h), 1, 1, true)
            val px = one.getPixel(0, 0)
            Color.rgb(Color.red(px), Color.green(px), Color.blue(px))
        } catch (e: Exception) { Color.WHITE }
    }

    // ---- translation of one line: the built-in offline translator (ML Kit, ~59 languages) first, Google online as a reserve ----
    private fun translateLine(text: String): String? {
        synchronized(cache) { cache[text]?.let { return if (it.isEmpty()) null else it } }
        val offlineFirst = getSharedPreferences("cfg", MODE_PRIVATE).getBoolean("st_offline_first", true)
        var res: String? = null
        var same = false
        var done = false
        if (offlineFirst) {
            val o = offline(text, onlyReady = true)
            if (o != null) { res = o.first; same = o.second; done = true }
        }
        if (!done) {
            try {
                val u = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=" + (if (dst == "he") "iw" else dst) +
                    "&dt=t&q=" + URLEncoder.encode(text, "UTF-8")
                val c = URL(u).openConnection() as HttpURLConnection
                c.connectTimeout = 6000; c.readTimeout = 10000
                val arr = JSONArray(c.inputStream.bufferedReader().readText())
                val sb = StringBuilder()
                val segs = arr.getJSONArray(0)
                for (i in 0 until segs.length()) sb.append(segs.getJSONArray(i).optString(0, ""))
                res = sb.toString().trim()
                val detected = if (arr.length() > 2) arr.optString(2, "") else ""
                same = detected == dst || detected.startsWith(dst + "-")
            } catch (e: Exception) {
                StLog.add(this, "Google недоступен (${e.javaClass.simpleName}) — встроенный переводчик")
                val o = offline(text, onlyReady = false)
                if (o != null) { res = o.first; same = o.second }
            }
        }
        val out = if (same || res.isNullOrBlank()) null else res
        synchronized(cache) { cache[text] = out ?: ""; if (cache.size > 800) cache.clear() }
        return out
    }

    // ---- built-in (offline) translator: ML Kit, any pair of its languages (through English); models are downloaded once ----
    private val modelMgr by lazy { com.google.mlkit.common.model.RemoteModelManager.getInstance() }
    private fun modelReady(code: String): Boolean = code == TranslateLanguage.ENGLISH || try {
        Tasks.await(modelMgr.isModelDownloaded(com.google.mlkit.nl.translate.TranslateRemoteModel.Builder(code).build()), 3, TimeUnit.SECONDS)
    } catch (e: Exception) { false }

    private fun prepareOffline(sources: List<String>) {
        val d = TranslateLanguage.fromLanguageTag(dst)
        if (d == null) { StLog.add(this, "Язык $dst не поддерживается встроенным переводчиком — будет только онлайн"); return }
        for (s in sources) {
            val sl = TranslateLanguage.fromLanguageTag(s) ?: continue
            if (sl == d) continue
            runCatching {
                translatorFor(sl, d).downloadModelIfNeeded(DownloadConditions.Builder().build())
                    .addOnSuccessListener { StLog.add(this, "Офлайн-модель $sl→$d готова") }
                    .addOnFailureListener { StLog.add(this, "Офлайн-модель $sl→$d не скачалась: ${it.message}") }
            }
        }
    }

    @Synchronized private fun translatorFor(s: String, d: String): Translator =
        kit.getOrPut("$s>$d") { Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(s).setTargetLanguage(d).build()) }

    /** (translation, "line is already in the target language"), or null when the offline translator can not do it now. */
    private fun offline(text: String, onlyReady: Boolean): Pair<String, Boolean>? {
        return try {
            val d = TranslateLanguage.fromLanguageTag(dst) ?: return null
            val tag = Tasks.await(LanguageIdentification.getClient().identifyLanguage(text), 5, TimeUnit.SECONDS)
            val s = TranslateLanguage.fromLanguageTag(tag) ?: return null
            if (s == d) return Pair(text, true)
            if (onlyReady && !(modelReady(s) && modelReady(d))) return null
            val t = translatorFor(s, d)
            Tasks.await(t.downloadModelIfNeeded(DownloadConditions.Builder().build()), 90, TimeUnit.SECONDS)
            Pair(Tasks.await(t.translate(text), 20, TimeUnit.SECONDS), false)
        } catch (e: Exception) { null }
    }

    // ---- result over the screen ----
    private fun showResults(items: List<OcrItem>, touch: Boolean) {
        showTr = touch.not()                                          // snapshot: the recognized text first, live: the translation
        val rv = ResultView(this, items) { showTr }
        rv.onCopy = { copy(it) }
        var fl = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        if (!touch) fl = fl or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE     // live: the app below works as usual
        val lp = WindowManager.LayoutParams(-1, -1, overlayType(), fl, PixelFormat.TRANSLUCENT)
        lp.gravity = Gravity.TOP or Gravity.START
        val old = resultView; val oldBar = snapBar
        try { wm.addView(rv, lp); resultView = rv } catch (e: Exception) { toast("Ошибка: ${e.message}"); return }
        try { old?.let { wm.removeView(it) } } catch (_: Exception) {}
        try { oldBar?.let { wm.removeView(it) } } catch (_: Exception) {}
        snapBar = null
        bar?.let { b -> try { wm.removeView(b); wm.addView(b, barLp) } catch (_: Exception) {} }      // the buttons stay on top
        if (touch) {
            val sb = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setBackgroundColor(Color.argb(235, 0, 0, 0)); setPadding(dp(6), dp(6), dp(6), dp(6)) }
            fun sbtn(t: String) = Button(this).apply { text = t; isAllCaps = false; setTextColor(Color.WHITE); setBackgroundColor(Color.TRANSPARENT) }
            val toggle = sbtn("Перевести")
            toggle.setOnClickListener {
                if (showTr) { showTr = false; toggle.text = "Перевести"; resultView?.invalidate() }
                else if (items.any { it.tr != null }) { showTr = true; toggle.text = "Оригинал"; resultView?.invalidate() }
                else { toggle.text = "Перевожу…"; worker?.post { translateItems(items); main.post {
                    showTr = true; toggle.text = "Оригинал"; resultView?.invalidate()
                    if (items.none { it.tr != null }) toast("Перевод не получился: нет моделей офлайн и интернета") } } }
            }
            val all = sbtn("Копировать всё")
            all.setOnClickListener { copy(items.joinToString("\n") { if (showTr) (it.tr ?: it.text) else it.text }) }
            val close = sbtn("Закрыть")
            close.setOnClickListener { removeResults() }
            for (v in listOf(toggle, all, close)) sb.addView(v, LinearLayout.LayoutParams(0, -2, 1f))
            val lp2 = WindowManager.LayoutParams(-1, -2, overlayType(), WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT)
            lp2.gravity = Gravity.BOTTOM
            try { wm.addView(sb, lp2); snapBar = sb } catch (_: Exception) {}
        }
    }

    private fun removeResults() {
        try { resultView?.let { wm.removeView(it) } } catch (_: Exception) {}
        try { snapBar?.let { wm.removeView(it) } } catch (_: Exception) {}
        resultView = null; snapBar = null
        btnRec?.let { paint(it, false) }
    }

    private fun copy(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("text", text))
        Toast.makeText(applicationContext, "Скопировано", Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        active = false; alive = false; live = false
        closeMenu()
        removeResults()
        try { bar?.let { wm.removeView(it) } } catch (_: Exception) {}
        try { display?.release() } catch (_: Exception) {}
        try { reader?.close() } catch (_: Exception) {}
        try { projection?.stop() } catch (_: Exception) {}
        try { tess?.recycle() } catch (_: Exception) {}
        kit.values.forEach { runCatching { it.close() } }
        pool.shutdownNow()
        thread?.quitSafely()
        super.onDestroy()
    }
}
