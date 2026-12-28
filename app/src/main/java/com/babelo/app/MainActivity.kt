package com.babelo.app

import android.app.Activity
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.*
import kotlinx.coroutines.runBlocking

/** Главный экран в стиле программы для Windows: баннер, 4 направления, разрешения 1-2-3, страница ⚙ Настройки, авто-загрузка моделей. */
class MainActivity : Activity() {
    private lateinit var p: SharedPreferences
    private lateinit var th: Theme.Colors
    companion object {
        @Volatile var wantPage: String? = null
        /** Full Video Translation page of the app (Back / Settings / Start / Stop and all settings). */
        fun openVt(c: android.content.Context) {
            wantPage = "vt"
            c.startActivity(Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
    private var page = "home"
    private var info: TextView? = null
    private var probe: TextToSpeech? = null
    private var sysVoices: List<Voice> = emptyList()
    private var voiceIds: List<String> = emptyList()
    private var voiceSp: Spinner? = null
    private var statusTv: TextView? = null
    private var barPb: ProgressBar? = null
    private var dlText = ""
    private var dlPct = 0
    private var dlBusy = false
    private var dlAgain = false
    private var flowIdx = -1
    private var firstResume = true

    private val langs = linkedMapOf("Авто" to null, "English" to "en", "Русский" to "ru", "Español" to "es",
        "Deutsch" to "de", "Français" to "fr", "中文" to "zh", "日本語" to "ja", "العربية" to "ar", "हिन्दी" to "hi",
        "Português" to "pt", "Türkçe" to "tr", "Українська" to "uk", "Italiano" to "it", "Polski" to "pl",
        "Nederlands" to "nl", "Čeština" to "cs", "Svenska" to "sv", "Dansk" to "da", "Suomi" to "fi",
        "Ελληνικά" to "el", "עברית" to "he", "Magyar" to "hu", "Bahasa Indonesia" to "id", "한국어" to "ko",
        "Română" to "ro", "Български" to "bg", "Tiếng Việt" to "vi", "ไทย" to "th", "Slovenčina" to "sk",
        "Hrvatski" to "hr", "Català" to "ca", "Lietuvių" to "lt", "Latviešu" to "lv", "Slovenščina" to "sl",
        "Eesti" to "et", "فارسی" to "fa", "বাংলা" to "bn", "اردو" to "ur")
    private val whisperLabels = linkedMapOf("tiny — самая быстрая, грубее" to "tiny", "base — быстрая" to "base",
        "small — точнее, но медленнее" to "small",
        "large-v3-turbo — максимум точности (≈1 ГБ, нужен мощный телефон и Wi‑Fi)" to "turbo")

    // ---------- оформление ----------
    private fun dp(x: Int) = (x * resources.displayMetrics.density).toInt()
    private fun rounded(color: Int, r: Int, stroke: Int = 0) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(r).toFloat(); if (stroke != 0) setStroke(dp(1), stroke)
    }
    private fun lp(top: Int = 0) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) }
    private fun txt(t: String, size: Float = 14f, color: Int = th.fg, bold: Boolean = false, top: Int = 8) = TextView(this).apply {
        text = t; textSize = size; setTextColor(color); if (bold) typeface = Typeface.DEFAULT_BOLD; layoutParams = lp(top)
    }
    private fun card(parent: LinearLayout, title: String?): LinearLayout {
        val l = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(12), dp(14), dp(14))
            background = rounded(th.panel, 16, th.field); layoutParams = lp(12)
        }
        if (title != null) l.addView(txt(title, 17f, th.accent, true, 0))
        parent.addView(l); return l
    }
    private var btnN = 0
    private fun btn(t: String, style: Int = -1, a: () -> Unit) = Button(this).apply {
        text = t; setOnClickListener { a() }
        Pill.style(this, if (style >= 0) style else btnN++ % 5)
        layoutParams = lp(10)
    }
    private fun themedAdapter(items: List<String>) = object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, items) {
        init { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        override fun getView(pos: Int, cv: View?, parent: ViewGroup): View = (super.getView(pos, cv, parent) as TextView).also {
            it.setTextColor(th.fg); it.setPadding(dp(12), dp(10), dp(12), dp(10)) }
        override fun getDropDownView(pos: Int, cv: View?, parent: ViewGroup): View = (super.getDropDownView(pos, cv, parent) as TextView).also {
            it.setTextColor(th.fg); it.setBackgroundColor(th.panel); it.setPadding(dp(14), dp(12), dp(14), dp(12)) }
    }
    private fun spinnerOf(items: List<String>, sel: Int) = Spinner(this).apply {
        adapter = themedAdapter(items); background = rounded(th.field, 10); layoutParams = lp(4)
        setSelection(sel.coerceAtLeast(0))
    }
    private fun Spinner.onPick(f: (Int) -> Unit) {
        onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(a: AdapterView<*>?, v: View?, pos: Int, id: Long) = f(pos)
            override fun onNothingSelected(a: AdapterView<*>?) {}
        }
    }
    private fun slider(parent: LinearLayout, label: String, min: Int, max: Int, key: String, def: Int, fmt: (Int) -> String) {
        val cur = p.getInt(key, def)
        val t = txt(label + ": " + fmt(cur), 14f, th.fg, false, 12)
        val sb = SeekBar(this).apply {
            this.max = max - min; progress = cur - min
            progressTintList = ColorStateList.valueOf(th.accent); thumbTintList = ColorStateList.valueOf(th.accent)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, v: Int, u: Boolean) {
                    val x = v + min; t.text = label + ": " + fmt(x); p.edit().putInt(key, x).apply()
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }
        parent.addView(t); parent.addView(sb)
    }
    private fun sw(parent: LinearLayout, text: String, key: String, def: Boolean, extra: ((Boolean) -> Unit)? = null) {
        parent.addView(Switch(this).apply {
            this.text = text; setTextColor(th.fg); isChecked = p.getBoolean(key, def); layoutParams = lp(10)
            setOnCheckedChangeListener { _, c -> p.edit().putBoolean(key, c).apply(); extra?.invoke(c) }
        })
    }

    // ---------- каркас ----------
    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        try { create() } catch (e: Throwable) { ErrorScreen.show(this, "MainActivity", e) }
    }

    /** При первой установке предлагает добавить значок Super Translation Panacea на рабочий стол (система покажет окно «Добавить»). */
    private fun offerDesktopShortcut() {
        try {
            if (p.getBoolean("pin_asked", false)) return
            p.edit().putBoolean("pin_asked", true).apply()
            val sm = getSystemService(android.content.pm.ShortcutManager::class.java) ?: return
            if (!sm.isRequestPinShortcutSupported) return
            if (sm.pinnedShortcuts.any { it.id == "stp_home" }) return
            val si = android.content.pm.ShortcutInfo.Builder(this, "stp_home")
                .setShortLabel("Super Translation Panacea").setLongLabel("Super Translation Panacea")
                .setIcon(android.graphics.drawable.Icon.createWithResource(this, R.mipmap.ic_launcher))
                .setIntent(Intent(this, MainActivity::class.java).setAction(Intent.ACTION_MAIN)).build()
            sm.requestPinShortcut(si, null)
        } catch (_: Throwable) { }
    }

    private fun create() {
        if (intent.getBooleanExtra("consent", false)) { askConsent(); return }
        requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO, android.Manifest.permission.POST_NOTIFICATIONS), 2)
        p = Cfg.p(this)
        p.edit().putBoolean("closed", false).apply()                    // opening Super Translation Panacea wakes everything up again
        if (p.getBoolean("bubble", true)) FloatingButton.show(this)
        val hwNew = Hardware.firstRun(this)
        if (hwNew) dlText = "Проверил телефон: " + Hardware.text(Hardware.check(this)).replace("\n", "; ")
        render()
        window.decorView.postDelayed({ offerDesktopShortcut() }, 2500)
        try { startupRest() } catch (e: Throwable) { Cfg.p(this).edit().putString("last_crash", "startupRest: $e").apply() }
    }

    private fun startupRest() {
        probe = TextToSpeech(this) { st ->
            if (st == TextToSpeech.SUCCESS) {
                sysVoices = runCatching { probe?.voices?.filter { !it.features.contains("notInstalled") }?.sortedBy { it.name } }.getOrNull() ?: emptyList()
                runOnUiThread { fillVoices() }
            }
        }
        Thread { ModelStore.loadCatalog(applicationContext); runOnUiThread { if (page == "vt") fillVoices() } }.start()   // каталог голосов на все языки
        if (ModelStore.missing(this, Cfg.targetLang(this)).isNotEmpty()) autoDownload()      // первый запуск: модели сразу
    }

    private fun go(pg: String) { page = pg; render() }

    private fun render() {
        th = Theme.colors(this)
        window.statusBarColor = th.bg; window.navigationBarColor = th.bg
        info = null; voiceSp = null; statusTv = null; barPb = null; btnN = 0
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(8), dp(14), dp(16))
            setOnApplyWindowInsetsListener { v, ins ->                                 // ровно под строкой состояния — баннер поднят выше
                v.setPadding(dp(14), (ins.displayCutout?.safeInsetTop ?: 0) + dp(2), dp(14), maxOf(dp(12), ins.systemWindowInsetBottom)); ins }
        }
        header(root)
        when (page) { "vt" -> buildVt(root); "settings" -> buildSettings(root); else -> buildHome(root) }
        setContentView(ScrollView(this).apply { setBackgroundColor(th.bg); isFillViewport = true; addView(root, ViewGroup.LayoutParams(-1, -2)) })
        goFullScreen()                                                            // только после setContentView: до него у окна ещё нет DecorView (сбой на Android 17)
        root.requestApplyInsets()
        if (page == "vt") fillVoices()
        showDl()
    }

    /** На весь экран: строка состояния скрыта (свайп сверху показывает её на миг), баннер у самого верха. */
    private fun goFullScreen() {
        try {
            if (Build.VERSION.SDK_INT >= 28) window.attributes = window.attributes.apply { layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES }
            if (Build.VERSION.SDK_INT >= 30) {
                window.setDecorFitsSystemWindows(false)
                window.insetsController?.let { it.hide(android.view.WindowInsets.Type.statusBars()); it.systemBarsBehavior = android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE }
            }
        } catch (e: Throwable) { Cfg.p(this).edit().putString("last_crash", "goFullScreen: $e").apply() }   // полный экран — украшение, из-за него программа закрываться не должна
    }

    private fun header(root: LinearLayout) {
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(ImageView(this@MainActivity).apply { setImageResource(if (page == "vt") R.drawable.vt_banner else R.drawable.babelo_banner); adjustViewBounds = true; scaleType = ImageView.ScaleType.FIT_CENTER },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(TextView(this@MainActivity).apply {                    // ✕ top right: minimise the app
                text = "✕"; textSize = 28f; setTextColor(th.fg); setPadding(dp(14), dp(4), dp(4), dp(4))
                setOnClickListener { moveTaskToBack(true) }
            })
        })
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; layoutParams = lp(6) }
        fun small(t: String, style: Int, a: () -> Unit) = Button(this).apply {
            text = t; Pill.style(this, style); minHeight = dp(42); textSize = 14f; setOnClickListener { a() }
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(6) }
        }
        if (page != "home") bar.addView(small("◀ Назад", 5) { go("home") })
        if (page != "settings") bar.addView(small("⚙ Настройки", 3) { go("settings") })
        root.addView(bar)
        if (page == "vt") {                                            // сразу под «Назад»: начать / остановить перевод
            val ctl = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; layoutParams = lp(6) }
            ctl.addView(small("▶ Начать перевод", 1) {
                if (!Settings.canDrawOverlays(this@MainActivity)) Toast.makeText(this@MainActivity, "Сначала разрешите «Поверх окон» на главной странице", Toast.LENGTH_LONG).show()
                val own = Toggle.needsOwnPlayer(this@MainActivity); if (own && !AutoLink.fresh()) moveTaskToBack(true)   // back to the video app: the link is taken from it
                Toggle.begin(this@MainActivity); if (!own) moveTaskToBack(true)   // свернуть приложение: видео остаётся на экране
            })
            ctl.addView(small("■ Стоп", 4) { Toggle.stopNow(this@MainActivity) })
            root.addView(ctl)
            root.addView(Button(this).apply {
                text = "📋 Скопировать диагностику (отправьте в чат)"; isAllCaps = false; textSize = 13f
                setOnClickListener {
                    val txt = Diag.report(this@MainActivity)
                    getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(android.content.ClipData.newPlainText("diag", txt))
                    Toast.makeText(this@MainActivity, "Диагностика скопирована — вставьте её в чат", Toast.LENGTH_LONG).show()
                }
            }, lp(6))
        }
    }

    // ---------- главная: 4 направления + разрешения ----------
    private fun granted(i: Int) = when (i) {
        0 -> Settings.canDrawOverlays(this)
        else -> Settings.Secure.getString(contentResolver, "enabled_notification_listeners")?.contains(packageName) == true
    }
    private fun openPerm(i: Int) = startActivity(when (i) {
        0 -> Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
        else -> Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
    })
    private fun flowNext() {
        while (++flowIdx < 2) if (!granted(flowIdx)) { openPerm(flowIdx); return }
        flowIdx = -1
        Toast.makeText(this, "Оба разрешения выданы ✓", Toast.LENGTH_LONG).show()
        if (page == "home" || page == "settings") render()
    }

    /** Раздел «Разрешения (один раз)». На главной виден, пока выданы не все разрешения; когда всё выдано — живёт в настройках. */
    private fun permsCard(root: LinearLayout) {
        val c = card(root, "Разрешения (один раз)")
        val names = listOf("1. Поверх других окон", "2. Доступ к уведомлениям (плеер)")
        for (i in 0..1) {
            val ok = granted(i)
            c.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; layoutParams = lp(8)
                addView(TextView(this@MainActivity).apply {
                    text = (if (ok) "✓ " else "✗ ") + names[i]; textSize = 14.5f
                    setTextColor(if (ok) Color.parseColor("#3fcf6a") else th.warn)
                }, LinearLayout.LayoutParams(0, -2, 1f))
                addView(Button(this@MainActivity).apply {
                    text = if (ok) "Изменить" else "Выдать"; Pill.style(this, if (ok) 5 else 2); minHeight = dp(40); textSize = 13f
                    setOnClickListener { openPerm(i) }
                })
            })
        }
        c.addView(btn("Выдать все по порядку", 1) { flowIdx = -1; flowNext() })
        c.addView(btn("4. Разрешить захват звука", 0) { askConsent() })
        c.addView(txt("Аудио и уведомления система спросит при первом запуске. Захват звука — один раз после запуска.", 12.5f, th.dim))

    }

    private fun allPerms() = (0..1).all { granted(it) }

    private fun buildHome(root: LinearLayout) {
        val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(8) } }   // карточки занимают всё свободное место: меню на весь экран
        val nm = AppNames.of(com.babelo.app.sv.uiCode(this))          // названия — на языке меню пользователя
        // beautiful full-width button: banner on the left, name (menu language) and arrow on the right
        fun cell(res: Int, name: String, soon: Boolean, a: () -> Unit) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(6), dp(6), dp(12), dp(6))
            background = android.graphics.drawable.GradientDrawable(android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.rgb(46, 66, 120), Color.rgb(24, 34, 70))).apply { cornerRadius = dp(18).toFloat(); setStroke(dp(2), Color.rgb(70, 110, 190)) }
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f).apply { setMargins(dp(2), dp(4), dp(2), dp(4)) }
            addView(ImageView(this@MainActivity).apply { setImageResource(res); adjustViewBounds = true; scaleType = ImageView.ScaleType.FIT_CENTER; if (soon) alpha = 0.55f },
                LinearLayout.LayoutParams(0, -1, 1.55f))
            addView(TextView(this@MainActivity).apply {
                text = if (soon) "$name\n${nm[4]}" else name; textSize = 17f; gravity = Gravity.CENTER_VERTICAL; typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (soon) Color.GRAY else Color.WHITE); setPadding(dp(14), 0, dp(6), 0)
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(TextView(this@MainActivity).apply { text = "▶"; textSize = 20f; setTextColor(if (soon) Color.GRAY else Color.rgb(255, 216, 107)) })
            setOnClickListener { a() }
        }
        val soon = { Toast.makeText(this, "Это направление появится в следующих версиях", Toast.LENGTH_SHORT).show() }
        grid.addView(cell(R.drawable.card_tt, nm[0], false) { startActivity(Intent(this@MainActivity, com.babelo.app.tt.TtActivity::class.java)) })
        grid.addView(cell(R.drawable.card_vt, nm[1], false) { go("vt") })
        grid.addView(cell(R.drawable.card_sv, nm[2], false) { startActivity(Intent(this@MainActivity, com.babelo.app.sv.SvActivity::class.java)) })
        grid.addView(cell(R.drawable.card_st, nm[3], false) { startActivity(Intent(this@MainActivity, com.babelo.app.st.StActivity::class.java)) })
        root.addView(grid)

        val mc = card(root, "Режим перевода (для всех направлений)")
        modeButtons(mc)
        mc.addView(txt("Один выбор действует и для Video Translation, и для Subtitle Voice. Офлайн: модели и голоса скачиваются один раз и используются обеими программами.", 12f, th.dim, false, 4))

        addUpdateClose(root)
        if (!allPerms()) permsCard(root)

    }

    /** Лицензии, источники моделей и внешние сервисы — из файла assets/NOTICES.md. */
    private fun showLicenses() {
        val text = try { assets.open("NOTICES.md").bufferedReader(Charsets.UTF_8).use { it.readText() } } catch (e: Exception) { "Файл лицензий не найден: $e" }
        val tv = TextView(this).apply { this.text = text; textSize = 13f; setTextIsSelectable(true); setPadding(dp(16), dp(10), dp(16), dp(10)) }
        android.app.AlertDialog.Builder(this).setTitle("Лицензии и источники").setView(ScrollView(this).apply { addView(tv) })
            .setPositiveButton("Закрыть", null).show()
    }

    /** «Обновить» и «Полное закрытие» — компактной строкой сразу под выбором режима, чтобы всё меню помещалось на экран. */
    private fun addUpdateClose(root: LinearLayout) {
        val upd = txt("", 12.5f, th.warn, false, 2)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; layoutParams = lp(8) }
        fun half(t: String, style: Int, a: () -> Unit) = Button(this).apply {
            text = t; Pill.style(this, style); textSize = 13f; minHeight = dp(46); setOnClickListener { a() }
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(3), 0, dp(3), 0) }
        }
        row.addView(half("⟳ Обновить (${Updater.current(this)})", 1) { Updater.run(this) { t -> upd.text = t } })
        row.addView(half("✖ Полное закрытие", 4) { FullClose.run(this); finishAndRemoveTask() })
        root.addView(row); root.addView(upd)
    }

    // ---------- Video Translation: языки, голос, модель (скачиваются сразу после выбора) ----------
    private fun fillVoices() {
        val sp = voiceSp ?: return
        val code = Cfg.targetLang(this)
        val labels = ArrayList<String>(); val ids = ArrayList<String>()
        labels += "Системный голос телефона (по умолчанию, надёжнее)"; ids += "sys"
        sysVoices.filter { it.locale.language == code }.forEach { labels += "Системный: " + it.name; ids += "sys:" + it.name }
        (ModelStore.voicesFor(code)).forEach { labels += "Piper (нейросеть, скачается сразу): " + it.label; ids += it.id }
        voiceIds = ids
        sp.adapter = themedAdapter(labels)
        sp.setSelection(ids.indexOf(Cfg.voiceId(this, code) ?: ids[0]).coerceAtLeast(0))
    }

    private fun buildVt(root: LinearLayout) {
        val names = langs.keys.toList()
        val targets = names.drop(1)
        val mc = card(root, "Режим перевода")
        modeButtons(mc)
        mc.addView(txt(if (Cfg.offline(this)) "Офлайн: распознавание, перевод и голос работают на телефоне."
            else "Онлайн: распознавание и перевод через интернет (Google), голос — системный. Для «Авто» точнее выбрать язык оригинала вручную.", 12.5f, th.dim, false, 6))

        val l = card(root, "Video Translation — перевод видео")
        l.addView(txt("Язык оригинала", 13f, th.dim, false, 10))
        val src = spinnerOf(names, names.indexOf(p.getString("src", "Авто"))); l.addView(src)
        val srcHint = txt("", 12.5f, th.warn, false, 6); l.addView(srcHint)
        fun updHint() {
            srcHint.visibility = if (Cfg.offline(this)) View.GONE else View.VISIBLE
            srcHint.text = if (p.getString("src", "Авто") == "Авто")
                "Совет: в онлайне «Авто» медленнее и чаще ошибается (Google не определяет язык речи, приложение перебирает до 4 языков). При ручном выборе языка оригинала перевод быстрее и с меньшим числом ошибок."
            else "✓ Язык оригинала выбран вручную: перевод быстрее и точнее."
        }
        updHint()
        l.addView(txt("Перевод на", 13f, th.dim, false, 10))
        val dst = spinnerOf(targets, targets.indexOf(p.getString("dst", "Русский"))); l.addView(dst)
        l.addView(txt("Голос озвучки", 13f, th.dim, false, 10))
        val voice = spinnerOf(listOf("—"), 0); voiceSp = voice; l.addView(voice)
        l.addView(txt("Распознавание речи (модель)", 13f, th.dim, false, 10))
        val wh = spinnerOf(whisperLabels.keys.toList(), whisperLabels.values.indexOf(Cfg.whisper(this))); l.addView(wh)

        src.onPick { i ->
            if (p.getString("src", "Авто") != names[i]) {
                p.edit().putString("src", names[i]).also { e -> langs[names[i]]?.let { e.putString("src_code", it) } ?: e.remove("src_code") }.apply()
                updHint(); autoDownload()
            }
        }
        dst.onPick { i ->
            if (p.getString("dst", "Русский") != targets[i]) {
                p.edit().putString("dst", targets[i]).putString("dst_code", langs[targets[i]]).apply()
                val code = langs[targets[i]]!!
                if (Cfg.offline(this) && !p.contains("voice_$code")) ModelStore.voicesFor(code).firstOrNull()?.let { p.edit().putString("voice_$code", it.id).apply() }
                fillVoices(); autoDownload()
            }
        }
        wh.onPick { i ->
            val k = whisperLabels.values.toList()[i]
            if (Cfg.whisper(this) != k) {
                val order = listOf("tiny", "base", "small", "turbo"); val rec = Hardware.check(this)
                if (order.indexOf(k) > order.indexOf(rec.whisper)) {
                    android.app.AlertDialog.Builder(this).setTitle("Модель может не потянуть")
                        .setMessage("Вы выбрали «" + Hardware.label(k) + "». " + Hardware.text(rec) + "\n\nЭта модель тяжелее рекомендованной: она может работать медленно, не успевать за речью или закрыть приложение из-за нехватки памяти. Всё равно использовать?")
                        .setPositiveButton("Всё равно использовать") { _, _ -> p.edit().putString("whisper", k).apply(); autoDownload(whisper = true) }
                        .setNegativeButton("Отмена") { _, _ -> wh.setSelection(whisperLabels.values.indexOf(Cfg.whisper(this)).coerceAtLeast(0)) }
                        .setCancelable(false).show()
                } else { p.edit().putString("whisper", k).apply(); autoDownload(whisper = true) }
            }
        }
        voice.onPick { i ->
            val code = Cfg.targetLang(this); val id = voiceIds.getOrNull(i) ?: return@onPick
            if (Cfg.voiceId(this, code) != id) { p.edit().putString("voice_$code", id).apply(); autoDownload() }
        }

        val m = card(root, "Режим и звук")
        val dubSp = spinnerOf(listOf("Медиа (оригинал слышно вместе с переводом)", "Будильник (оригинал полностью заглушается)",
            "Связь (оригинал заглушается)"), Cfg.dubChannel(this))
        dubSp.onPick { i -> p.edit().putInt("dub_ch", i).apply() }
        m.addView(txt("Звук озвучки (если тишина — попробуйте другой)", 13f, th.dim, false, 4)); m.addView(dubSp)
        val modeKeys = listOf("continuous", "interrupted")
        val modeSp = spinnerOf(listOf("Непрерывный: сначала подгрузка, потом только перевод",
            "Прерывистый: оригинал, потом тот же отрывок с переводом"), modeKeys.indexOf(Cfg.mode(this)))
        modeSp.onPick { i -> p.edit().putString("mode", modeKeys[i]).apply() }
        m.addView(txt("Режим перевода", 13f, th.dim, false, 10)); m.addView(modeSp)
        val subKeys = listOf("off", "translated", "original", "both")
        val subSp = spinnerOf(listOf("Не показывать субтитры", "Переведённые субтитры", "Субтитры на языке оригинала",
            "Перевод и оригинал вместе"), subKeys.indexOf(Cfg.subs(this)))
        subSp.onPick { i -> p.edit().putString("subs", subKeys[i]).apply() }
        m.addView(txt("Субтитры", 13f, th.dim, false, 10)); m.addView(subSp)

        val hw = card(root, "Ваше устройство")
        hw.addView(txt(Hardware.text(Hardware.check(this)), 13.5f, th.fg, false, 4))
        hw.addView(btn("Подобрать модель под моё устройство", 1) {
            val i = Hardware.apply(this); dlText = "Выбрана модель " + Hardware.label(i.whisper) + " — " + i.why; render(); autoDownload(whisper = Cfg.offline(this))
        })
        val d = card(root, "Модели")
        statusTv = txt(dlText.ifEmpty { "Модели скачиваются автоматически сразу после выбора языка, голоса или модели." }, 13.5f, th.fg, false, 4)
        d.addView(statusTv)
        barPb = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; progressTintList = ColorStateList.valueOf(th.accent); layoutParams = lp(6)
        }
        d.addView(barPb)
        d.addView(btn("Скачать / проверить модели ещё раз", 1) { autoDownload(true) })
        d.addView(btn("Проверить голос (произнести тестовую фразу)", 2) {
            val t = Cfg.targetLang(this)
            dlText = "Проверка голоса…"; showDl()
            Thread {
                val msg = try { runBlocking { VoiceTest.run(applicationContext, t) } }
                          catch (e: Throwable) { "Ошибка: ${e.javaClass.simpleName}: ${e.message}" }
                dlText = msg; runOnUiThread {
                    showDl()
                    if (!msg.startsWith("Ошибка")) android.app.AlertDialog.Builder(this).setTitle("Какой канал вы услышали?")
                        .setItems(arrayOf("Будильник (оригинал заглушается)", "Связь", "Медиа (оригинал будет слышно)", "Ничего не слышно")) { _, i ->
                            if (i < 3) { p.edit().putInt("dub_ch", intArrayOf(1, 2, 0)[i]).apply(); Toast.makeText(this, "Канал перевода сохранён", Toast.LENGTH_SHORT).show() }
                            else Toast.makeText(this, "Поднимите громкость мультимедиа кнопками, отключите «Не беспокоить» и повторите", Toast.LENGTH_LONG).show()
                        }.show()
                }
            }.start()
        })
        d.addView(btn("4. Разрешить захват звука и показать кнопку", 0) {
            if (p.getBoolean("bubble", true)) FloatingButton.show(this)
            askConsent()
        })
    }

    private fun showDl() {
        statusTv?.let { if (dlText.isNotEmpty()) it.text = dlText }
        barPb?.let { b -> b.visibility = if (dlPct in 0..99 && dlBusy) View.VISIBLE else View.GONE; b.progress = dlPct }
    }
    private fun setDl(t: String, pct: Int) { dlText = t; dlPct = pct; runOnUiThread { showDl() } }

    private var dlAgainW = false
    /** Скачивает нужное сразу после выбора. whisper=true — модель, выбранную вручную (качается всегда). Онлайн-режим: только выбранные голоса Piper. */
    private fun autoDownload(force: Boolean = false, whisper: Boolean = false) {
        if (dlBusy) { dlAgain = true; dlAgainW = dlAgainW || whisper; return }
        dlBusy = true
        val app = applicationContext
        val t = Cfg.targetLang(app); val s = Cfg.sourceLang(app)
        val withW = whisper || Cfg.offline(app)
        if (force) dlPct = 0
        Thread {
            try {
                setDl("Проверяю модели…", 0)
                ModelStore.download(app, t, withW) { pr, lbl -> setDl("Загрузка: $pr% — $lbl", pr) }
                if (Cfg.offline(app)) {
                    setDl("Загрузка языкового пакета перевода…", 99)
                    val from = s ?: if (t == "en") "ru" else "en"
                    if (from != t) runBlocking { MlKitTranslator().prepare(from, t) }
                }
                dlBusy = false; setDl(if (Cfg.offline(app) || whisper) "Модели готовы ✓" else "Онлайн-режим: скачивать больше ничего не нужно ✓", 100)
            } catch (e: Exception) {
                dlBusy = false; setDl("Ошибка загрузки: ${e.message}. Проверьте интернет и нажмите «Скачать ещё раз».", 0)
            }
            if (dlAgain) { dlAgain = false; val w = dlAgainW; dlAgainW = false; runOnUiThread { autoDownload(whisper = w) } }
        }.start()
    }

    /** Переключение «Онлайн / Офлайн». Офлайн: предлагаем скачать рекомендованную модель и всё нужное. */
    /** Две кнопки с картинками «Онлайн» и «Офлайн»: выбранная подсвечена яркой рамкой и свечением. */
    private fun modeButtons(parent: LinearLayout) {
        val off = Cfg.offline(this)
        fun cell(res: Int, title: String, sub: String, active: Boolean, a: () -> Unit) = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(3), dp(3), dp(3), dp(5))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat(); setColor(th.field)
                setStroke(if (active) dp(3) else dp(1), if (active) Color.parseColor("#3fcf6a") else th.dim)
            }
            alpha = if (active) 1f else 0.62f
            if (active) { elevation = dp(8).toFloat(); outlineAmbientShadowColor = Color.parseColor("#3fcf6a"); outlineSpotShadowColor = Color.parseColor("#3fcf6a") }
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(4), dp(6), dp(4), dp(4)) }
            addView(ImageView(this@MainActivity).apply { setImageResource(res); adjustViewBounds = true; scaleType = ImageView.ScaleType.FIT_CENTER })
            addView(TextView(this@MainActivity).apply {
                text = (if (active) "● " else "") + title; textSize = 14f; gravity = Gravity.CENTER; typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (active) Color.parseColor("#3fcf6a") else th.fg); setPadding(0, dp(3), 0, 0)
            })
            addView(TextView(this@MainActivity).apply { text = sub; textSize = 11f; gravity = Gravity.CENTER; setTextColor(th.dim) })
            setOnClickListener { a() }
        }
        parent.addView(LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL
            addView(cell(R.drawable.btn_online, "Онлайн", "ничего скачивать не нужно", !off) { if (Cfg.offline(this@MainActivity)) switchMode(false, null) })
            addView(cell(R.drawable.btn_offline, "Офлайн", "работает без интернета", off) { if (!Cfg.offline(this@MainActivity)) switchMode(true, null) }) })
    }

    private fun switchMode(off: Boolean, sp: Spinner?) {
        if (!off) { p.edit().putBoolean("offline", false).apply(); dlText = "Онлайн-режим: скачивать ничего не нужно."; render(); return }
        val rec = Hardware.check(this)
        val size = if (ModelStore.whisperReady(this)) Cfg.whisper(this) else rec.whisper
        val mb = mapOf("tiny" to 75, "base" to 145, "small" to 370, "turbo" to 1000)[size] ?: 400
        val t = Cfg.targetLang(this)
        val parts = ArrayList<String>()
        val bigMissing = !ModelStore.whisperReady(this) || size != Cfg.whisper(this)
        if (!bigMissing) {                                                   // всё крупное уже скачано: без окна, голос и языковой пакет докачаются сами в фоне
            val e = p.edit().putBoolean("offline", true).putString("whisper", size)
            ModelStore.voicesFor(t).firstOrNull()?.let { v -> if (!p.contains("voice_$t")) e.putString("voice_$t", v.id) }
            e.apply(); render(); autoDownload(whisper = true); return
        }
        if (bigMissing) parts += "• распознавание речи «" + Hardware.label(size) + "» (≈$mb МБ)"
        parts += "• языковые пакеты перевода (≈30 МБ на язык)"
        ModelStore.voicesFor(t).firstOrNull()?.let { parts += "• голос Piper «" + it.label + "» (≈60 МБ)" }
        android.app.AlertDialog.Builder(this).setTitle("Офлайн-режим")
            .setMessage("Офлайн-режим работает без интернета, но нужно скачать:\n" + parts.joinToString("\n") + "\n\n" + Hardware.text(rec) + "\n\nСкачать рекомендованные модели сейчас?")
            .setPositiveButton("Скачать") { _, _ ->
                val e = p.edit().putBoolean("offline", true).putString("whisper", size)
                ModelStore.voicesFor(t).firstOrNull()?.let { v -> if (!p.contains("voice_$t")) e.putString("voice_$t", v.id) }
                e.apply(); render(); autoDownload(whisper = true)
            }
            .setNegativeButton("Остаться онлайн") { _, _ -> sp?.setSelection(0); render() }
            .setCancelable(false).show()
    }

    // ---------- ⚙ Настройки ----------
    private fun buildSettings(root: LinearLayout) {
        permsCard(root)
        val a = card(root, "Оформление")
        val keys = Theme.keys
        val ts = spinnerOf(keys.map { Theme.name(it) }, keys.indexOf(p.getString("theme", "ocean")))
        a.addView(txt("Цветовой стиль", 13f, th.dim, false, 8)); a.addView(ts)
        ts.onPick { i -> if (p.getString("theme", "ocean") != keys[i]) { p.edit().putString("theme", keys[i]).apply(); render() } }
        sw(a, "Тёмный режим", "dark", true) { render() }
        a.addView(btn("Сбросить оформление по умолчанию", 4) { p.edit().putString("theme", "ocean").putBoolean("dark", true).apply(); render() })

        val t = card(root, "Параметры перевода")
        slider(t, "Прерывистый: пауза между фразой и переводом", 0, 10, "pause_s", 2) { "$it с" }
        slider(t, "Прерывистый: сколько раз повторить (оригинал и перевод)", 1, 10, "repeats", 1) { "$it" }
        slider(t, "Непрерывный: длина отрезка подгрузки вперёд (1–180)", 1, 180, "sync_sec", 30) { "$it с" }
        slider(t, "Непрерывный: скорость подгрузки (быстрее — меньше ждать, но хуже распознавание)", 10, 20, "prep_speed", 15) { "${it / 10.0}×" }
        slider(t, "Потоки распознавания (больше — быстрее, но жарче)", 2, 8, "threads", 4) { "$it" }
        slider(t, "Слушать фразу не дольше", 2, 15, "phrase_sec", 5) { "$it с" }
        slider(t, "Пауза, после которой фраза считается законченной", 200, 1000, "pause_ms", 400) { "$it мс" }
        slider(t, "Размер шрифта субтитров", 12, 48, "sub_size", 20) { "$it" }
        slider(t, "Скорость озвучки", 70, 150, "speed_pct", 100) { "$it %" }
        slider(t, "Громкость перевода", 10, 200, "dub_vol", 40) { "$it %" }
        sw(t, "Видео ждёт, пока фраза договорит (если голос не успевает, фраза не обрывается)", "pause_speech", false)
        sw(t, "Оставлять звуки видео (музыку, шум), когда никто не говорит (нужен звук «будильник» или «связь»)", "atmosphere", true)
        sw(t, "Ставить видео на паузу на время перевода (для радио и прямых эфиров выключите)", "pause_video", true)
        sw(t, "Не переспрашивать разрешение на захват звука (в шторке остаётся тихое уведомление)", "keep_ready", true)

        val g = card(root, "Запуск перевода")
        g.addView(btn("Добавить плитку «Super Translation Panacea» в быстрые настройки") {
            if (Build.VERSION.SDK_INT >= 33) {
                runCatching {
                    getSystemService(StatusBarManager::class.java).requestAddTileService(
                        ComponentName(this, BabeloTile::class.java), "Super Translation Panacea",
                        Icon.createWithResource(this, R.drawable.ic_tile), mainExecutor) { _ -> }
                }
            } else Toast.makeText(this, "Потяните шторку вниз → ✎ → перетащите плитку Super Translation Panacea", Toast.LENGTH_LONG).show()
        })
        sw(g, "Показывать кнопку 🌐 на экране", "bubble", true) { c ->
            if (c) FloatingButton.show(this) else FloatingButton.hide(this)
        }

        val u = card(root, "Обновление")
        sw(u, "Проверять обновления при открытии приложения", "auto_update", true)
        val upd = txt("", 13f, th.warn)
        u.addView(btn("Обновить приложение (сборка ${Updater.current(this)})", 1) { Updater.run(this) { s -> upd.text = s } })
        u.addView(upd)

        val d = card(root, "Диагностика")
        info = txt("", 12.5f, th.dim, false, 6); d.addView(info); refreshInfo()
        root.addView(btn("Полное закрытие программы", 4) { FullClose.run(this); finishAndRemoveTask() })
        root.addView(btn("📜 Лицензии и источники", 0) { showLicenses() })
    }

    override fun onDestroy() { probe?.shutdown(); super.onDestroy() }

    @Deprecated("back")
    override fun onBackPressed() { if (page != "home") go("home") else super.onBackPressed() }

    private var updChecked = false
    override fun onResume() {
        super.onResume()
        if (!::p.isInitialized) return
        wantPage?.let { wantPage = null; page = it; render(); return }
        if (flowIdx >= 0) flowNext()
        else if (!firstResume && (page == "home" || page == "settings")) render()          // обновить галочки разрешений после возврата из настроек
        firstResume = false
        refreshInfo()
        if (intent.getBooleanExtra("do_update", false)) {                  // кнопка «Обновить программу» из меню 4 программ
            intent.removeExtra("do_update"); updChecked = true
            Updater.run(this) { t -> runOnUiThread { Toast.makeText(this, t, Toast.LENGTH_LONG).show() } }
        } else if (!updChecked && p.getBoolean("auto_update", true)) { updChecked = true; Updater.autoCheck(this) }   // один раз за запуск
    }

    override fun onNewIntent(i: Intent) {
        super.onNewIntent(i); setIntent(i)
        if (i.action == Intent.ACTION_MAIN && !i.getBooleanExtra("consent", false) && ::p.isInitialized) { page = "home"; runCatching { render() } }   // нажали значок: всегда меню 4 программ
    }

    private fun refreshInfo() {
        val v = info ?: return
        val nl = granted(1)
        v.text = "Доступ к уведомлениям: " + (if (nl) "включён" else "ВЫКЛЮЧЕН — без него нет синхронного перевода, паузы и перемотки") +
            "\nПоверх других окон: " + (if (granted(0)) "разрешено" else "НЕ РАЗРЕШЕНО") +
            "\nОзвучка: " + p.getString("dub_info", "ещё не звучала") +
            "\nСчётчики: " + p.getString("stats", "—") +
            "\nПоследняя фраза: " + p.getString("last_phrase", "—") +
            "\nПоследняя ошибка: " + p.getString("last_error", "нет") +
            "\nПоследний сбой процесса: " + exitInfo() +
            "\nПоследний Java-сбой: " + p.getString("last_crash", "нет")
    }

    private fun exitInfo(): String = runCatching {
        val l = getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(packageName, 0, 6)
        val e = l.firstOrNull { it.reason != ApplicationExitInfo.REASON_USER_REQUESTED && it.reason != ApplicationExitInfo.REASON_EXIT_SELF &&
            it.reason != ApplicationExitInfo.REASON_PACKAGE_UPDATED } ?: return@runCatching "нет"
        val name = when (e.reason) {
            ApplicationExitInfo.REASON_CRASH -> "краш Java"
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "нативный краш (движок речи)"
            ApplicationExitInfo.REASON_LOW_MEMORY -> "убито: мало памяти"
            ApplicationExitInfo.REASON_ANR -> "зависание (ANR)"
            ApplicationExitInfo.REASON_SIGNALED -> "убито сигналом"
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "слишком много ресурсов"
            ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "смена разрешений"
            else -> "код ${e.reason}"
        }
        "$name, ${java.text.SimpleDateFormat("dd.MM HH:mm").format(java.util.Date(e.timestamp))}, память ${e.rss / 1024} МБ ${e.description ?: ""}"
    }.getOrDefault("нет данных")

    private fun askConsent() {
        val mp = getSystemService(MediaProjectionManager::class.java)
        // Android 14+: the dialog offers only "entire screen" (no app picker) -> one tap, asked once
        val i = if (Build.VERSION.SDK_INT >= 34) mp.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                else mp.createScreenCaptureIntent()
        startActivityForResult(i, 1)
    }

    override fun onActivityResult(rq: Int, rc: Int, d: Intent?) {
        if (rc == RESULT_OK) {
            TranslateService.projectionCode = rc; TranslateService.projectionData = d
            Toast.makeText(this, "Захват звука разрешён ✓", Toast.LENGTH_SHORT).show()
            if (intent.getBooleanExtra("consent", false))
                startForegroundService(Intent(this, TranslateService::class.java).setAction(TranslateService.ACTION_START))
        }
        if (intent.getBooleanExtra("consent", false)) finish()
    }
}
