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
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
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
    private var stage: Bitmap? = null                 // последний кадр экрана (копируется каждый раз заново в тот же Bitmap)
    private var stageW = 0
    private val stageLock = Any()
    @Volatile private var frameSeq = 0L
    @Volatile private var frameErrLogged = false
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
    private var langsText = ""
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
        val chosen = srcCodes.mapNotNull { c -> LANGS.firstOrNull { it.code == c } }.ifEmpty { listOf(LANGS.first { it.code == "en" }) }
        // язык телефона читаем всегда: иначе экран на нём (например, русский) «не распознаётся», а его надо переводить на другой язык
        val phone = LANGS.firstOrNull { it.code == com.babelo.app.sv.uiCode(this) }
        val sources = (chosen + listOfNotNull(phone)).distinctBy { it.code }.take(4)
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
            langsText = tags.joinToString("+"); StLog.add(this, "Распознавание готово (${tags.joinToString("+")})")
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
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentIntent(PendingIntent.getActivity(this, 13, Intent(this, StActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setContentTitle("ScreenTranslator")
            .setContentText("Кнопки 📸 и ▶ — перевод экрана")
            .addAction(0, "Стоп", stop).setOngoing(true).build()
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
        ServiceCompat.startForeground(this, 3, n, type)
    }

    // ---- screen frames: каждый кадр без пропусков копируется в один и тот же Bitmap (раньше кадры отбрасывались по таймеру,
    // и последний кадр после остановки прокрутки мог потеряться - отсюда «перевод не всё») ----
    private fun onFrame(rd: ImageReader) {
        val img = try { rd.acquireLatestImage() } catch (e: Exception) { null } ?: return
        try {
            val pl = img.planes[0]
            val pw = pl.rowStride / pl.pixelStride
            synchronized(stageLock) {
                var st = stage
                if (st == null || st.width != pw || st.height != img.height) {
                    st?.recycle()
                    st = Bitmap.createBitmap(pw, img.height, Bitmap.Config.ARGB_8888)
                    stage = st
                }
                stageW = img.width
                pl.buffer.rewind()
                st!!.copyPixelsFromBuffer(pl.buffer)
                frameSeq++
            }
        } catch (e: Exception) {
            if (!frameErrLogged) { frameErrLogged = true; StLog.add(this, "ОШИБКА копирования кадра: $e") }
        } finally { img.close() }
    }

    /** Независимая копия последнего кадра (видимая часть экрана). */
    private fun snapshot(): Bitmap? = synchronized(stageLock) {
        val st = stage ?: return@synchronized null
        try {
            val w = minOf(stageW, st.width)
            val out = Bitmap.createBitmap(w, st.height, Bitmap.Config.ARGB_8888)
            Canvas(out).drawBitmap(st, Rect(0, 0, w, st.height), Rect(0, 0, w, st.height), null)
            out
        } catch (e: Throwable) { null }
    }

    private class Grid(val gw: Int, val gh: Int, val lum: IntArray)
    private val CELL = 6

    /** Грубая сетка яркости экрана: по ней видно, что экран прокрутили или он сменился. */
    private fun grid(): Grid? = synchronized(stageLock) {
        val st = stage ?: return@synchronized null
        val w = minOf(stageW, st.width)
        val gw = w / CELL; val gh = st.height / CELL
        if (gw < 4 || gh < 4) return@synchronized null
        val lum = IntArray(gw * gh)
        for (gy in 0 until gh) for (gx in 0 until gw) {
            val px = st.getPixel(gx * CELL + CELL / 2, gy * CELL + CELL / 2)
            lum[gy * gw + gx] = (Color.red(px) * 3 + Color.green(px) * 6 + Color.blue(px)) / 10
        }
        Grid(gw, gh, lum)
    }

    /** Клетки, которые не сравниваются: под найденными строками (там наш перевод), под панелью кнопок и в строке состояния. */
    private fun maskFor(g: Grid, items: List<OcrItem>): BooleanArray {
        val m = BooleanArray(g.gw * g.gh)
        fun mark(r: Rect, grow: Int) {
            val x0 = (r.left / CELL - grow).coerceIn(0, g.gw - 1); val x1 = (r.right / CELL + grow).coerceIn(0, g.gw - 1)
            val y0 = (r.top / CELL - grow).coerceIn(0, g.gh - 1); val y1 = (r.bottom / CELL + grow).coerceIn(0, g.gh - 1)
            for (y in y0..y1) for (x in x0..x1) m[y * g.gw + x] = true
        }
        for (i in items) mark(i.rect, 1)
        for (r in ownRects()) mark(r, 1)
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        val sb = if (id > 0) resources.getDimensionPixelSize(id) else dp(24)
        mark(Rect(0, 0, g.gw * CELL, sb), 0)
        return m
    }

    private fun changed(a: Grid, b: Grid, mask: BooleanArray?): Boolean {
        if (a.gw != b.gw || a.gh != b.gh) return true
        var free = 0; var diff = 0
        for (i in a.lum.indices) {
            if (mask != null && mask[i]) continue
            free++
            if (Math.abs(a.lum[i] - b.lum[i]) > 28) diff++
        }
        return diff > maxOf(5, free / 150)
    }

    /** Окна самой программы (панель кнопок, меню): их текст не читаем и не переводим. */
    private fun ownRects(): List<Rect> {
        val out = ArrayList<Rect>()
        bar?.let { b -> val y = barLp?.y ?: 0; val w = b.width; out.add(Rect((sw - w) / 2, y, (sw + w) / 2, y + b.height)) }
        menuView?.let { v -> val y = (barLp?.y ?: 0) + dp(44); out.add(Rect((sw - v.width) / 2, y, (sw + v.width) / 2, y + v.height)) }
        return out
    }

    private fun notOwn(items: List<OcrItem>): List<OcrItem> {
        val own = ownRects()
        return if (own.isEmpty()) items else items.filter { i -> own.none { Rect.intersects(it, i.rect) } }
    }

    // ---- two small buttons at the very top: "Перевести экран" (like F8) and "Распознать/копировать" (like F9) ----
    private var btnLive: TextView? = null
    private var btnRec: TextView? = null
    private val BLACK = Color.argb(235, 0, 0, 0)
    private val GREEN = Color.rgb(31, 170, 75)

    private fun chip(t: String, f: () -> Unit) = TextView(this).apply {
        text = t; textSize = 12f; maxLines = 1; isSingleLine = true; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
        setPadding(dp(10), dp(6), dp(10), dp(6)); setOnClickListener { f() }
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
        val live = chip("Перевод") { setLive(!live) }
        val rec = chip("Распознать") { recognize() }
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
        main.postDelayed({ worker?.post { val bmp0 = snapshot(); val items = try { notOwn(scan(bmp0)) } finally { bmp0?.recycle() }; main.post { bar?.alpha = 1f; busy = false
            if (items.isEmpty()) { btnRec?.let { paint(it, false) }; toast("Текст не найден. Читаются языки: " + (tess?.let { langsText } ?: "—") + ". Добавьте язык текста в Меню → Настройки") } else showResults(items, true) } } }, 400)
    }

    // ---- "Перевести экран" (F8): live translation ----
    private fun setLive(on: Boolean) {
        if (on == live) return
        live = on
        btnLive?.let { paint(it, on) }
        if (on) {
            removeResults()
            resetLiveState()
            btnRec?.let { paint(it, false) }
            Toast.makeText(applicationContext, "Живой перевод включён", Toast.LENGTH_SHORT).show()
            worker?.post { liveLoop() }
        } else { removeResults(); resetLiveState() }
    }

    // ---- живой перевод без мигания: окно с переводом создаётся один раз и только меняет строки на месте.
    // Экран не трогаем, пока он не изменился (прокрутка, новая страница): сравниваем грубую сетку яркости.
    // Когда экран остановился - читаем чистый кадр (перевода на нём ещё нет), переводим и показываем. ----
    private var shownGrid: Grid? = null
    private var shownItems: List<OcrItem> = emptyList()
    private var prevGrid: Grid? = null
    private var emptyGrid: Grid? = null
    private var settle = 0

    private fun resetLiveState() { shownGrid = null; shownItems = emptyList(); prevGrid = null; emptyGrid = null; settle = 0 }

    private fun liveLoop() {
        if (!live || !alive) return
        if (tess == null) { worker?.postDelayed({ liveLoop() }, 500); return }
        try { liveStep() } catch (e: Throwable) { StLog.add(this, "ОШИБКА живого перевода: $e") }
        worker?.postDelayed({ liveLoop() }, 300)
    }

    private fun liveStep() {
        val cur = grid() ?: return
        val sg = shownGrid
        if (sg != null) {
            if (changed(cur, sg, maskFor(cur, shownItems))) {            // экран прокрутили: старый перевод уже не на месте
                main.post { resultView?.setItems(emptyList()) }
                shownGrid = null; shownItems = emptyList(); prevGrid = cur; settle = 0
            }
            return
        }
        val eg = emptyGrid
        if (eg != null) { if (!changed(cur, eg, maskFor(cur, emptyList()))) return else emptyGrid = null }
        val pg = prevGrid
        if (pg != null && !changed(cur, pg, maskFor(cur, emptyList()))) settle++ else settle = 0
        prevGrid = cur
        if (settle < 1) return
        val bmp = snapshot() ?: return
        val items = try { translateItems(notOwn(scan(bmp))) } finally { bmp.recycle() }
        if (!live || !alive) return
        val now = grid() ?: return
        if (changed(now, cur, maskFor(now, emptyList()))) { prevGrid = now; settle = 0; return }       // пока читали, экран сдвинулся
        if (items.isEmpty()) { emptyGrid = now; return }
        main.post { showLiveView().setItems(items) }
        // кадр уже с нашим переводом - с ним будем сравнивать дальше
        Thread.sleep(120)
        val s0 = frameSeq
        var waited = 0
        while (frameSeq == s0 && waited < 500) { Thread.sleep(25); waited += 25 }
        Thread.sleep(80)
        shownItems = items
        shownGrid = grid()
    }

    private fun showLiveView(): ResultView {
        resultView?.let { return it }
        val rv = ResultView(this, emptyList()) { true }
        val fl = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE     // приложение под ним работает как обычно
        val lp = WindowManager.LayoutParams(-1, -1, overlayType(), fl, PixelFormat.TRANSLUCENT)
        lp.gravity = Gravity.TOP or Gravity.START
        try { wm.addView(rv, lp); resultView = rv } catch (e: Exception) { toast("Ошибка: ${e.message}") }
        return rv
    }

    // ---- recognition (worker thread): all lines of the screen, no translation yet ----
    private class Seg(var l: Int, var t: Int, var r: Int, var b: Int, val sb: StringBuilder, var confSum: Float, var chars: Int)

    /** Сколько em занимает рамка строки: по буквам внутри (с выносными элементами сверху/снизу или без). */
    private fun emFor(text: String, h: Int): Float {
        if (text.any { Character.UnicodeBlock.of(it).let { b -> b == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS || b == Character.UnicodeBlock.HIRAGANA ||
                b == Character.UnicodeBlock.KATAKANA || b == Character.UnicodeBlock.HANGUL_SYLLABLES } }) return h / 1.0f
        val asc = text.any { it.isUpperCase() || it.isDigit() || it in "bdfhklt" || it in "бдфйЙ" }
        val desc = text.any { it in "gjpqy,;()Q" || it in "руцщдф" }
        val f = when { asc && desc -> 0.96f; asc -> 0.76f; desc -> 0.73f; else -> 0.54f }
        return h / f
    }

    /** Цвета: фон - самый частый цвет внутри рамки, текст - средний цвет самых отличающихся от фона точек. */
    private fun estimateColors(bmp: Bitmap, r: Rect): Pair<Int, Int> {
        try {
            val x0 = r.left.coerceIn(0, bmp.width - 1); val y0 = r.top.coerceIn(0, bmp.height - 1)
            val x1 = r.right.coerceIn(x0 + 1, bmp.width); val y1 = r.bottom.coerceIn(y0 + 1, bmp.height)
            val stepX = maxOf(1, (x1 - x0) / 48); val stepY = maxOf(1, (y1 - y0) / 14)
            val px = ArrayList<Int>()
            var y = y0
            while (y < y1) { var x = x0; while (x < x1) { px.add(bmp.getPixel(x, y)); x += stepX }; y += stepY }
            if (px.isEmpty()) return Pair(Color.WHITE, Color.BLACK)
            val cnt = HashMap<Int, Int>()
            for (p in px) { val k = ((Color.red(p) shr 4) shl 8) or ((Color.green(p) shr 4) shl 4) or (Color.blue(p) shr 4); cnt[k] = (cnt[k] ?: 0) + 1 }
            val mode = cnt.maxByOrNull { it.value }!!.key
            var br = 0; var bg = 0; var bb = 0; var bn = 0
            for (p in px) { val k = ((Color.red(p) shr 4) shl 8) or ((Color.green(p) shr 4) shl 4) or (Color.blue(p) shr 4)
                if (k == mode) { br += Color.red(p); bg += Color.green(p); bb += Color.blue(p); bn++ } }
            val bgc = Color.rgb(br / bn, bg / bn, bb / bn)
            var fr = 0; var fg = 0; var fb = 0; var fn = 0
            for (p in px) {
                val d = Math.abs(Color.red(p) - Color.red(bgc)) + Math.abs(Color.green(p) - Color.green(bgc)) + Math.abs(Color.blue(p) - Color.blue(bgc))
                if (d > 200) { fr += Color.red(p); fg += Color.green(p); fb += Color.blue(p); fn++ }
            }
            fun lum(c: Int) = 0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)
            var fgc = if (fn >= 2) Color.rgb(fr / fn, fg / fn, fb / fn) else (if (lum(bgc) > 140) Color.BLACK else Color.WHITE)
            if (Math.abs(lum(fgc) - lum(bgc)) < 70) fgc = if (lum(bgc) > 140) Color.BLACK else Color.WHITE
            return Pair(bgc, fgc)
        } catch (e: Exception) { return Pair(Color.WHITE, Color.BLACK) }
    }

    /** Один проход распознавания по картинке bmp (k - во сколько раз она увеличена относительно экрана); цвета берутся с настоящего кадра src. */
    private fun ocrPass(api: TessBaseAPI, bmp: Bitmap, k: Float, src: Bitmap): List<OcrItem> {
        api.setImage(bmp)
        api.getUTF8Text()
        val out = ArrayList<OcrItem>()
        val it = api.resultIterator ?: return out
        var seg: Seg? = null
        fun flush() {
            val g = seg ?: return
            seg = null
            val text = g.sb.toString().trim()
            val rect = Rect((g.l / k).toInt(), (g.t / k).toInt(), Math.ceil((g.r / k).toDouble()).toInt(), Math.ceil((g.b / k).toDouble()).toInt())
            val conf = if (g.chars > 0) g.confSum / g.chars else 0f
            if (text.length >= 2 && text.any { c -> c.isLetter() } && rect.width() > 8 && rect.height() > 6 && conf >= 40f) {
                val (bg, fg) = estimateColors(src, rect)
                out.add(OcrItem(rect, text, null, bg, fg, emFor(text, rect.height()), conf))
            }
        }
        try {
            it.begin()
            do {
                val w = (it.getUTF8Text(TessBaseAPI.PageIteratorLevel.RIL_WORD) ?: "").trim()
                val r = it.getBoundingRect(TessBaseAPI.PageIteratorLevel.RIL_WORD)
                val conf = it.confidence(TessBaseAPI.PageIteratorLevel.RIL_WORD)
                if (w.isEmpty() || r == null || conf < 30f || r.height() < 5) continue
                val g = seg
                if (g != null) {
                    val gh = g.b - g.t; val rh = r.height()
                    val ov = minOf(g.b, r.bottom) - maxOf(g.t, r.top)
                    val h = maxOf(gh, rh)
                    // то же слово-строка: по высоте совпадает, идёт правее и промежуток обычный (больше - это другой столбец таблицы)
                    if (ov >= 0.5f * minOf(gh, rh) && r.left >= g.r - h * 0.3f && r.left - g.r <= h * 1.0f) {
                        g.sb.append(' ').append(w)
                        g.l = minOf(g.l, r.left); g.t = minOf(g.t, r.top); g.r = maxOf(g.r, r.right); g.b = maxOf(g.b, r.bottom)
                        g.confSum += conf * w.length; g.chars += w.length
                        continue
                    }
                    flush()
                }
                seg = Seg(r.left, r.top, r.right, r.bottom, StringBuilder(w), conf * w.length, w.length)
            } while (it.next(TessBaseAPI.PageIteratorLevel.RIL_WORD))
            flush()
        } finally { it.delete() }
        return out
    }

    /** Объединяет два прохода: строки второго добавляются, если не совпадают с найденными, или заменяют их при заметно большей уверенности. */
    private fun mergePasses(a: List<OcrItem>, b: List<OcrItem>): List<OcrItem> {
        val res = ArrayList(a)
        for (n in b) {
            val area = (n.rect.width() * n.rect.height()).toFloat().coerceAtLeast(1f)
            val hits = res.filter { o -> Rect.intersects(o.rect, n.rect) &&
                (maxOf(0, minOf(o.rect.right, n.rect.right) - maxOf(o.rect.left, n.rect.left)) * maxOf(0, minOf(o.rect.bottom, n.rect.bottom) - maxOf(o.rect.top, n.rect.top))) / area > 0.4f }
            if (hits.isEmpty()) res.add(n)
            else if (n.conf > (hits.maxOf { it.conf }) + 10f && n.text.length >= hits.sumOf { it.text.length } * 0.8) { res.removeAll(hits.toSet()); res.add(n) }
        }
        return res
    }

    private fun scan(bmp: Bitmap?): List<OcrItem> {
        val api = tess
        if (bmp == null || api == null) { StLog.add(this, "Кадра экрана нет (frame=${bmp != null}, ocr=${api != null})"); return emptyList() }
        val t0 = System.currentTimeMillis()
        StLog.add(this, "Кадров получено: $frameSeq, середина кадра: #" + Integer.toHexString(bmp.getPixel(bmp.width / 2, bmp.height / 2)))
        var items: List<OcrItem> = emptyList()
        var second = 0
        try {
            items = ocrPass(api, bmp, 1f, bmp)
            val hs = items.map { it.rect.height() }.sorted()
            val med = if (hs.isEmpty()) 0 else hs[hs.size / 4]          // нижняя четверть: мелкие подписи рядом с крупными заголовками тоже увеличиваем
            // мелкий шрифт (или почти ничего не найдено): Tesseract читает лучше буквы высотой от ~25 пикселей - увеличиваем кадр и читаем ещё раз
            if (items.size < 3 || med < 26) {
                var k = if (med > 0) 30f / med else 2f
                k = k.coerceIn(1.5f, 3.5f)
                k = minOf(k, 4800f / maxOf(bmp.width, bmp.height))
                if (k >= 1.3f) {
                    val big = Bitmap.createBitmap((bmp.width * k).toInt(), (bmp.height * k).toInt(), Bitmap.Config.ARGB_8888)
                    val pt = Paint(Paint.FILTER_BITMAP_FLAG).apply {
                        val cm = ColorMatrix(floatArrayOf(1.25f, 0f, 0f, 0f, -20f, 0f, 1.25f, 0f, 0f, -20f, 0f, 0f, 1.25f, 0f, -20f, 0f, 0f, 0f, 1f, 0f))
                        colorFilter = ColorMatrixColorFilter(cm)
                    }
                    Canvas(big).drawBitmap(bmp, null, Rect(0, 0, big.width, big.height), pt)
                    try {
                        val more = ocrPass(api, big, k, bmp)
                        second = more.size
                        items = mergePasses(items, more)
                    } finally { big.recycle() }
                }
            }
        } catch (e: Throwable) { StLog.add(this, "ОШИБКА распознавания: $e"); toast("Ошибка: ${e.message}") }
        StLog.add(this, "Кадр ${bmp.width}x${bmp.height}: найдено строк ${items.size} (второй проход: $second) за ${System.currentTimeMillis() - t0} мс")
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

    // ---- translation of one line: the built-in offline translator (ML Kit, ~59 languages) first, Google online as a reserve ----
    private fun translateLine(text: String): String? {
        synchronized(cache) { cache[text]?.let { return if (it.isEmpty()) null else it } }
        val (res, same) = translateRaw(text)
        // строка уже на языке перевода - не трогаем; но чужие слова внутри неё (platform, update...) переводим
        val out = if (same) mixedFix(text) else if (res.isNullOrBlank()) null else res
        synchronized(cache) { cache[text] = out ?: ""; if (cache.size > 800) cache.clear() }
        return out
    }

    /** (перевод, «строка уже на языке перевода»): сначала встроенный офлайн-переводчик, Google - запасной. */
    private fun translateRaw(text: String): Pair<String?, Boolean> {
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
        return Pair(res, same)
    }

    private fun scriptOfLang(code: String): Character.UnicodeScript = when (code) {
        "ru", "uk", "be", "bg", "sr", "mk", "kk", "ky", "mn", "tg" -> Character.UnicodeScript.CYRILLIC
        "el" -> Character.UnicodeScript.GREEK
        "ar", "fa", "ur", "ps", "ku" -> Character.UnicodeScript.ARABIC
        "he", "yi" -> Character.UnicodeScript.HEBREW
        "ja" -> Character.UnicodeScript.HIRAGANA
        "ko" -> Character.UnicodeScript.HANGUL
        "zh" -> Character.UnicodeScript.HAN
        "hi", "mr", "ne" -> Character.UnicodeScript.DEVANAGARI
        "th" -> Character.UnicodeScript.THAI
        "bn" -> Character.UnicodeScript.BENGALI
        "ka" -> Character.UnicodeScript.GEORGIAN
        "hy" -> Character.UnicodeScript.ARMENIAN
        else -> Character.UnicodeScript.LATIN
    }

    /**
     * Строка на языке перевода с вкраплениями чужих слов: переводятся только цепочки слов другого алфавита
     * («Возможности зависят от platform» -> «...от платформа»). Названия (все слова с заглавной: Google Play Store) и короткие слова остаются как есть.
     * Возвращает исправленную строку или null, если чужих слов нет.
     */
    private fun mixedFix(text: String): String? {
        val mine = scriptOfLang(dst)
        val tokens = text.split(" ").toMutableList()
        fun foreign(t: String): Boolean {
            val letters = t.filter { it.isLetter() }
            if (letters.length < 1) return false
            val sc = Character.UnicodeScript.of(letters[0].code)
            if (sc == Character.UnicodeScript.COMMON || sc == Character.UnicodeScript.INHERITED) return false
            return if (mine == Character.UnicodeScript.HIRAGANA) sc != Character.UnicodeScript.HIRAGANA && sc != Character.UnicodeScript.KATAKANA && sc != Character.UnicodeScript.HAN
                   else sc != mine
        }
        var changed = false
        var i = 0
        while (i < tokens.size) {
            if (!foreign(tokens[i])) { i++; continue }
            var j = i
            while (j < tokens.size && foreign(tokens[j])) j++
            val run = tokens.subList(i, j).toList()
            val words = run.map { w -> w.trim { !it.isLetterOrDigit() } }.filter { it.isNotEmpty() }
            val brand = words.all { w -> w[0].isUpperCase() || w.any { it.isDigit() } || w.drop(1).any { it.isUpperCase() } }
            val tiny = words.sumOf { it.count { c -> c.isLetter() } } < 3
            if (!brand && !tiny) {
                val joined = run.joinToString(" ")
                val tr = translateRaw(joined).first
                if (!tr.isNullOrBlank() && !tr.equals(joined, ignoreCase = true)) {
                    for (k in i until j) tokens[k] = if (k == i) tr else ""
                    changed = true
                }
            }
            i = j
        }
        return if (changed) tokens.filter { it.isNotEmpty() }.joinToString(" ") else null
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
