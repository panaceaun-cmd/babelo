package com.babelo.app.sv

import com.babelo.app.R

import android.content.Context
import android.graphics.Point
import android.view.WindowManager
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import android.content.res.Configuration
import java.util.Locale

data class Lang(val code: String, val name: String, val tess: String, val tag: String)

val LANGS = listOf(
    Lang("af", "Afrikaans", "afr", "af"),
    Lang("ar", "العربية", "ara", "ar"),
    Lang("be", "Беларуская", "bel", "be"),
    Lang("bg", "Български", "bul", "bg"),
    Lang("bn", "বাংলা", "ben", "bn"),
    Lang("ca", "Català", "cat", "ca"),
    Lang("cs", "Čeština", "ces", "cs"),
    Lang("cy", "Cymraeg", "cym", "cy"),
    Lang("da", "Dansk", "dan", "da"),
    Lang("de", "Deutsch", "deu", "de"),
    Lang("el", "Ελληνικά", "ell", "el"),
    Lang("en", "English", "eng", "en"),
    Lang("eo", "Esperanto", "epo", "eo"),
    Lang("es", "Español", "spa", "es"),
    Lang("et", "Eesti", "est", "et"),
    Lang("fa", "فارسی", "fas", "fa"),
    Lang("fi", "Suomi", "fin", "fi"),
    Lang("fr", "Français", "fra", "fr"),
    Lang("ga", "Gaeilge", "gle", "ga"),
    Lang("gl", "Galego", "glg", "gl"),
    Lang("gu", "ગુજરાતી", "guj", "gu"),
    Lang("he", "עברית", "heb", "he"),
    Lang("hi", "हिन्दी", "hin", "hi"),
    Lang("hr", "Hrvatski", "hrv", "hr"),
    Lang("ht", "Kreyòl ayisyen", "hat", "ht"),
    Lang("hu", "Magyar", "hun", "hu"),
    Lang("id", "Bahasa Indonesia", "ind", "id"),
    Lang("is", "Íslenska", "isl", "is"),
    Lang("it", "Italiano", "ita", "it"),
    Lang("ja", "日本語", "jpn", "ja"),
    Lang("ka", "ქართული", "kat", "ka"),
    Lang("kn", "ಕನ್ನಡ", "kan", "kn"),
    Lang("ko", "한국어", "kor", "ko"),
    Lang("lt", "Lietuvių", "lit", "lt"),
    Lang("lv", "Latviešu", "lav", "lv"),
    Lang("mk", "Македонски", "mkd", "mk"),
    Lang("mr", "मराठी", "mar", "mr"),
    Lang("ms", "Bahasa Melayu", "msa", "ms"),
    Lang("mt", "Malti", "mlt", "mt"),
    Lang("nl", "Nederlands", "nld", "nl"),
    Lang("no", "Norsk", "nor", "nb"),
    Lang("pl", "Polski", "pol", "pl"),
    Lang("pt", "Português", "por", "pt"),
    Lang("ro", "Română", "ron", "ro"),
    Lang("ru", "Русский", "rus", "ru"),
    Lang("sk", "Slovenčina", "slk", "sk"),
    Lang("sl", "Slovenščina", "slv", "sl"),
    Lang("sq", "Shqip", "sqi", "sq"),
    Lang("sv", "Svenska", "swe", "sv"),
    Lang("sw", "Kiswahili", "swa", "sw"),
    Lang("ta", "தமிழ்", "tam", "ta"),
    Lang("te", "తెలుగు", "tel", "te"),
    Lang("th", "ไทย", "tha", "th"),
    Lang("tl", "Tagalog", "fil", "fil"),
    Lang("tr", "Türkçe", "tur", "tr"),
    Lang("uk", "Українська", "ukr", "uk"),
    Lang("ur", "اردو", "urd", "ur"),
    Lang("vi", "Tiếng Việt", "vie", "vi"),
    Lang("zh", "中文 (简体)", "chi_sim", "zh-CN")
)

/** Язык меню: выбранный в приложении или язык телефона (если нет перевода - английский). */
fun uiCode(ctx: Context): String {
    val saved = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE).getString("ui", "") ?: ""
    if (saved.isNotEmpty()) return saved
    val sys = Locale.getDefault().language.let { if (it == "iw") "he" else if (it == "in") "id" else if (it == "nb" || it == "nn") "no" else it }
    return if (LANGS.any { it.code == sys }) sys else "en"
}

fun wrapUi(base: Context): Context {
    val code = uiCode(base)
    val loc = when (code) { "zh" -> Locale.SIMPLIFIED_CHINESE; "no" -> Locale("nb"); else -> Locale(code) }
    Locale.setDefault(loc)
    val cfg = Configuration(base.resources.configuration)
    cfg.setLocale(loc)
    return base.createConfigurationContext(cfg)
}

/** Реальный размер экрана в пикселях (вместе со строками состояния и навигации). */
fun realSize(ctx: Context): Pair<Int, Int> {
    val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    val b = wm.currentWindowMetrics.bounds
    return Pair(b.width(), b.height())
}

/** Скачивает словарь Tesseract, если его ещё нет. */
fun downloadTess(ctx: Context, tessCode: String): Boolean {
    val dir = File(ctx.filesDir, "tessdata"); dir.mkdirs()
    val f = File(dir, "$tessCode.traineddata")
    if (f.exists() && f.length() > 100_000) return true
    return try {
        val tmp = File(dir, "$tessCode.tmp")
        // сначала собственная копия (release models-v1), потом оригинал — работает, даже если оригинал исчезнет
        val urls = listOf("https://github.com/panaceaun-cmd/babelo-windows/releases/download/models-v1/tesseract-ocr__tessdata_fast__$tessCode.traineddata",
            "https://github.com/tesseract-ocr/tessdata_fast/raw/main/$tessCode.traineddata")
        var ok = false
        for (u in urls) {
            try {
                val c = URL(u).openConnection() as HttpURLConnection
                c.connectTimeout = 20000; c.readTimeout = 60000; c.instanceFollowRedirects = true
                if (c.responseCode != 200) { c.disconnect(); continue }
                c.inputStream.use { i -> tmp.outputStream().use { o -> i.copyTo(o) } }
                if (tmp.length() > 100_000) { ok = true; break }
            } catch (e: Exception) { /* следующий источник */ }
        }
        ok && tmp.renameTo(f) && f.length() > 100_000
    } catch (e: Exception) { false }
}

/** Журнал распознанных и переведённых фраз (хранится, пока работает приложение). */
object LogStore {
    val items = java.util.concurrent.CopyOnWriteArrayList<String>()
    fun add(s: String) { items.add(s); while (items.size > 100) items.removeAt(0) }
}
