package com.babelo.app.sv

import com.babelo.app.R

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
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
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
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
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
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.googlecode.tesseract.android.TessBaseAPI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** em — оценка размера шрифта оригинала в пикселях (0 — неизвестно); conf — уверенность распознавания. */
class OcrItem(val rect: Rect, var text: String, var tr: String?, val bg: Int, val fg: Int, var em: Float = 0f, val conf: Float = 100f)

/** Плавающая кнопка 📷: по нажатию распознаёт весь текст на экране, рисует поверх него (на тех же местах) оригинал или перевод. Нажатие на строку копирует её. */
class OverlayOcrService : Service() {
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
    private var translator: Translator? = null
    private var translatorReady = false
    private var fab: TextView? = null
    private var dot: StatusDot? = null
    private var resultView: ResultView? = null
    private var bar: LinearLayout? = null
    @Volatile private var busy = false
    @Volatile private var alive = false
    private var showTr = true
    private var sw = 0
    private var sh = 0

    private fun toast(t: String) = main.post { Toast.makeText(applicationContext, t, Toast.LENGTH_LONG).show() }
    override fun attachBaseContext(newBase: Context) { super.attachBaseContext(wrapUi(newBase)) }
    override fun onBind(intent: Intent?): IBinder? = null

    companion object { @Volatile var active = false }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        active = true
        if (intent?.action == "STOP") { stopSelf(); return START_NOT_STICKY }
        if (alive) return START_NOT_STICKY
        startFg()
        val code = intent?.getIntExtra("code", 0) ?: 0
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) intent?.getParcelableExtra("data", Intent::class.java)
        else @Suppress("DEPRECATION") intent?.getParcelableExtra("data")
        if (data == null) { stopSelf(); return START_NOT_STICKY }
        alive = true
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val p = getSharedPreferences("cfg", MODE_PRIVATE)
        val ocr = LANGS.firstOrNull { it.code == p.getString("ocr", "en") } ?: LANGS[11]
        val dst = p.getString("tts", "ru") ?: "ru"
        val wantTr = p.getBoolean("translate", true) && ocr.code != dst
        val (w, h) = realSize(this); sw = w; sh = h
        thread = HandlerThread("ovocr").also { it.start() }
        worker = Handler(thread!!.looper)
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mp = mpm.getMediaProjection(code, data)
            mp.registerCallback(object : MediaProjection.Callback() { override fun onStop() { main.post { stopSelf() } } }, main)
            projection = mp
            val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
            reader = r
            r.setOnImageAvailableListener({ rd -> onFrame(rd) }, worker)
            display = mp.createVirtualDisplay("svocr", w, h, resources.displayMetrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, null)
        } catch (e: Exception) { toast(getString(R.string.err, e.message ?: "")); stopSelf(); return START_NOT_STICKY }

        if (wantTr) {
            val s = TranslateLanguage.fromLanguageTag(ocr.code); val d = TranslateLanguage.fromLanguageTag(dst)
            if (s != null && d != null) {
                val t = Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(s).setTargetLanguage(d).build())
                translator = t
                toast(getString(R.string.tr_loading))
                t.downloadModelIfNeeded().addOnSuccessListener { translatorReady = true; toast(getString(R.string.tr_ready)) }
                    .addOnFailureListener { toast(getString(R.string.tr_fail)) }
            } else toast(getString(R.string.tr_unsupported))
        }
        worker!!.post {
            if (!downloadTess(this, ocr.tess)) { toast(getString(R.string.data_fail)); main.post { stopSelf() }; return@post }
            val api = TessBaseAPI()
            if (!api.init(filesDir.absolutePath, ocr.tess)) { toast(getString(R.string.ocr_fail)); main.post { stopSelf() }; return@post }
            api.pageSegMode = TessBaseAPI.PageSegMode.PSM_SPARSE_TEXT
            tess = api
        }
        main.post { addFab() }
        return START_NOT_STICKY
    }

    private fun startFg() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel("svo", getString(R.string.app_title), NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 2, Intent(this, OverlayOcrService::class.java).setAction("STOP"), PendingIntent.FLAG_IMMUTABLE)
        val n: Notification = NotificationCompat.Builder(this, "svo")
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setContentTitle(getString(R.string.ov_notif_title))
            .setContentText(getString(R.string.ov_ready))
            .addAction(0, getString(R.string.notif_stop), stop).setOngoing(true).build()
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
        ServiceCompat.startForeground(this, 2, n, type)
    }

    // ---- кадры экрана ----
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

    // ---- кнопка 📷 ----
    private fun overlayType() = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun addFab() {
        try { dot = StatusDot(this, wm, main).also { it.show() } } catch (_: Exception) {}
        val f = TextView(this).apply {
            text = "📷"; textSize = 26f; gravity = Gravity.CENTER
            setBackgroundColor(Color.argb(200, 30, 90, 220)); setTextColor(Color.WHITE)
        }
        val lp = WindowManager.LayoutParams(dp(56), dp(56), overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT)
        lp.gravity = Gravity.TOP or Gravity.START; lp.x = sw - dp(56); lp.y = sh / 3
        var dx = 0f; var dy = 0f; var sx = 0; var sy = 0; var moved = false
        f.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { dx = e.rawX; dy = e.rawY; sx = lp.x; sy = lp.y; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    if (Math.abs(e.rawX - dx) > dp(8) || Math.abs(e.rawY - dy) > dp(8)) moved = true
                    if (moved) { lp.x = sx + (e.rawX - dx).toInt(); lp.y = sy + (e.rawY - dy).toInt(); try { wm.updateViewLayout(f, lp) } catch (_: Exception) {} }
                }
                MotionEvent.ACTION_UP -> if (!moved) scan()
            }
            true
        }
        try { wm.addView(f, lp); fab = f } catch (e: Exception) { toast(getString(R.string.overlay_perm)); stopSelf() }
    }

    private fun scan() {
        if (busy || tess == null) return
        busy = true
        dot?.flash(DOT_ORANGE, 1500)
        removeResults()
        fab?.visibility = View.INVISIBLE
        main.postDelayed({ worker?.post { doScan() } }, 450)   // даём исчезнуть нашим окнам и обновиться кадру
    }

    private fun doScan() {
        val bmp = frame
        val api = tess
        if (bmp == null || api == null) { finishScan(emptyList()); return }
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
                    if (r != null && conf >= 45 && txt.length >= 2 && txt.any { c -> c.isLetter() } && r.width() > 8 && r.height() > 8) {
                        val rr = Rect(r)
                        val bg = sampleBg(bmp, rr)
                        val lum = (0.299 * Color.red(bg) + 0.587 * Color.green(bg) + 0.114 * Color.blue(bg))
                        items.add(OcrItem(rr, txt, null, bg, if (lum > 140) Color.BLACK else Color.WHITE))
                    }
                } while (it.next(TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE))
                it.delete()
            }
        } catch (e: Exception) { toast(getString(R.string.err, e.message ?: "")) }
        val t = translator
        if (t != null && translatorReady && items.isNotEmpty()) {
            val latch = CountDownLatch(items.size)
            for (item in items) {
                t.translate(item.text).addOnSuccessListener { item.tr = it; latch.countDown() }
                    .addOnFailureListener { latch.countDown() }
            }
            latch.await(25, TimeUnit.SECONDS)
        }
        finishScan(items)
    }

    private fun sampleBg(bmp: Bitmap, r: Rect): Int {
        return try {
            val x = r.left.coerceIn(0, bmp.width - 2); val y = r.top.coerceIn(0, bmp.height - 2)
            val w = r.width().coerceIn(1, bmp.width - x); val h = r.height().coerceIn(1, bmp.height - y)
            val c = Bitmap.createBitmap(bmp, x, y, w, h)
            val one = Bitmap.createScaledBitmap(c, 1, 1, true)
            val px = one.getPixel(0, 0)
            Color.rgb(Color.red(px), Color.green(px), Color.blue(px))
        } catch (e: Exception) { Color.WHITE }
    }

    private fun finishScan(items: List<OcrItem>) {
        main.post {
            busy = false
            if (items.isEmpty()) {
                Toast.makeText(applicationContext, getString(R.string.ov_nothing), Toast.LENGTH_SHORT).show()
                fab?.visibility = View.VISIBLE
            } else showResults(items)
        }
    }

    // ---- результат поверх экрана ----
    private fun showResults(items: List<OcrItem>) {
        showTr = items.any { it.tr != null }
        val rv = ResultView(this, items) { showTr }
        rv.onCopy = { copy(it) }
        val lp = WindowManager.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT, overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT)
        lp.gravity = Gravity.TOP or Gravity.START
        val b = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setBackgroundColor(Color.argb(230, 25, 25, 25)); setPadding(dp(6), dp(6), dp(6), dp(6)) }
        val toggle = Button(this).apply { text = if (showTr) getString(R.string.ov_original) else getString(R.string.ov_translation); isAllCaps = false }
        toggle.visibility = if (items.any { it.tr != null }) View.VISIBLE else View.GONE
        toggle.setOnClickListener {
            showTr = !showTr
            toggle.text = if (showTr) getString(R.string.ov_original) else getString(R.string.ov_translation)
            resultView?.invalidate()
        }
        val all = Button(this).apply { text = getString(R.string.ov_copy_all); isAllCaps = false }
        all.setOnClickListener { copy(items.joinToString("\n") { if (showTr) (it.tr ?: it.text) else it.text }) }
        val close = Button(this).apply { text = getString(R.string.ov_close); isAllCaps = false }
        close.setOnClickListener { removeResults(); fab?.visibility = View.VISIBLE }
        for (v in listOf(toggle, all, close)) b.addView(v, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val lp2 = WindowManager.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT, overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT)
        lp2.gravity = Gravity.BOTTOM
        try { wm.addView(rv, lp); resultView = rv; wm.addView(b, lp2); bar = b } catch (e: Exception) { toast(getString(R.string.err, e.message ?: "")) }
    }

    private fun removeResults() {
        try { resultView?.let { wm.removeView(it) } } catch (_: Exception) {}
        try { bar?.let { wm.removeView(it) } } catch (_: Exception) {}
        resultView = null; bar = null
    }

    private fun copy(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("text", text))
        Toast.makeText(applicationContext, getString(R.string.ov_copied), Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        active = false
        alive = false
        removeResults()
        dot?.remove()
        try { fab?.let { wm.removeView(it) } } catch (_: Exception) {}
        try { display?.release() } catch (_: Exception) {}
        try { reader?.close() } catch (_: Exception) {}
        try { projection?.stop() } catch (_: Exception) {}
        try { tess?.recycle() } catch (_: Exception) {}
        try { translator?.close() } catch (_: Exception) {}
        thread?.quitSafely()
        super.onDestroy()
    }
}

/**
 * Рисует найденные строки на тех же местах, где они были на экране: тот же размер шрифта, цвет текста и фона.
 * Перевод длиннее оригинала занимает свободное место справа в той же строке, потом слегка сжимается, и только потом уменьшается.
 * Нажатие на строку - копирование. setItems меняет строки на месте, без пересоздания окна - поэтому ничего не мигает.
 */
class ResultView(ctx: Context, items0: List<OcrItem>, private val useTr: () -> Boolean) : View(ctx) {
    var onCopy: (String) -> Unit = {}
    var onTap: ((OcrItem) -> Unit)? = null
    private var items: List<OcrItem> = items0
    private var limits = IntArray(0)
    private val bgPaint = Paint()
    private val tp = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val border = Paint().apply { style = Paint.Style.STROKE; strokeWidth = 2f; color = Color.argb(160, 43, 108, 255) }

    private fun shown(i: OcrItem) = if (useTr()) (i.tr ?: i.text) else i.text

    fun setItems(list: List<OcrItem>) {
        items = list
        limits = IntArray(0)
        invalidate()
    }

    private fun computeLimits() { limits = ItemPainter.limits(items, width) }

    override fun onDraw(c: Canvas) {
        val list = items
        if (list.isEmpty()) return
        if (limits.size != list.size) computeLimits()
        ItemPainter.draw(c, list, useTr(), limits, width, tp, bgPaint, border)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.action == MotionEvent.ACTION_UP) {
            val x = e.x.toInt(); val y = e.y.toInt()
            items.firstOrNull { it.rect.contains(x, y) }?.let { val t = onTap; if (t != null) t(it) else onCopy(shown(it)) }
        }
        return true
    }
}


/** Рисует строки поверх картинки: тот же шрифт, на тех же местах, того же размера букв (общий для экрана и фото). */
object ItemPainter {
    fun limits(items: List<OcrItem>, width: Int): IntArray {
        val n = items.size
        val out = IntArray(n)
        for (a in 0 until n) {
            val ra = items[a].rect
            var lim = width - 4
            for (b in 0 until n) {
                if (a == b) continue
                val rb = items[b].rect
                val ov = minOf(ra.bottom, rb.bottom) - maxOf(ra.top, rb.top)
                if (ov >= 0.4f * minOf(ra.height(), rb.height()) && rb.left >= ra.right - 2 && rb.left - 4 < lim) lim = rb.left - 4
            }
            out[a] = maxOf(lim, ra.right)
        }
        return out
    }


    fun draw(c: Canvas, list: List<OcrItem>, translated: Boolean, limits: IntArray, width: Int, tp: TextPaint, bgPaint: Paint, border: Paint) {
        if (list.isEmpty()) return
        for ((idx, i) in list.withIndex()) {
            val r = i.rect
            val pad = maxOf(2, r.height() / 8)
            val text = if (translated) (i.tr ?: i.text) else i.text
            val em = if (i.em > 0f) i.em else r.height() * 0.8f
            tp.color = i.fg
            tp.textScaleX = 1f
            var size = em
            tp.textSize = size
            val availW = (limits[idx] - r.left).coerceAtLeast(r.width()) - 2 * pad
            var tw = tp.measureText(text)
            var lines: StaticLayout? = null
            if (tw > availW) {
                var sx = 1f
                while (sx > 0.8f && tw * sx > availW) sx -= 0.05f           // сначала немного сжимаем буквы по ширине
                tp.textScaleX = sx
                tw = tp.measureText(text)
                if (tw > availW) {
                    var k = 1f
                    while (k > 0.66f && tw > availW) { k -= 0.04f; tp.textSize = em * k; tw = tp.measureText(text) }
                    if (tw > availW) {                                      // совсем длинный перевод: два-три строки того же шрифта
                        tp.textScaleX = 1f
                        tp.textSize = em * 0.85f
                        lines = StaticLayout.Builder.obtain(text, 0, text.length, tp, availW.coerceAtLeast(10))
                            .setAlignment(Layout.Alignment.ALIGN_NORMAL).setIncludePad(false).build()
                    }
                }
            }
            val centered = Math.abs(r.centerX() - width / 2) < width * 0.04f && r.width() < width * 0.9f
            val boxW = if (lines != null) availW else tw.toInt().coerceAtLeast(r.width() - 2 * pad)
            val boxH = if (lines != null) maxOf(lines.height, r.height()) else r.height()
            val left = if (centered) r.centerX() - boxW / 2 else r.left
            val bgRect = Rect(left - pad, r.top - pad / 2, left + boxW + pad, r.top + boxH + pad / 2)
            bgRect.union(Rect(r.left - pad, r.top - pad / 2, r.right + pad, r.bottom + pad / 2))
            bgPaint.color = i.bg
            c.drawRect(bgRect, bgPaint)
            if (!translated) c.drawRect(bgRect, border)
            if (lines != null) {
                c.save(); c.translate(left.toFloat(), r.top.toFloat()); lines.draw(c); c.restore()
            } else {
                val fm = tp.fontMetrics
                val base = r.exactCenterY() - (fm.ascent + fm.descent) / 2f
                val x = if (centered) r.exactCenterX() - tw / 2f else r.left.toFloat()
                c.drawText(text, x, base, tp)
            }
        }
    }
}
