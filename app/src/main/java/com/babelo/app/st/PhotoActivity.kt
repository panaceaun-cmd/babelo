package com.babelo.app.st

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.media.ExifInterface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import com.babelo.app.Pill
import com.babelo.app.sv.ItemPainter
import com.babelo.app.sv.LANGS
import com.babelo.app.sv.OcrItem
import com.babelo.app.sv.downloadTess
import com.babelo.app.sv.uiCode
import com.babelo.app.sv.wrapUi
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.googlecode.tesseract.android.TessBaseAPI
import org.json.JSONArray
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * ScreenTranslator → «Фото»: открывает камеру (или галерею), распознаёт ВЕСЬ текст на снимке и переводит его.
 * Вверху всё время написано, что программа делает сейчас (распознаёт / переводит N из M / готово).
 * Перевод рисуется поверх фото на тех же местах; фото можно приближать пальцами; строка по нажатию копируется.
 */
class PhotoActivity : ComponentActivity() {
    private val prefs by lazy { getSharedPreferences("cfg", Context.MODE_PRIVATE) }
    private val main = Handler(Looper.getMainLooper())
    private val exec = Executors.newSingleThreadExecutor()
    private lateinit var statusTv: TextView
    private lateinit var photoView: PhotoView
    private lateinit var listScroll: ScrollView
    private lateinit var listTv: TextView
    private lateinit var trBtn: Button
    private lateinit var viewBtn: Button
    private var items: List<OcrItem> = emptyList()
    private var showTr = true
    private var tess: TessBaseAPI? = null
    private var shot: File? = null
    private val kit = HashMap<String, Translator>()
    private var dst = "en"
    private var started = false

    override fun attachBaseContext(newBase: Context) { super.attachBaseContext(wrapUi(newBase)) }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private val camera = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val f = shot
        if (ok && f != null && f.length() > 0) load(Uri.fromFile(f)) else if (!started) { toast("Снимок не сделан"); finish() }
    }
    private val gallery = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) load(uri) else if (!started) finish()
    }

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        try { create() } catch (e: Throwable) { com.babelo.app.ErrorScreen.show(this, "Фото", e); return }
        dst = prefs.getString("st_dst", "").let { if (it.isNullOrEmpty()) uiCode(this) else it }
        when {
            intent.getBooleanExtra("camera", false) -> takePhoto()
            intent.getBooleanExtra("gallery", false) -> gallery.launch("image/*")
            else -> setStatus("Выберите: 📷 снять новое фото или 🖼 открыть из галереи")
        }
    }

    private fun create() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.rgb(12, 20, 44)) }
        statusTv = TextView(this).apply { textSize = 14f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(10), dp(8), dp(10)); text = "ScreenTranslator · Фото" }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setBackgroundColor(Color.rgb(24, 40, 90)); gravity = android.view.Gravity.CENTER_VERTICAL }
        top.addView(statusTv, LinearLayout.LayoutParams(0, -2, 1f))
        top.addView(Button(this).apply { text = "×"; textSize = 24f; isAllCaps = false; Pill.style(this, 4); minHeight = 0; minimumHeight = dp(44); minWidth = dp(54); setPadding(0, 0, 0, 0)
            setOnClickListener { finish() } }, LinearLayout.LayoutParams(dp(54), dp(44)).apply { setMargins(dp(4), dp(4), dp(8), dp(4)) })
        root.addView(top, LinearLayout.LayoutParams(-1, -2))
        val holder = FrameLayout(this)
        photoView = PhotoView(this).apply { onTap = { editItem(it) } }
        holder.addView(photoView, FrameLayout.LayoutParams(-1, -1))
        listTv = TextView(this).apply { textSize = 15f; setTextColor(Color.WHITE); setPadding(dp(14), dp(10), dp(14), dp(10)); setTextIsSelectable(true) }
        listScroll = ScrollView(this).apply { setBackgroundColor(Color.rgb(12, 20, 44)); visibility = View.GONE; addView(listTv) }
        holder.addView(listScroll, FrameLayout.LayoutParams(-1, -1))
        root.addView(holder, LinearLayout.LayoutParams(-1, 0, 1f))

        fun btn(t: String, idx: Int, f: () -> Unit) = Button(this).apply { text = t; isAllCaps = false; textSize = 12f; Pill.style(this, idx); setOnClickListener { f() }
            minHeight = 0; minimumHeight = dp(44); setPadding(dp(4), dp(4), dp(4), dp(4)) }
        fun row(vararg b: Button) = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(6), dp(3), dp(6), dp(3))
            for (x in b) addView(x, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(3), 0, dp(3), 0) }) }
        trBtn = btn("Перевод", 0) { toggleTr() }
        viewBtn = btn("Списком", 0) { toggleList() }
        val copyAll = btn("📋 Копия", 0) { copy(allText()) }
        root.addView(row(btn("📷 Снять", 1) { takePhoto() }, btn("🖼 Галерея", 1) { gallery.launch("image/*") }, btn("▶ Перевести", 1) { translateAll() }))
        root.addView(row(trBtn, viewBtn, copyAll))
        setContentView(root)
    }

    private fun toast(t: String) = Toast.makeText(applicationContext, t, Toast.LENGTH_LONG).show()
    private fun setStatus(t: String) { main.post { statusTv.text = t } }

    private fun copy(text: String) {
        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("text", text))
        Toast.makeText(applicationContext, "Скопировано", Toast.LENGTH_SHORT).show()
    }

    private fun allText() = sorted().joinToString("\n") { if (showTr) (it.tr ?: it.text) else it.text }
    private fun sorted() = items.sortedWith(compareBy({ it.rect.top / 12 }, { it.rect.left }))

    private fun refresh() { photoView.setData(photoView.bmp, items, showTr); fillList(); trBtn.text = if (showTr) "Оригинал" else "Перевод" }

    private fun toggleTr() {
        if (items.isEmpty()) { toast("Сначала снимите или выберите фото"); return }
        if (items.none { it.tr != null }) { translateAll(); return }
        showTr = !showTr; refresh()
    }

    private var translating = false

    /** «Перевести»: переводит распознанные (и исправленные) строки; абзац целиком, потом слова раскладываются по строкам на их места. */
    private fun translateAll() {
        if (items.isEmpty()) { toast("Сначала снимите или выберите фото"); return }
        if (translating) return
        if (items.all { it.tr != null }) { showTr = true; refresh(); return }
        translating = true
        val all = items
        exec.execute {
            try {
                val groups = StOcr.paragraphs(all).filter { g -> g.any { it.tr == null } }
                val total = groups.size
                val done = AtomicInteger(0)
                setStatus("⏳ ПЕРЕВОЖУ на ${LANGS.firstOrNull { it.code == dst }?.name ?: dst}: 0 из $total…")
                val pool = Executors.newFixedThreadPool(4)
                val futs = groups.map { g -> pool.submit<List<String?>> {
                    val r: List<String?> = try {
                        if (g.size == 1) listOf(translateOne(g[0].text))
                        else {
                            val tr = translateOne(StOcr.joinLines(g.map { it.text }))
                            val parts = if (tr == null) null else (StOcr.distributeByWidth(tr, g) ?: StOcr.distribute(tr, g.map { it.text.length }))
                            parts ?: g.map { translateOne(it.text) }
                        }
                    } catch (e: Exception) { g.map { null } }
                    setStatus("⏳ ПЕРЕВОЖУ: ${done.incrementAndGet()} из $total…"); r } }
                for ((gi, f) in futs.withIndex()) {
                    val trs = try { f.get(120, TimeUnit.SECONDS) } catch (e: Exception) { null } ?: continue
                    for ((li, item) in groups[gi].withIndex()) {
                        val tr = trs.getOrNull(li)
                        if (tr != null && tr.isNotBlank() && !tr.equals(item.text, ignoreCase = true)) item.tr = tr
                    }
                }
                pool.shutdown()
                val n = all.count { it.tr != null }
                main.post { showTr = n > 0; refresh() }
                setStatus(if (n > 0) "✓ Переведено строк: $n из ${all.size}. Нажмите на строку — исправить или скопировать."
                    else "Перевод не получился: нет интернета и офлайн-модели. Подключитесь к сети и нажмите «Перевести» ещё раз.")
            } catch (e: Throwable) { setStatus("Ошибка перевода: $e") } finally { translating = false }
        }
    }

    /** Нажатие на строку: окошко с текстом — исправить, скопировать. */
    private fun editItem(it: OcrItem) {
        val et = android.widget.EditText(this).apply { setText(if (showTr) (it.tr ?: it.text) else it.text); minLines = 2; textSize = 16f }
        android.app.AlertDialog.Builder(this)
            .setTitle(if (showTr && it.tr != null) "Перевод (можно исправить)" else "Распознанный текст (можно исправить)")
            .setView(et)
            .setPositiveButton("Применить") { _, _ ->
                val t = et.text.toString().trim()
                if (t.isNotEmpty()) { if (showTr && it.tr != null) it.tr = t else { it.text = t; it.tr = null } }
                refresh() }
            .setNeutralButton("Копировать") { _, _ -> copy(et.text.toString()) }
            .setNegativeButton("Отмена", null).show()
    }

    private fun toggleList() {
        val toList = listScroll.visibility != View.VISIBLE
        listScroll.visibility = if (toList) View.VISIBLE else View.GONE
        viewBtn.text = if (toList) "На фото" else "Списком"
        fillList()
    }

    private fun fillList() {
        val sb = StringBuilder()
        for (i in sorted()) { sb.append(i.text).append('\n'); if (i.tr != null) sb.append("→ ").append(i.tr).append('\n'); sb.append('\n') }
        listTv.text = if (sb.isEmpty()) "Текста пока нет" else sb.toString()
    }

    // ---- получение снимка ----
    private fun takePhoto() {
        try {
            val dir = File(cacheDir, "photos"); dir.mkdirs()
            dir.listFiles()?.filter { it.lastModified() < System.currentTimeMillis() - 3600_000 }?.forEach { it.delete() }
            val f = File(dir, "photo_${System.currentTimeMillis()}.jpg"); shot = f
            camera.launch(FileProvider.getUriForFile(this, "com.babelo.app.updates", f))
        } catch (e: Exception) { toast("Не удалось открыть камеру: ${e.message}"); if (!started) finish() }
    }

    private fun load(uri: Uri) {
        started = true
        setStatus("⏳ Открываю снимок…")
        exec.execute {
            try {
                val bmp = decode(uri) ?: run { setStatus("Не удалось открыть снимок"); return@execute }
                main.post { showTr = false; items = emptyList(); photoView.setData(bmp, emptyList(), false); fillList(); trBtn.text = "Перевод" }
                process(bmp)
            } catch (e: Throwable) { setStatus("Ошибка: $e") }
        }
    }

    /** Фото не больше 3200 пикселей по длинной стороне, повёрнутое как снято. */
    private fun decode(uri: Uri): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o) }
        var sample = 1
        while (maxOf(o.outWidth, o.outHeight) / sample > 3200) sample *= 2
        val o2 = BitmapFactory.Options().apply { inSampleSize = sample }
        val raw = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o2) } ?: return null
        val rot = try { contentResolver.openInputStream(uri)?.use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) } ?: 1 } catch (e: Exception) { 1 }
        val deg = when (rot) { 6 -> 90f; 3 -> 180f; 8 -> 270f; else -> 0f }
        if (deg == 0f) return raw
        val m = Matrix().apply { postRotate(deg) }
        return Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true).also { if (it !== raw) raw.recycle() }
    }

    // ---- распознавание ----
    private fun ensureTess(): TessBaseAPI? {
        tess?.let { return it }
        val codes = listOf(prefs.getString("st_l1", "en"), prefs.getString("st_l2", "es"), prefs.getString("st_l3", ""))
            .filterNotNull().filter { c -> c.isNotEmpty() && LANGS.any { it.code == c } }.distinct()
        val chosen = codes.mapNotNull { c -> LANGS.firstOrNull { it.code == c } }.ifEmpty { listOf(LANGS.first { it.code == "en" }) }
        val phone = LANGS.firstOrNull { it.code == uiCode(this) }
        val sources = (chosen + listOfNotNull(phone)).distinctBy { it.code }.take(4)
        val tags = ArrayList<String>()
        for (l in sources) { setStatus("⏳ Готовлю распознавание: словарь «${l.name}»…"); if (downloadTess(this, l.tess)) tags.add(l.tess) }
        if (tags.isEmpty()) { setStatus("Не удалось скачать словари распознавания — проверьте интернет"); return null }
        val api = TessBaseAPI()
        if (!api.init(filesDir.absolutePath, tags.joinToString("+"))) { setStatus("Не удалось запустить распознавание текста"); return null }
        tess = api
        return api
    }

    /** Серый кадр с повышенным контрастом (для нечётких снимков), увеличенный в k раз. */
    private fun enhance(src: Bitmap, k: Float): Bitmap {
        val out = Bitmap.createBitmap((src.width * k).toInt(), (src.height * k).toInt(), Bitmap.Config.ARGB_8888)
        val c = 1.6f; val t = 128f * (1f - c)
        val cm = ColorMatrix().apply { setSaturation(0f) }
        cm.postConcat(ColorMatrix(floatArrayOf(c, 0f, 0f, 0f, t, 0f, c, 0f, 0f, t, 0f, 0f, c, 0f, t, 0f, 0f, 0f, 1f, 0f)))
        val p = Paint(Paint.FILTER_BITMAP_FLAG).apply { colorFilter = ColorMatrixColorFilter(cm) }
        Canvas(out).drawBitmap(src, null, Rect(0, 0, out.width, out.height), p)
        return out
    }

    /** Наклон строк текста (фото экрана редко снято ровно): ищем угол, при котором строки лучше всего ложатся в горизонтальные полосы. */
    private fun skewAngle(b: Bitmap): Float {
        val s = minOf(1f, 700f / maxOf(b.width, b.height))
        val sm = Bitmap.createScaledBitmap(b, maxOf(1, (b.width * s).toInt()), maxOf(1, (b.height * s).toInt()), true)
        val w = sm.width; val h = sm.height
        val px = IntArray(w * h); sm.getPixels(px, 0, w, 0, 0, w, h); sm.recycle()
        val g = IntArray(w * h) { (Color.red(px[it]) * 3 + Color.green(px[it]) * 6 + Color.blue(px[it])) / 10 }
        val r = 6
        val xs = ArrayList<Int>(); val ys = ArrayList<Int>()
        for (y in r until h - r step 2) for (x in r until w - r step 2) {
            val i = y * w + x
            val loc = (g[i - r] + g[i + r] + g[i - r * w] + g[i + r * w]) / 4
            if (g[i] < loc - 28) { xs.add(x); ys.add(y) }
        }
        if (xs.size < 200) return 0f
        var best = 0f; var bestScore = -1.0
        var a = -10f
        while (a <= 10.01f) {
            val rad = Math.toRadians(a.toDouble()); val sn = Math.sin(rad); val cs = Math.cos(rad)
            val bins = IntArray(h + w + 2); val off = w
            for (i in xs.indices) { val yy = (ys[i] * cs - xs[i] * sn).toInt() + off; if (yy in bins.indices) bins[yy]++ }
            var sc = 0.0; for (v in bins) sc += v.toDouble() * v
            if (sc > bestScore) { bestScore = sc; best = a }
            a += 0.5f
        }
        return best
    }

    /** Чёрно-белая картинка с порогом по местной яркости: блик или тень на части снимка не съедают текст. Увеличена в k раз. */
    private fun adaptive(src: Bitmap, k: Float, blur: Int = 0): Bitmap {
        val big = Bitmap.createScaledBitmap(src, (src.width * k).toInt(), (src.height * k).toInt(), true)
        val w = big.width; val h = big.height
        val px = IntArray(w * h); big.getPixels(px, 0, w, 0, 0, w, h)
        var g = ByteArray(w * h) { ((Color.red(px[it]) * 3 + Color.green(px[it]) * 6 + Color.blue(px[it])) / 10).toByte() }
        if (blur > 0) g = vblur(g, w, h, blur)               // гасит горизонтальные полосы муара от экрана
        val r = maxOf(12, (22 * k).toInt())
        val hb = ByteArray(w * h)
        for (y in 0 until h) {                                   // среднее по строке в окне
            var sum = 0; val row = y * w
            for (x in 0 until minOf(r, w)) sum += g[row + x].toInt() and 255
            for (x in 0 until w) {
                val add = x + r; val rem = x - r - 1
                if (add < w) sum += g[row + add].toInt() and 255
                if (rem >= 0) sum -= g[row + rem].toInt() and 255
                val cnt = minOf(w - 1, x + r) - maxOf(0, x - r) + 1
                hb[row + x] = (sum / cnt).toByte()
            }
        }
        val col = IntArray(w)                                    // среднее по столбцу
        for (y in 0 until minOf(r, h)) for (x in 0 until w) col[x] += hb[y * w + x].toInt() and 255
        for (y in 0 until h) {
            val add = y + r; val rem = y - r - 1
            if (add < h) for (x in 0 until w) col[x] += hb[add * w + x].toInt() and 255
            if (rem >= 0) for (x in 0 until w) col[x] -= hb[rem * w + x].toInt() and 255
            val cnt = minOf(h - 1, y + r) - maxOf(0, y - r) + 1
            for (x in 0 until w) {
                val i = y * w + x
                val mean = col[x] / cnt
                px[i] = if ((g[i].toInt() and 255) < mean * 0.9f - 3) Color.BLACK else Color.WHITE
            }
        }
        big.setPixels(px, 0, w, 0, 0, w, h)
        return big
    }

    private fun vblur(g: ByteArray, w: Int, h: Int, r: Int): ByteArray {
        val out = ByteArray(w * h); val col = IntArray(w)
        for (y in 0 until minOf(r, h)) for (x in 0 until w) col[x] += g[y * w + x].toInt() and 255
        for (y in 0 until h) {
            val add = y + r; val rem = y - r - 1
            if (add < h) for (x in 0 until w) col[x] += g[add * w + x].toInt() and 255
            if (rem >= 0) for (x in 0 until w) col[x] -= g[rem * w + x].toInt() and 255
            val cnt = minOf(h - 1, y + r) - maxOf(0, y - r) + 1
            for (x in 0 until w) out[y * w + x] = (col[x] / cnt).toByte()
        }
        return out
    }

    private fun process(b0: Bitmap) {
        val api = ensureTess() ?: return
        api.pageSegMode = TessBaseAPI.PageSegMode.PSM_AUTO
        setStatus("⏳ Выравниваю наклон снимка…")
        var b = b0
        val ang = try { skewAngle(b0) } catch (e: Throwable) { 0f }
        if (Math.abs(ang) >= 0.5f) {
            b = Bitmap.createBitmap(b0, 0, 0, b0.width, b0.height, Matrix().apply { postRotate(-ang) }, true)
            main.post { photoView.setData(b, emptyList(), false) }
        }
        setStatus("⏳ РАСПОЗНАЮ текст — проход 1 из 4…")
        var res = StOcr.ocrPass(api, b, 1f, b, 15f, 25f)
        val firstOk = StOcr.sane(res.filter { StOcr.looksReal(StOcr.cleanText(it.text), it.conf) })
        val hs = firstOk.map { it.rect.height() }.sorted()
        val med = if (hs.isEmpty()) 0 else hs[hs.size / 4]
        var k = if (med in 1..31) 34f / med else if (med == 0) 2f else 1f
        k = minOf(k.coerceIn(1f, 3.5f), 4200f / maxOf(b.width, b.height)).coerceAtLeast(1f)
        api.pageSegMode = TessBaseAPI.PageSegMode.PSM_SPARSE_TEXT          // ищет текст везде, не полагаясь на разметку страницы
        setStatus("⏳ РАСПОЗНАЮ текст — проход 2 из 4 (увеличиваю ×${"%.1f".format(k)}, контраст)…")
        val enh = enhance(b, k)
        try { res = StOcr.mergePasses(res, StOcr.ocrPass(api, enh, k, b, 15f, 25f)) } finally { enh.recycle() }
        setStatus("⏳ РАСПОЗНАЮ текст — проход 3 из 4 (убираю блики и тени)…")
        try {
            val bin = adaptive(b, k)
            try { res = StOcr.mergePasses(res, StOcr.ocrPass(api, bin, k, b, 15f, 25f)) } finally { bin.recycle() }
        } catch (e: Throwable) { /* не хватило памяти — обходимся меньшим числом проходов */ }
        setStatus("⏳ РАСПОЗНАЮ текст — проход 4 из 4 (гашу полосы муара от экрана)…")
        try {
            val bin = adaptive(b, k, maxOf(1, (1.5f * k).toInt()))
            try { res = StOcr.mergePasses(res, StOcr.ocrPass(api, bin, k, b, 15f, 25f)) } finally { bin.recycle() }
        } catch (e: Throwable) { }
        // чистим мусор: значки, обрывки, шум от муара, нелепые рамки
        val cleaned = ArrayList<OcrItem>()
        for (i in res) {
            val t = StOcr.cleanText(i.text)
            if (StOcr.looksReal(t, i.conf)) cleaned.add(OcrItem(i.rect, t, null, i.bg, i.fg, i.em, i.conf))
        }
        val clean = ArrayList(StOcr.sane(cleaned))
        StOcr.unifyEm(clean)
        if (clean.isEmpty()) {
            setStatus("Текст на фото не найден. Снимите ближе, ровнее и без бликов — или выберите язык текста в настройках ScreenTranslator.")
            return
        }
        val sortedClean = clean.sortedWith(compareBy({ it.rect.top / 10 }, { it.rect.left }))
        main.post { items = sortedClean; showTr = false; refresh() }
        setStatus("✓ Распознано строк: ${clean.size}. Нажмите на строку — исправить или скопировать. Затем «▶ Перевести».")
    }

    // ---- перевод одной строки: Google онлайн, запасной — встроенный офлайн-переводчик ----
    private fun translateOne(text: String): String? {
        try {
            val u = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=" + (if (dst == "he") "iw" else dst) +
                "&dt=t&q=" + URLEncoder.encode(text, "UTF-8")
            val c = URL(u).openConnection() as HttpURLConnection
            c.connectTimeout = 6000; c.readTimeout = 10000
            val arr = JSONArray(c.inputStream.bufferedReader().readText())
            val sb = StringBuilder(); val segs = arr.getJSONArray(0)
            for (i in 0 until segs.length()) sb.append(segs.getJSONArray(i).optString(0, ""))
            val detected = if (arr.length() > 2) arr.optString(2, "") else ""
            if (detected == dst || detected.startsWith("$dst-")) return null      // уже на языке перевода
            return sb.toString().trim().ifEmpty { null }
        } catch (e: Exception) { /* нет сети: встроенный переводчик */ }
        return try {
            val d = TranslateLanguage.fromLanguageTag(dst) ?: return null
            val tag = Tasks.await(LanguageIdentification.getClient().identifyLanguage(text), 5, TimeUnit.SECONDS)
            val s = TranslateLanguage.fromLanguageTag(tag) ?: return null
            if (s == d) return null
            val t = translatorFor(s, d)
            Tasks.await(t.downloadModelIfNeeded(DownloadConditions.Builder().build()), 90, TimeUnit.SECONDS)
            Tasks.await(t.translate(text), 20, TimeUnit.SECONDS)
        } catch (e: Exception) { null }
    }

    @Synchronized private fun translatorFor(s: String, d: String): Translator =
        kit.getOrPut("$s>$d") { Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(s).setTargetLanguage(d).build()) }

    override fun onDestroy() {
        exec.shutdownNow()
        try { tess?.recycle() } catch (_: Exception) {}
        kit.values.forEach { runCatching { it.close() } }
        super.onDestroy()
    }
}

/** Фото с распознанным текстом или переводом поверх: тот же рисовальщик, что и на экране (тот же шрифт, те же места и размеры). */
class PhotoView(ctx: Context) : View(ctx) {
    var bmp: Bitmap? = null
    private var items: List<OcrItem> = emptyList()
    private var showTr = false
    var onTap: (OcrItem) -> Unit = {}
    private var base = 1f; private var scale = 1f; private var tx = 0f; private var ty = 0f
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val fill = Paint()
    private val border = Paint().apply { style = Paint.Style.STROKE; strokeWidth = 2f; color = Color.argb(180, 43, 108, 255) }
    private val tp = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private var limits = IntArray(0)
    private var lx = 0f; private var ly = 0f; private var moved = false

    fun setData(b: Bitmap?, its: List<OcrItem>, tr: Boolean) {
        val first = bmp !== b
        bmp = b; items = its; showTr = tr; limits = IntArray(0)
        if (first) fit()
        invalidate()
    }

    private fun fit() {
        val b = bmp ?: return
        if (width == 0 || height == 0) return
        base = minOf(width / b.width.toFloat(), height / b.height.toFloat()); scale = base
        tx = (width - b.width * base) / 2; ty = (height - b.height * base) / 2
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { fit(); invalidate() }

    override fun onDraw(c: Canvas) {
        val b = bmp ?: return
        c.save(); c.translate(tx, ty); c.scale(scale, scale)
        c.drawBitmap(b, 0f, 0f, paint)
        if (items.isNotEmpty()) {
            if (limits.size != items.size) limits = ItemPainter.limits(items, b.width)
            ItemPainter.draw(c, items, showTr, limits, b.width, tp, fill, border)
        }
        c.restore()
    }

    private val sd = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            val ns = (scale * d.scaleFactor).coerceIn(base * 0.8f, base * 8f)
            val f = ns / scale
            tx = d.focusX - (d.focusX - tx) * f; ty = d.focusY - (d.focusY - ty) * f; scale = ns
            invalidate(); return true
        }
    })

    override fun onTouchEvent(e: MotionEvent): Boolean {
        sd.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { lx = e.x; ly = e.y; moved = false }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> { val k = if (e.actionMasked == MotionEvent.ACTION_POINTER_UP && e.actionIndex == 0) 1 else 0
                lx = e.getX(k); ly = e.getY(k); moved = true }
            MotionEvent.ACTION_MOVE -> if (!sd.isInProgress && e.pointerCount == 1) {
                val dx = e.x - lx; val dy = e.y - ly
                if (Math.abs(dx) + Math.abs(dy) > 8f) moved = true
                if (moved) { tx += dx; ty += dy; invalidate() }
                lx = e.x; ly = e.y
            }
            MotionEvent.ACTION_UP -> if (!moved) {
                val x = ((e.x - tx) / scale).toInt(); val y = ((e.y - ty) / scale).toInt()
                items.firstOrNull { it.rect.contains(x, y) }?.let { onTap(it) }
            }
        }
        return true
    }
}
