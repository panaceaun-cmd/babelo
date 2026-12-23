package com.babelo.app.tt

import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.*
import com.babelo.app.Pill
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Связь диктофона с экраном «Говорящего переводчика» (распознавание, перевод, озвучка). */
interface DictHost {
    fun check(langIdx: Int): String?                      // null — всё готово, иначе — что исправить
    fun asr(samples: FloatArray, langIdx: Int): Pair<String, String?>
    fun translate(text: String, from: Int, to: Int): String?
    fun speak(text: String, langIdx: Int)
    fun stopSpeak()
    fun foreground(on: Boolean)
    fun micGranted(): Boolean
    fun askMic()
}

/** Исправление текста после распознавания: локально (пробелы, заглавные, точка) и онлайн (LanguageTool: опечатки, грамматика, запятые). */
object TextFix {
    private val ltCode = mapOf("en" to "en-US", "de" to "de-DE", "pt" to "pt-PT", "ru" to "ru-RU", "uk" to "uk-UA", "pl" to "pl-PL",
        "ca" to "ca-ES", "zh" to "zh-CN", "ja" to "ja-JP", "el" to "el-GR", "ro" to "ro-RO", "sk" to "sk-SK", "sl" to "sl-SI", "da" to "da-DK")
    private val okCats = setOf("TYPOS", "GRAMMAR", "PUNCTUATION", "CASING", "TYPOGRAPHY", "COMPOUNDING")

    fun local(src: String, lang: String): String {
        var t = src.replace(Regex("\\s+"), " ").trim()
        if (t.isEmpty()) return ""
        if (lang == "zh" || lang == "ja") return if (Regex("[。！？.!?]$").containsMatchIn(t)) t else "$t。"
        t = t.replace(Regex("\\s+([,;:!?…])"), "$1")
        t = t.replace(Regex("([,;:!?])(?=[^\\s\\d\"')\\]»])"), "$1 ")
        t = Regex("(?<=[.!?…])\\s+(\\p{L})").replace(t) { " " + it.groupValues[1].uppercase() }
        t = t.substring(0, 1).uppercase() + t.substring(1)
        if (t.last() !in ".!?…»\")") t += "."
        return t
    }

    private fun lt(t: String, lang: String): String {
        val code = ltCode[lang] ?: lang
        val c = URL("https://api.languagetool.org/v2/check").openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 7000; c.readTimeout = 7000
        c.setRequestProperty("User-Agent", "Mozilla/5.0"); c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        c.outputStream.use { it.write(("text=" + java.net.URLEncoder.encode(t, "UTF-8") + "&language=" + code).toByteArray()) }
        if (c.responseCode != 200) return t
        val ms = JSONObject(c.inputStream.bufferedReader().readText()).getJSONArray("matches")
        val list = (0 until ms.length()).map { ms.getJSONObject(it) }.sortedByDescending { it.getInt("offset") }
        var out = t; var lim = t.length
        for (m in list) {
            val cat = m.optJSONObject("rule")?.optJSONObject("category")?.optString("id") ?: ""
            val reps = m.optJSONArray("replacements"); val o = m.getInt("offset"); val n = m.getInt("length")
            if (cat !in okCats || reps == null || reps.length() == 0 || o + n > lim) continue
            if (cat == "TYPOS" && o > 0 && t[o].isUpperCase()) continue          // имена и названия не «исправляем»
            out = out.substring(0, o) + reps.getJSONObject(0).getString("value") + out.substring(o + n); lim = o
        }
        return out
    }

    fun fix(t: String, lang: String, online: Boolean): String {
        var r = local(t, lang)
        if (online && r.isNotEmpty()) r = try { local(lt(r, lang), lang) } catch (e: Throwable) { r }
        return r
    }
}

/** Диктофон: речь → текст со знаками препинания. Пауза — ждёт следующую фразу; «Пауза» — текст остаётся, запись можно продолжить; «Стоп» — сохраняется. */
class Dictaphone(private val act: Activity, private val langs: List<Pair<String, String>>, private val host: DictHost, private val dstDef: Int, private val srcDef: Int,
                 private val preset: String? = null, private val title: String = "🎙 Диктофон", private val onSave: ((String) -> Unit)? = null,
                 private val extra: Pair<String, () -> Unit>? = null) {
    private val d = act.resources.displayMetrics.density
    private fun dp(v: Int) = (v * d).toInt()
    private val prefs = act.getSharedPreferences("tt", Context.MODE_PRIVATE)
    private lateinit var dlg: Dialog
    private lateinit var txt: EditText
    private lateinit var out: EditText
    private lateinit var status: TextView
    private lateinit var goBtn: Button
    private lateinit var spSrc: Spinner
    private lateinit var spDst: Spinner
    private lateinit var online: CheckBox

    @Volatile private var live = false
    @Volatile private var running = false
    @Volatile private var gen = 0
    @Volatile private var working = 0
    private val q = LinkedBlockingQueue<Pair<FloatArray, Int>>()
    private var savedId: String? = null

    private fun ui(f: () -> Unit) = act.runOnUiThread { if (dlg.isShowing) f() }
    private fun say(s: String) = ui { status.text = s }

    private fun lbl(t: String, sz: Float = 14f, col: Int = TtTheme.text) = TextView(act).apply { text = t; textSize = sz; setTextColor(col) }
    private fun pill(t: String, idx: Int, f: () -> Unit) = Button(act).apply {
        text = t; isAllCaps = false; textSize = 13f; Pill.style(this, idx); minHeight = dp(40); minimumHeight = dp(40); setPadding(dp(12), 0, dp(12), 0)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) }
        setOnClickListener { f() }
    }
    private fun row() = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private fun spinner(sel: Int) = Spinner(act).apply {
        adapter = object : ArrayAdapter<String>(act, android.R.layout.simple_spinner_dropdown_item, langs.map { it.first }) {
            override fun getView(p: Int, cv: View?, parent: ViewGroup): View = super.getView(p, cv, parent).also { (it as? TextView)?.setTextColor(TtTheme.text) }
        }
        setSelection(sel.coerceIn(0, langs.size - 1))
    }
    private fun code(i: Int) = langs[i.coerceIn(0, langs.size - 1)].second.substringBefore('-')

    fun show() {
        dlg = Dialog(act, android.R.style.Theme_DeviceDefault_NoActionBar)
        val root = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL; background = TtTheme.screen(); fitsSystemWindows = true; setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        val head = row()
        head.addView(lbl(title, 20f).apply { typeface = android.graphics.Typeface.DEFAULT_BOLD; layoutParams = LinearLayout.LayoutParams(0, -2, 1f) })
        head.addView(pill("✕ Закрыть", Pill.NAVY) { dlg.dismiss() })
        root.addView(head)
        val l1 = row(); l1.addView(lbl("Язык диктовки: ")); spSrc = spinner(srcDef); l1.addView(spSrc, LinearLayout.LayoutParams(0, -2, 1f)); root.addView(l1)
        online = CheckBox(act).apply { text = "Исправлять ошибки и знаки препинания (онлайн)"; setTextColor(TtTheme.text); isChecked = prefs.getBoolean("dict_online", true)
            setOnCheckedChangeListener { _, c -> prefs.edit().putBoolean("dict_online", c).apply() } }
        root.addView(online)
        status = lbl("Нажмите «Запись» и диктуйте. Пауза в речи — диктофон ждёт следующую фразу.", 13f, TtTheme.light)
        root.addView(status)
        val ctl = row()
        goBtn = pill("● Запись", 4) { toggle() }
        ctl.addView(goBtn); ctl.addView(pill("■ Стоп", 5) { stop() }); ctl.addView(pill("📚 Записи", 3) { library() }); ctl.addView(pill("🆕 Новая", 2) { newNote() })
        root.addView(HorizontalScrollView(act).apply { addView(ctl); isHorizontalScrollBarEnabled = false })
        txt = EditText(act).apply {
            textSize = 17f; setTextColor(TtTheme.text); setHintTextColor(TtTheme.sub); hint = "Здесь появится продиктованный текст. Его можно править вручную."
            gravity = Gravity.TOP; minLines = 5
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            background = android.graphics.drawable.GradientDrawable().apply { setColor(TtTheme.card); cornerRadius = dp(14).toFloat(); setStroke(dp(2), TtTheme.deep) }
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        if (preset != null) txt.setText(preset)
        root.addView(txt, LinearLayout.LayoutParams(-1, 0, 1.3f).apply { topMargin = dp(6) })
        val a1 = row()
        a1.addView(pill("⧉ Копировать", 1) { copy(txt.text.toString()) }); a1.addView(pill("➕ Дописать", 0) { more() })
        a1.addView(pill("🔊 Озвучить", 3) { val t = txt.text.toString().trim(); if (t.isNotEmpty()) host.speak(t, spSrc.selectedItemPosition) })
        a1.addView(pill("💾 .txt", 5) { saveFile() })
        extra?.let { ex -> a1.addView(pill(ex.first, 0) { ex.second() }) }
        root.addView(HorizontalScrollView(act).apply { addView(a1); isHorizontalScrollBarEnabled = false })
        val a2 = row()
        a2.addView(lbl("Отправить: ", 13f, TtTheme.sub))
        a2.addView(pill("📤 Мессенджер…", 1) { share() }); a2.addView(pill("✉ E-mail", 2) { mail() })
        root.addView(HorizontalScrollView(act).apply { addView(a2); isHorizontalScrollBarEnabled = false })
        val t1 = row(); t1.addView(lbl("Перевести на: ")); spDst = spinner(dstDef); t1.addView(spDst, LinearLayout.LayoutParams(0, -2, 1f)); root.addView(t1)
        val t2 = row()
        t2.addView(pill("🌐 Перевести", 1) { translate() }); t2.addView(pill("🔊 Озвучить перевод", 3) { val t = out.text.toString().trim(); if (t.isNotEmpty()) host.speak(t, spDst.selectedItemPosition) })
        t2.addView(pill("⧉", 5) { copy(out.text.toString()) })
        root.addView(HorizontalScrollView(act).apply { addView(t2); isHorizontalScrollBarEnabled = false })
        out = EditText(act).apply {
            textSize = 17f; setTextColor(TtTheme.text); gravity = Gravity.TOP; minLines = 3; hint = "Здесь появится перевод (его тоже можно править)"; setHintTextColor(TtTheme.sub)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            background = android.graphics.drawable.GradientDrawable().apply { setColor(TtTheme.card); cornerRadius = dp(14).toFloat(); setStroke(dp(2), TtTheme.deep) }
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        root.addView(out, LinearLayout.LayoutParams(-1, 0, 0.8f).apply { topMargin = dp(6) })
        // Режим правки: когда открыта клавиатура, остальные строки прячутся и редактируемое поле занимает всё свободное место — строку, которую правишь, видно
        val editHide = ArrayList<View>()
        for (i in 0 until root.childCount) { val v = root.getChildAt(i); if (v !== head && v !== txt && v !== out) editHide.add(v) }
        val doneBtn = pill("✔ Готово", 1) { exitEdit() }.apply { visibility = View.GONE }
        head.addView(doneBtn, 1)
        txt.setOnFocusChangeListener { _, h -> if (h) enterEdit(txt) }
        out.setOnFocusChangeListener { _, h -> if (h) enterEdit(out) }
        root.viewTreeObserver.addOnGlobalLayoutListener {
            if (editing != null && System.currentTimeMillis() - editT0 > 900) {
                val vis = root.rootWindowInsets?.isVisible(android.view.WindowInsets.Type.ime()) ?: true
                if (!vis) exitEdit()                                   // клавиатуру закрыли кнопкой «назад» — возвращаем обычный вид
            }
        }
        editFns = Triple(editHide, doneBtn, root)
        dlg.setContentView(root)
        dlg.window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        dlg.setOnDismissListener { running = false; live = false; gen++; host.stopSpeak(); saveItem(); host.foreground(false) }
        dlg.show()
    }

    private var editing: EditText? = null
    private var editT0 = 0L
    private var editFns: Triple<ArrayList<View>, View, ViewGroup>? = null
    private fun enterEdit(f: EditText) {
        val (hide, done, _) = editFns ?: return
        if (editing === f) return
        editing = f; editT0 = System.currentTimeMillis()
        hide.forEach { it.visibility = View.GONE }
        (if (f === txt) out else txt).visibility = View.GONE
        f.layoutParams = LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(6) }
        done.visibility = View.VISIBLE
        f.requestLayout()
    }
    private fun exitEdit() {
        val (hide, done, _) = editFns ?: return
        if (editing == null) return
        editing = null
        hide.forEach { it.visibility = View.VISIBLE }
        txt.visibility = View.VISIBLE; out.visibility = View.VISIBLE
        txt.layoutParams = LinearLayout.LayoutParams(-1, 0, 1.3f).apply { topMargin = dp(6) }
        out.layoutParams = LinearLayout.LayoutParams(-1, 0, 0.8f).apply { topMargin = dp(6) }
        done.visibility = View.GONE
        runCatching { (act.getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(txt.windowToken, 0) }
        txt.clearFocus(); out.clearFocus()
    }

    // ---------------------------------------------------------------- запись
    private fun toggle() {
        if (running) { running = false; goBtn.text = "● Продолжить"; say("Пауза. «Продолжить» — текст допишется дальше, «Стоп» — сохранить.") }
        else begin()
    }

    private fun more() { if (!running) { txt.setSelection(txt.text.length); begin() } }

    private fun begin() {
        if (!host.micGranted()) { host.askMic(); say("Разрешите доступ к микрофону и нажмите «Запись» ещё раз."); return }
        val err = host.check(spSrc.selectedItemPosition)
        if (err != null) { say(err); return }
        running = true; goBtn.text = "⏸ Пауза"; say("Слушаю… диктуйте. Паузу в речи диктофон переждёт.")
        if (!live) {
            live = true; val g = ++gen
            host.foreground(true)
            thread { process(g) }
        }
        val g = gen
        thread { capture(g) }
    }

    private fun stop() {
        val was = running
        running = false; goBtn.text = "● Запись"
        say(if (was || q.size > 0 || working > 0) "Дописываю последнее и сохраняю…" else "Остановлено.")
        thread {
            var n = 0
            while ((q.size > 0 || working > 0) && n++ < 900) Thread.sleep(200)
            ui { saveItem(); say("Готово: текст сохранён. Его можно копировать, дописать, перевести, озвучить или отправить.") }
            live = false; gen++; host.foreground(false)
        }
    }

    private fun push(parts: List<FloatArray>, langIdx: Int) {
        var total = 0; for (p in parts) total += p.size
        if (total < 8000) return
        val all = FloatArray(total); var o = 0
        for (p in parts) { System.arraycopy(p, 0, all, o, p.size); o += p.size }
        var peak = 0f; for (v in all) { val a = Math.abs(v); if (a > peak) peak = a }
        if (peak < 0.01f) return
        val gain = minOf(8f, 0.8f / peak); if (gain > 1.2f) for (i in all.indices) all[i] = all[i] * gain
        q.offer(Pair(all, langIdx))
    }

    private fun capture(g: Int) {
        val sr = 16000; var ar: AudioRecord? = null
        try {
            val minBuf = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, sr * 2))
            ar = rec; rec.startRecording()
            val chunk = ShortArray(sr / 10)
            val pre = ArrayDeque<FloatArray>(); val seg = ArrayList<FloatArray>()
            var inSeg = false; var silent = 0; var segMs = 0; var noise = 0.008
            val li = spSrc.selectedItemPosition
            while (running && g == gen) {
                val r = rec.read(chunk, 0, chunk.size); if (r <= 0) continue
                val ms = r * 1000 / sr
                val f = FloatArray(r); var sum = 0.0
                for (i in 0 until r) { val v = chunk[i] / 32768f; f[i] = v; sum += (v * v).toDouble() }
                val rms = Math.sqrt(sum / r); val speech = rms > maxOf(0.012, noise * 3.0)
                if (!inSeg) {
                    noise = noise * 0.95 + rms * 0.05
                    if (speech) { inSeg = true; seg.clear(); seg.addAll(pre); pre.clear(); seg.add(f); silent = 0; segMs = ms * seg.size }
                    else { pre.addLast(f); if (pre.size > 3) pre.removeFirst() }
                } else {
                    seg.add(f); segMs += ms
                    if (speech) silent = 0 else silent += ms
                    if (silent >= 1200 || segMs >= 25000) { push(ArrayList(seg), li); inSeg = false; silent = 0 }   // пауза в речи — фраза готова
                }
            }
            if (inSeg) push(seg, li)                                    // пауза/стоп: недосказанное не теряется
        } catch (e: Throwable) {
            say("Ошибка записи звука: ${e.message}"); running = false; ui { goBtn.text = "● Запись" }
        } finally {
            try { ar?.stop() } catch (e: Throwable) { }
            try { ar?.release() } catch (e: Throwable) { }
        }
    }

    private fun process(g: Int) {
        while (live && g == gen) {
            val item = q.poll(300, TimeUnit.MILLISECONDS) ?: continue
            working = 1
            try {
                val (t, e) = host.asr(item.first, item.second)
                if (e != null) { say("Ошибка распознавания: $e"); continue }
                val clean = t.replace(Regex("\\[[^\\]]*\\]|\\([^)]*\\)|[♪♫]"), " ").trim()
                if (clean.length < 2) continue
                val fixed = TextFix.fix(clean, code(item.second), online.isChecked)
                ui { addText(fixed) }
            } finally { working = 0 }
        }
    }

    private fun addText(t: String) {
        val cur = txt.text.toString()
        val sep = if (cur.isEmpty() || cur.endsWith("\n") || cur.endsWith(" ")) "" else " "
        txt.append(sep + t)
        txt.setSelection(txt.text.length)
    }

    // ---------------------------------------------------------------- использование текста
    private fun newNote() { if (running) stop(); txt.setText(""); out.setText(""); savedId = null; say("Новая запись. Нажмите «Запись».") }

    private fun copy(s: String) {
        if (s.isBlank()) return
        (act.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("t", s))
        Toast.makeText(act, "Скопировано", Toast.LENGTH_SHORT).show()
    }

    private fun load(): MutableList<JSONObject> { val a = JSONArray(prefs.getString("dict_h", "[]")); return MutableList(a.length()) { a.getJSONObject(it) } }

    private fun saveItem() {
        val t = txt.text.toString().trim(); if (t.isEmpty()) return
        if (onSave != null) { onSave.invoke(t); return }                // режим «текст лекции»
        val h = load()
        val ex = h.indexOfFirst { it.optString("id") == savedId }
        if (savedId != null && ex >= 0) h[ex].put("text", t).put("lang", langs[spSrc.selectedItemPosition].first)
        else { savedId = UUID.randomUUID().toString(); h.add(0, JSONObject().put("id", savedId).put("text", t).put("lang", langs[spSrc.selectedItemPosition].first)
            .put("time", SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(Date()))) }
        prefs.edit().putString("dict_h", JSONArray(h.take(100)).toString()).apply()
    }

    private fun library() {
        val h = load()
        if (h.isEmpty()) { say("Сохранённых записей пока нет."); return }
        XD(act).setTitle("Записи диктофона").setItems(h.map { it.getString("time") + "\n" + it.getString("text").take(80) }.toTypedArray()) { _, i ->
            txt.setText(h[i].getString("text")); savedId = h[i].optString("id")
            val li = langs.indexOfFirst { it.first == h[i].optString("lang") }; if (li >= 0) spSrc.setSelection(li)
        }.show()
    }

    private fun translate() {
        val t = txt.text.toString().trim(); if (t.isEmpty()) { say("Нет текста для перевода."); return }
        val a = spSrc.selectedItemPosition; val b = spDst.selectedItemPosition
        if (a == b) { out.setText(t); return }
        say("Перевожу…")
        thread {
            val r = try { host.translate(t, a, b) } catch (e: Throwable) { null }
            ui { if (r.isNullOrBlank()) say("Не удалось перевести (нет сети или модели).") else { out.setText(r); say("Перевод готов.") } }
        }
    }

    private fun share() {
        val t = txt.text.toString().trim(); if (t.isEmpty()) return
        act.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, t), "Отправить через…"))
    }

    private fun mail() {
        val t = txt.text.toString().trim(); if (t.isEmpty()) return
        val i = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:")).putExtra(Intent.EXTRA_SUBJECT, "Диктовка " + SimpleDateFormat("dd.MM.yyyy", Locale.getDefault()).format(Date()))
            .putExtra(Intent.EXTRA_TEXT, t)
        try { act.startActivity(i) } catch (e: Exception) { say("Не найдено почтовое приложение.") }
    }

    private fun saveFile() {
        val t = txt.text.toString().trim(); if (t.isEmpty()) return
        val name = "Диктовка_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".txt"
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val v = ContentValues().apply { put(MediaStore.Downloads.DISPLAY_NAME, name); put(MediaStore.Downloads.MIME_TYPE, "text/plain"); put(MediaStore.Downloads.RELATIVE_PATH, "Download/") }
                val u = act.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v)!!
                act.contentResolver.openOutputStream(u)!!.use { it.write(t.toByteArray()) }
                say("Сохранено в папку «Загрузки»: $name")
            } else {
                val f = java.io.File(act.getExternalFilesDir(null), name); f.writeText(t); say("Сохранено: ${f.absolutePath}")
            }
        } catch (e: Exception) { say("Не удалось сохранить: ${e.message}") }
    }
}
