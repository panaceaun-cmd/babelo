package com.babelo.app.sv

import com.babelo.app.Pill
import com.babelo.app.R

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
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
import android.widget.ImageView
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.LinearLayout
import android.widget.HorizontalScrollView
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import java.util.Locale

class SvActivity : ComponentActivity() {
    private val prefs by lazy { getSharedPreferences("cfg", MODE_PRIVATE) }
    private lateinit var ocrSp: Spinner
    private lateinit var ttsSp: Spinner
    private lateinit var voiceSp: Spinner
    private lateinit var trCb: CheckBox
    private lateinit var topSb: SeekBar
    private lateinit var hSb: SeekBar
    private lateinit var regionTv: TextView
    private var mode = "sub"
    private var tts: TextToSpeech? = null
    private var voiceNames: List<String> = emptyList()
    private var refreshing = false
    private lateinit var areaSp: Spinner
    private lateinit var modeGroup: RadioGroup
    private var areaList = mutableListOf<Areas.Area>()
    private var areaRefreshing = false

    private val projLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val data = r.data
        if (r.resultCode == RESULT_OK && data != null) {
            val cls = if (mode == "ocr") OverlayOcrService::class.java else SubtitleService::class.java
            val i = Intent(this, cls).putExtra("code", r.resultCode).putExtra("data", data)
            ContextCompat.startForegroundService(this, i)
            Toast.makeText(this, getString(if (mode == "ocr") R.string.ov_ready else R.string.started_hint), Toast.LENGTH_LONG).show()
        } else {
            Toast.makeText(this, getString(R.string.perm_denied), Toast.LENGTH_LONG).show()
        }
    }
    private val notifLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { startCapture() }

    override fun attachBaseContext(newBase: Context) { super.attachBaseContext(wrapUi(newBase)) }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private val cPrimary = Color.rgb(43, 108, 255)
    private val cGreen = Color.rgb(31, 164, 99)
    private val cRed = Color.rgb(229, 72, 77)
    private val cPurple = Color.rgb(122, 79, 224)
    private val cGrey = Color.rgb(91, 100, 117)
    private val cNavy = Color.rgb(20, 40, 120)           // тёмно-синий цвет кнопок
    private var cText = Color.rgb(27, 31, 42)
    private var cHint = Color.rgb(90, 98, 117)
    private var cHeading = Color.rgb(23, 71, 184)       // заголовки карточек
    private var pBg = Color.rgb(255, 247, 209)          // фон экрана
    private var pCard = Color.argb(235, 255, 255, 255)  // фон карточки
    private var pLine = Color.rgb(224, 184, 0)          // рамки
    private var pHead = Color.rgb(254, 212, 5)          // шапка
    private var pHeadFg = Color.rgb(11, 42, 111)
    private var pAccent = Color.rgb(23, 71, 184)
    private var pTab = Color.rgb(255, 233, 138)
    private var pTabFg = Color.rgb(42, 51, 80)
    private var pSel = Color.rgb(23, 71, 184)
    private var pSelFg = Color.WHITE
    private var dark = false

    /** Палитры стилей (как в версии для Windows): head - шапка, accent - заголовки, light - фон, tab - закладки, line - рамки. */
    private class Pal(val key: String, val nameRes: Int, val head: Int, val accent: Int, val light: Int, val tab: Int, val line: Int)
    private val pals = listOf(
        Pal("banner", R.string.style_banner, 0xFFFED405.toInt(), 0xFF1747B8.toInt(), 0xFFFFF7D1.toInt(), 0xFFFFE98A.toInt(), 0xFFE0B800.toInt()),
        Pal("ocean", R.string.style_ocean, 0xFF8FC7FF.toInt(), 0xFF1747B8.toInt(), 0xFFE6F2FD.toInt(), 0xFFC4DCF5.toInt(), 0xFF7AA7D6.toInt()),
        Pal("forest", R.string.style_forest, 0xFF8FE0B0.toInt(), 0xFF0F7A47.toInt(), 0xFFE7F6EC.toInt(), 0xFFC3E8D1.toInt(), 0xFF6FB98A.toInt()),
        Pal("violet", R.string.style_violet, 0xFFC9B0FF.toInt(), 0xFF5532A8.toInt(), 0xFFF0EAFC.toInt(), 0xFFDDD0F7.toInt(), 0xFFA58EE0.toInt()),
        Pal("sunset", R.string.style_sunset, 0xFFFFB066.toInt(), 0xFFB34A00.toInt(), 0xFFFFF0E2.toInt(), 0xFFFFD9B5.toInt(), 0xFFE09A55.toInt()))

    private fun applyTheme() {
        val pal = pals.firstOrNull { it.key == prefs.getString("ui_style", "banner") } ?: pals[0]
        dark = prefs.getBoolean("ui_dark", false)
        if (!dark) {
            pBg = pal.light; pCard = Color.argb(235, 255, 255, 255); pLine = pal.line; pHead = pal.head; pHeadFg = Color.rgb(11, 42, 111)
            pAccent = pal.accent; pTab = pal.tab; pTabFg = Color.rgb(42, 51, 80); pSel = pal.accent; pSelFg = Color.WHITE
            cText = Color.rgb(27, 31, 42); cHint = Color.rgb(90, 98, 117); cHeading = pal.accent
        } else {
            pBg = Color.rgb(27, 31, 46); pCard = Color.rgb(38, 44, 66); pLine = Color.rgb(68, 76, 112); pHead = Color.rgb(18, 22, 42)
            pHeadFg = Color.rgb(255, 224, 102); pAccent = pal.head; pTab = Color.rgb(43, 49, 80); pTabFg = Color.rgb(223, 229, 247)
            pSel = pal.head; pSelFg = Color.rgb(16, 16, 16); cText = Color.rgb(238, 241, 250); cHint = Color.rgb(180, 187, 210); cHeading = pal.head
        }
    }

    /** Адаптер для выпадающих списков: цвет текста выбранного пункта по стилю (в тёмном режиме светлый). */
    private fun themedAdapter(items: List<String>) = object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_dropdown_item, items) {
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v = super.getView(position, convertView, parent)
            (v as? TextView)?.setTextColor(cText)
            return v
        }
    }
    private val cOrange = Color.rgb(240, 120, 20)
    private val cGold = Color.rgb(255, 214, 0)
    private val cBanner = Color.rgb(222, 8, 20)

    private fun mix(c: Int, w: Int, f: Float) = Color.rgb(
        (Color.red(c) + (w - Color.red(c)) * f).toInt(), (Color.green(c) + (w - Color.green(c)) * f).toInt(), (Color.blue(c) + (w - Color.blue(c)) * f).toInt())

    /** Глянцевая кнопка: светлый верх, тёмный низ, рамка. */
    private fun glossy(color: Int, r: Int = 20) = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(mix(color, 255, 0.40f), color, mix(color, 0, 0.18f))).apply {
        cornerRadius = dp(r).toFloat(); setStroke(dp(2), mix(color, 0, 0.35f))
    }

    /** цвет кнопки -> номер «таблетки» (стиль как у Video Translation) */
    private fun pillIdx(c: Int) = when (c) { cGreen -> 1; cOrange -> 2; cPurple -> 3; cRed -> 4; cNavy -> 5; else -> 0 }

    private val pages = mutableListOf<LinearLayout>()
    private val tabViews = mutableListOf<TextView>()
    private fun selectTab(i: Int) {
        prefs.edit().putInt("tab", i).apply()
        pages.forEachIndexed { k, p -> p.visibility = if (k == i) View.VISIBLE else View.GONE }
        tabViews.forEachIndexed { k, t ->
            val on = k == i
            t.background = Pill.drawable(resources.displayMetrics.density, if (on) 1 else 5)      // закладки-«таблетки» как у Video Translation
            t.setTextColor(Color.WHITE)
        }
    }

    private fun rounded(color: Int, r: Int, stroke: Int = 0) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(r).toFloat()
        if (stroke != 0) setStroke(dp(1), stroke)
    }

    private fun lp(top: Int) = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(top) }

    private fun card(root: LinearLayout, title: String): LinearLayout {
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(pCard, 20, pLine)
            setPadding(dp(16), dp(14), dp(16), dp(16))
            elevation = dp(2).toFloat()
        }
        c.addView(TextView(this).apply { text = title; textSize = 19f; setTypeface(null, Typeface.BOLD); setTextColor(cHeading); setPadding(0, 0, 0, dp(4)) })
        root.addView(c, lp(12))
        return c
    }

    private fun hint(box: LinearLayout, t: String) {
        box.addView(TextView(this).apply { text = t; textSize = 13f; setTextColor(cHint); setPadding(0, dp(2), 0, dp(6)) })
    }

    private fun label(t: String) = TextView(this).apply {
        text = t; textSize = 15f; setTypeface(null, Typeface.BOLD); setTextColor(cText)
        setPadding(0, dp(10), 0, dp(4))
    }

    private fun bigButton(box: LinearLayout, text: String, color: Int, hintText: String?, onClick: () -> Unit) {
        val b = Button(this).apply {
            this.text = text; isAllCaps = false; setTextColor(Color.WHITE); textSize = 16f; setPadding(dp(22), dp(12), dp(22), dp(12))
            setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD)); minHeight = dp(64); minimumHeight = dp(64)
            setShadowLayer(dp(2).toFloat(), 0f, dp(1).toFloat(), Color.argb(200, 0, 0, 0))
            background = Pill.drawable(resources.displayMetrics.density, pillIdx(color))
            stateListAnimator = null
            setOnClickListener { onClick() }
        }
        box.addView(b, lp(8))
        if (hintText != null) hint(box, hintText)
    }

    private fun langSpinner(selected: String): Spinner {
        val sp = Spinner(this)
        sp.adapter = themedAdapter(LANGS.map { it.name })
        sp.setSelection(LANGS.indexOfFirst { it.code == selected }.coerceAtLeast(0))
        return sp
    }

    private fun onSelected(sp: Spinner, f: (Int) -> Unit) {
        sp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) { f(pos) }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
    }

    /** Ползунок с подписью и пояснением; значение сразу сохраняется в настройках. */
    private fun seek(box: LinearLayout, labelRes: Int, key: String, min: Int, max: Int, def: Int, step: Int, hintRes: Int?) {
        val tv = TextView(this).apply { textSize = 15f; setTextColor(cText); setTypeface(null, Typeface.BOLD); setPadding(0, dp(10), 0, dp(2)) }
        val sb = SeekBar(this)
        val cur = prefs.getInt(key, def).coerceIn(min, max)
        sb.max = (max - min) / step
        sb.progress = (cur - min) / step
        tv.text = getString(labelRes, cur)
        sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, u: Boolean) {
                val v = min + p * step
                tv.text = getString(labelRes, v)
                prefs.edit().putInt(key, v).apply()
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        box.addView(tv); box.addView(sb)
        if (hintRes != null) hint(box, getString(hintRes))
    }

    private fun check(box: LinearLayout, textRes: Int, key: String, def: Boolean, hintRes: Int): CheckBox {
        val cb = CheckBox(this).apply { text = getString(textRes); textSize = 15f; setTextColor(cText); isChecked = prefs.getBoolean(key, def) }
        cb.setOnCheckedChangeListener { _, v -> prefs.edit().putBoolean(key, v).apply() }
        box.addView(cb)
        hint(box, getString(hintRes))
        return cb
    }

    private fun refreshVoices() {
        val t = tts ?: return
        val lang = LANGS[ttsSp.selectedItemPosition]
        val l = Locale.forLanguageTag(LANGS.first { it.code == lang.code }.tag).language
        val list: List<Voice> = try { (t.voices ?: emptySet()).filter { it.locale.language == l }.sortedBy { it.name } } catch (e: Exception) { emptyList() }
        voiceNames = list.map { it.name }
        refreshing = true
        voiceSp.adapter = themedAdapter(listOf(getString(R.string.voice_default)) + list.map { it.name + " (" + it.locale.displayName + ")" })
        val saved = prefs.getString("voice", "") ?: ""
        voiceSp.setSelection(voiceNames.indexOf(saved) + 1)
        refreshing = false
    }

    private fun updateRegionInfo() {
        val rl = prefs.getInt("rl", -1); val rt = prefs.getInt("rt", -1)
        val rr = prefs.getInt("rr", -1); val rb = prefs.getInt("rb", -1)
        if (rr > rl && rb > rt && rl >= 0) {
            regionTv.text = getString(R.string.region_saved, rr - rl, rb - rt, rl, rt)
        } else {
            val top = prefs.getInt("top", 70); val h = prefs.getInt("h", 25)
            regionTv.text = getString(R.string.region_info, top, (top + h).coerceAtMost(100))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyTheme()
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(0), dp(14), dp(24)) }

        // шапка с названием и короткой инструкцией
        val banner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(mix(pHead, 255, 0.12f), pHead, mix(pHead, 0, 0.05f))).apply {
                setStroke(dp(3), pAccent)
                cornerRadii = floatArrayOf(0f, 0f, 0f, 0f, dp(22).toFloat(), dp(22).toFloat(), dp(22).toFloat(), dp(22).toFloat())
            }
            setPadding(dp(20), dp(40), dp(20), dp(22))
        }
        // торговая марка в левом верхнем углу
        banner.addView(ImageView(this).apply {
            setImageResource(R.drawable.sv_logo)
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = rounded(Color.WHITE, 12)
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(38)).apply { bottomMargin = dp(10); gravity = Gravity.START })
        banner.addView(ImageView(this).apply {
            setImageResource(R.drawable.sv_banner)
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = getString(R.string.app_title)
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        banner.addView(TextView(this).apply { text = getString(R.string.howto); textSize = 14f; setTextColor(pHeadFg); setPadding(0, dp(8), 0, 0) })
        root.addView(banner, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(-dp(14), 0, -dp(14), 0) })
        root.addView(Button(this).apply {                                  // back to the menu of the 4 directions
            text = "◀ Назад в меню Super Translation"; isAllCaps = false; Pill.style(this, Pill.NAVY)
            setOnClickListener { com.babelo.app.Launcher.show(applicationContext); finish() }
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        root.addView(Button(this).apply {                                  // красная кнопка: полностью закрыть программу
            text = "✖ Полное закрытие программы"; isAllCaps = false; Pill.style(this, 4)
            setOnClickListener { com.babelo.app.FullClose.run(applicationContext); finishAndRemoveTask() }
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        // закладки
        val tabRow = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }       // 2 ряда по 3 крупные закладки: все видны сразу, текст целиком
        val labels = listOf(getString(R.string.sec_actions), getString(R.string.sec_lang),
            getString(R.string.sec_options), getString(R.string.sec_subs), getString(R.string.sec_area), "Обновить")
            .map { it.replace(Regex("^[^\\p{L}]+"), "") }                                  // без значков-эмодзи в названии закладки
        for (r in 0..1) {
            val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (c in 0..2) {
                val i = r * 3 + c
                val t = TextView(this).apply {
                    text = labels[i]; textSize = 14f; setTypeface(null, Typeface.BOLD); gravity = Gravity.CENTER
                    maxLines = 1; minHeight = dp(50); setPadding(dp(4), dp(6), dp(4), dp(6))
                    setAutoSizeTextTypeUniformWithConfiguration(10, 14, 1, android.util.TypedValue.COMPLEX_UNIT_SP)   // длинное слово само уменьшится, но не обрежется
                    setOnClickListener { selectTab(i) }
                }
                tabViews.add(t)
                line.addView(t, LinearLayout.LayoutParams(0, dp(50), 1f).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) })
            }
            tabRow.addView(line, LinearLayout.LayoutParams(-1, -2))
        }
        root.addView(tabRow, lp(10))
        root.addView(View(this).apply { setBackgroundColor(pSel) }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(3)))
        for (i in labels.indices) {
            val pg = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            pages.add(pg); root.addView(pg)
        }

        // главные действия
        val act = card(pages[0], getString(R.string.sec_actions))
        bigButton(act, "▶  " + getString(R.string.start).removePrefix("▶").trim(), cGreen, getString(R.string.h_start)) {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, getString(R.string.overlay_perm), Toast.LENGTH_LONG).show()
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            } else beginCapture("sub")
        }
        bigButton(act, getString(R.string.btn_ocr), cOrange, getString(R.string.h_ocr)) {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, getString(R.string.overlay_perm), Toast.LENGTH_LONG).show()
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            } else beginCapture("ocr")
        }
        bigButton(act, getString(R.string.read_docs), cPurple, getString(R.string.h_docs)) {
            startActivity(Intent(this, ReaderActivity::class.java))
        }
        bigButton(act, getString(R.string.stop), cRed, getString(R.string.h_stop)) {
            startService(Intent(this, SubtitleService::class.java).setAction("STOP"))
            startService(Intent(this, OverlayOcrService::class.java).setAction("STOP"))
        }

        // языки
        val lang = card(pages[1], getString(R.string.sec_lang))
        lang.addView(label(getString(R.string.ui_lang)))
        val uiSp = Spinner(this)
        uiSp.adapter = themedAdapter(LANGS.map { it.name })
        uiSp.setSelection(LANGS.indexOfFirst { it.code == uiCode(this) }.coerceAtLeast(0))
        onSelected(uiSp) { pos ->
            if (LANGS[pos].code != uiCode(this)) { prefs.edit().putString("ui", LANGS[pos].code).apply(); recreate() }
        }
        lang.addView(uiSp); hint(lang, getString(R.string.h_ui))
        lang.addView(label(getString(R.string.lang_src)))
        ocrSp = langSpinner(prefs.getString("ocr", "en")!!); lang.addView(ocrSp)
        onSelected(ocrSp) { pos -> prefs.edit().putString("ocr", LANGS[pos].code).apply() }
        hint(lang, getString(R.string.h_src))
        lang.addView(label(getString(R.string.lang_tts)))
        ttsSp = langSpinner(prefs.getString("tts", "ru")!!); lang.addView(ttsSp)
        hint(lang, getString(R.string.h_tts))
        trCb = check(lang, R.string.translate_cb, "translate", true, R.string.h_translate)

        // голос и параметры
        val opt = card(pages[2], getString(R.string.sec_options))
        check(opt, R.string.ocr2_cb, "ocr2", false, R.string.h_ocr2)
        check(opt, R.string.ov_tr_cb, "ovtr", true, R.string.h_ovtr)
        check(opt, R.string.ov_hl_cb, "ovhl", true, R.string.h_ovhl)
        check(opt, R.string.interrupt_cb, "interrupt", true, R.string.h_interrupt)
        opt.addView(label(getString(R.string.sec_voice) + ": " + getString(R.string.voice_lbl).removeSuffix(":")))
        voiceSp = Spinner(this); opt.addView(voiceSp); hint(opt, getString(R.string.h_voice))
        onSelected(voiceSp) { pos ->
            if (!refreshing) prefs.edit().putString("voice", if (pos > 0 && pos - 1 < voiceNames.size) voiceNames[pos - 1] else "").apply()
        }
        onSelected(ttsSp) { pos ->
            prefs.edit().putString("tts", LANGS[pos].code).apply()
            refreshVoices()
        }
        seek(opt, R.string.rate_lbl, "rate", 50, 250, 100, 5, null)
        seek(opt, R.string.pitch_lbl, "pitch", 50, 200, 100, 5, null)
        seek(opt, R.string.vol_lbl, "vol", 10, 100, 100, 5, null)
        tts = TextToSpeech(this) { st -> if (st == TextToSpeech.SUCCESS) runOnUiThread { refreshVoices() } }

        buildLookCard(pages[2])

        // область и распознавание
        val area = card(pages[4], getString(R.string.sec_area))
        regionTv = TextView(this).apply { textSize = 15f; setTextColor(cText); setTypeface(null, Typeface.BOLD) }
        area.addView(regionTv)
        hint(area, getString(R.string.h_area))
        area.addView(label(getString(R.string.top_lbl)))
        topSb = SeekBar(this).apply { max = 95; progress = prefs.getInt("top", 70) }; area.addView(topSb)
        area.addView(label(getString(R.string.h_lbl)))
        hSb = SeekBar(this).apply { max = 100; progress = prefs.getInt("h", 25) }; area.addView(hSb)
        val upd = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, u: Boolean) {
                if (u) prefs.edit().putInt("top", topSb.progress).putInt("h", hSb.progress.coerceAtLeast(5).coerceAtMost(100 - topSb.progress)).apply()
                updateRegionInfo()
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        }
        topSb.setOnSeekBarChangeListener(upd); hSb.setOnSeekBarChangeListener(upd); updateRegionInfo()
        bigButton(area, getString(R.string.region_reset), cNavy, null) {
            Areas.setRect(this, prefs, -1, -1, -1, -1); updateRegionInfo()
        }
        seek(area, R.string.interval_lbl, "interval", 200, 2000, 700, 100, R.string.h_interval)
        seek(area, R.string.stable_lbl, "stable", 1, 4, 2, 1, R.string.h_stable)
        seek(area, R.string.sim_lbl, "sim", 50, 95, 80, 5, R.string.h_sim)

        // журнал, обновление, примечание
        val more = card(pages[5], "📜 ")
        bigButton(more, getString(R.string.journal_btn), cNavy, getString(R.string.h_journal)) {
            val txt = if (LogStore.items.isEmpty()) getString(R.string.journal_empty) else LogStore.items.reversed().joinToString("\n\n")
            AlertDialog.Builder(this).setTitle(getString(R.string.journal_btn)).setMessage(txt)
                .setPositiveButton(getString(R.string.close_btn), null).show()
        }
        val updStatus = TextView(this).apply { textSize = 14f; setTextColor(cPrimary); setTypeface(null, Typeface.BOLD); setPadding(0, dp(4), 0, dp(4)) }
        bigButton(more, getString(R.string.upd_btn), cGreen, getString(R.string.h_upd)) {
            com.babelo.app.Updater.run(this) { t -> runOnUiThread { updStatus.text = t } }
        }
        more.addView(updStatus)
        hint(more, getString(R.string.note))

        buildSubsPage(pages[3])
        selectTab(prefs.getInt("tab", 0).coerceIn(0, labels.size - 1))
        setContentView(ScrollView(this).apply {
            setBackgroundColor(pBg)
            addView(root)
        })
    }

    // ---- оформление: стиль, тёмный режим, сброс ----
    private fun buildLookCard(page: LinearLayout) {
        val c = card(page, getString(R.string.look_title))
        c.addView(label(getString(R.string.look_style)))
        val sp = Spinner(this)
        sp.adapter = themedAdapter(pals.map { getString(it.nameRes) })
        sp.setSelection(pals.indexOfFirst { it.key == (prefs.getString("ui_style", "banner") ?: "banner") }.coerceAtLeast(0))
        c.addView(sp)
        val darkCb = CheckBox(this).apply { text = getString(R.string.look_dark); textSize = 15f; setTextColor(cText); isChecked = prefs.getBoolean("ui_dark", false) }
        c.addView(darkCb)
        c.addView(smallButton("✔ " + getString(R.string.look_apply), cGreen) {
            prefs.edit().putString("ui_style", pals[sp.selectedItemPosition].key).putBoolean("ui_dark", darkCb.isChecked).apply()
            recreate()
        }, lp(10))
        c.addView(smallButton("↺ " + getString(R.string.look_default), cOrange) {
            prefs.edit().putString("ui_style", "banner").putBoolean("ui_dark", false).apply()
            recreate()
        }, lp(8))
        hint(c, getString(R.string.look_note))
    }

    // ---- закладка «Субтитры»: области, режимы озвучки, размер шрифта, отставание ----
    private fun smallButton(text: String, color: Int, onClick: () -> Unit) = Button(this).apply {
        this.text = text; isAllCaps = false; setTextColor(Color.WHITE); textSize = 14f
        setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD))
        background = Pill.drawable(resources.displayMetrics.density, pillIdx(color))
        stateListAnimator = null; setOnClickListener { onClick() }
    }

    private fun refreshAreas() {
        areaRefreshing = true
        areaList = Areas.ensure(this, prefs)
        val idx = Areas.index(prefs, areaList.size)
        areaSp.adapter = themedAdapter(areaList.map { it.name })
        areaSp.setSelection(idx)
        refreshModes()
        areaRefreshing = false
    }

    private fun refreshModes() {
        val idx = Areas.index(prefs, areaList.size)
        val m = areaList.getOrNull(idx)?.mode ?: Areas.DEFAULT_MODE
        for (k in 0 until modeGroup.childCount) {
            val rb = modeGroup.getChildAt(k) as RadioButton
            rb.isChecked = rb.tag == m
        }
    }

    private fun buildSubsPage(page: LinearLayout) {
        val c = card(page, getString(R.string.sec_subs))
        hint(c, getString(R.string.subs_hint))
        c.addView(label(getString(R.string.areas_saved)))
        areaSp = Spinner(this); c.addView(areaSp)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val wl = { LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(4) } }
        row.addView(smallButton("➕ " + getString(R.string.area_add), cGreen) {
            val list = Areas.ensure(this, prefs)
            val cur = list[Areas.index(prefs, list.size)]
            list.add(Areas.Area(Areas.nextName(this, list), cur.l, cur.t, cur.r, cur.b, cur.mode))
            Areas.save(prefs, list); Areas.apply(prefs, list, list.size - 1)
            refreshAreas(); Toast.makeText(this, getString(R.string.area_added), Toast.LENGTH_LONG).show()
        }, wl())
        row.addView(smallButton("✏ " + getString(R.string.area_rename), cPrimary) {
            val list = Areas.ensure(this, prefs); val i = Areas.index(prefs, list.size)
            val et = EditText(this).apply { setText(list[i].name); setSelectAllOnFocus(true) }
            AlertDialog.Builder(this).setTitle(getString(R.string.area_rename)).setView(et)
                .setPositiveButton(getString(R.string.ok_btn)) { _, _ ->
                    val n = et.text.toString().trim().take(60)
                    if (n.isNotEmpty()) { list[i].name = n; Areas.save(prefs, list); refreshAreas() }
                }.setNegativeButton(getString(R.string.cancel_btn), null).show()
        }, wl())
        row.addView(smallButton("🗑 " + getString(R.string.area_delete), cRed) {
            val list = Areas.ensure(this, prefs); val i = Areas.index(prefs, list.size)
            if (list.size <= 1) Toast.makeText(this, getString(R.string.area_keep_one), Toast.LENGTH_LONG).show()
            else AlertDialog.Builder(this).setMessage(getString(R.string.area_delete_q, list[i].name))
                .setPositiveButton(getString(R.string.ok_btn)) { _, _ ->
                    list.removeAt(i); Areas.save(prefs, list); Areas.apply(prefs, list, (i - 1).coerceAtLeast(0)); refreshAreas()
                }.setNegativeButton(getString(R.string.cancel_btn), null).show()
        }, wl())
        c.addView(row, lp(8))
        c.addView(smallButton("🎯 " + getString(R.string.area_repick), cOrange) {
            AlertDialog.Builder(this).setMessage(getString(R.string.area_hint)).setPositiveButton(getString(R.string.close_btn), null).show()
        }, lp(6))
        onSelected(areaSp) { pos ->
            if (!areaRefreshing && pos != Areas.index(prefs, areaList.size)) { Areas.apply(prefs, areaList, pos); refreshModes() }
        }

        c.addView(label(getString(R.string.mode_title)))
        modeGroup = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        for (m in Areas.MODES) {
            modeGroup.addView(RadioButton(this).apply {
                id = View.generateViewId(); tag = m; text = getString(Areas.modeRes(m)); textSize = 15f; setTextColor(cText)
            })
        }
        modeGroup.setOnCheckedChangeListener { g, id ->
            if (areaRefreshing) return@setOnCheckedChangeListener
            val rb = g.findViewById<RadioButton>(id) ?: return@setOnCheckedChangeListener
            val m = rb.tag as? String ?: return@setOnCheckedChangeListener
            Areas.setMode(this, prefs, m)
            areaList = Areas.load(prefs)
        }
        c.addView(modeGroup)
        hint(c, getString(R.string.mode_hint))

        val f = card(page, getString(R.string.sec_font))
        seek(f, R.string.ov_font_lbl, "ovfont", 50, 250, 100, 5, R.string.h_ovfont)

        val lg = card(page, getString(R.string.lag_section))
        hint(lg, getString(R.string.lag_hint))
        lg.addView(label(getString(R.string.lag_action_lbl)))
        val keys = listOf("ask", "faster", "pause", "none")
        val names = listOf(R.string.lag_ask, R.string.lag_faster_auto, R.string.lag_pause_auto, R.string.lag_none).map { getString(it) }
        val lsp = Spinner(this)
        lsp.adapter = themedAdapter(names)
        lsp.setSelection(keys.indexOf(prefs.getString("lag", "ask")).coerceAtLeast(0))
        onSelected(lsp) { pos -> prefs.edit().putString("lag", keys[pos]).apply() }
        lg.addView(lsp)
        refreshAreas()
    }

    private fun beginCapture(m: String) {
        mode = m
        prefs.edit().putString("ocr", LANGS[ocrSp.selectedItemPosition].code)
            .putString("tts", LANGS[ttsSp.selectedItemPosition].code).apply()
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        else startCapture()
    }

    private fun startCapture() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        projLauncher.launch(mpm.createScreenCaptureIntent())
    }

    override fun onResume() { super.onResume(); if (::regionTv.isInitialized) updateRegionInfo(); if (::areaSp.isInitialized) refreshAreas() }

    override fun onDestroy() {
        try { tts?.shutdown() } catch (_: Exception) {}
        super.onDestroy()
    }
}
