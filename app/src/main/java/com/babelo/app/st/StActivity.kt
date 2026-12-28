package com.babelo.app.st

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.babelo.app.Launcher
import com.babelo.app.Pill
import com.babelo.app.R
import com.babelo.app.sv.LANGS
import com.babelo.app.sv.uiCode
import com.babelo.app.sv.wrapUi

/** Menu of ScreenTranslator: which languages are on the screen, what to translate into, start. */
class StActivity : ComponentActivity() {
    private val prefs by lazy { getSharedPreferences("cfg", Context.MODE_PRIVATE) }
    private lateinit var sp: List<Spinner>
    private lateinit var dstSp: Spinner
    private lateinit var liveCb: CheckBox
    private lateinit var offCb: CheckBox

    override fun attachBaseContext(newBase: Context) { super.attachBaseContext(wrapUi(newBase)) }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private val projLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == RESULT_OK && r.data != null) {
            startForegroundService(Intent(this, ScreenTranslatorService::class.java).putExtra("code", r.resultCode).putExtra("data", r.data))
            Toast.makeText(this, "ScreenTranslator включён: кнопки вверху экрана", Toast.LENGTH_LONG).show()
            moveTaskToBack(true); finish()
        } else finish()
    }
    private val notifLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { askProjection() }

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        try { create() } catch (e: Throwable) { com.babelo.app.ErrorScreen.show(this, "ScreenTranslator", e) }
    }

    private fun create() {
        if (intent.getBooleanExtra("direct", false)) {                 // click on the banner: straight to the two buttons on the screen
            setContentView(android.view.View(this))
            start(); return                                            // если захват уже держится — start() просто покажет панель, без вопроса системы
        }
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(10), dp(14), dp(14)); setBackgroundColor(Color.rgb(12, 20, 44)) }
        root.addView(ImageView(this).apply { setImageResource(R.drawable.st_banner); adjustViewBounds = true; scaleType = ImageView.ScaleType.FIT_CENTER },
            LinearLayout.LayoutParams(-1, -2))
        fun label(t: String, bold: Boolean = false, size: Float = 14f, col: Int = Color.WHITE) = TextView(this).apply {
            text = t; textSize = size; setTextColor(col); if (bold) typeface = Typeface.DEFAULT_BOLD; setPadding(0, dp(10), 0, dp(2)) }
        root.addView(label("Перевод всего текста: 📷 фото с камеры или из галереи, либо панель вверху экрана — «Распознать» (снимок экрана) и «Перевод» (живой, поверх любого приложения). Распознавание — на телефоне, перевод — Google, без интернета — встроенный.", false, 13f, Color.rgb(170, 190, 235)))
        root.addView(label("Языки текста на экране (до трёх)", true))
        val names = LANGS.map { it.name }
        val sps = ArrayList<Spinner>()
        for (i in 0 until 3) {
            val sp = Spinner(this)
            val items = (if (i == 2 || i == 1) listOf("—") else emptyList()) + names
            sp.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, items)
            val saved = prefs.getString("st_l${i + 1}", if (i == 0) "en" else if (i == 1) "es" else "") ?: ""
            val idx = LANGS.indexOfFirst { it.code == saved }
            sp.setSelection(if (idx >= 0) idx + (if (i == 0) 0 else 1) else 0)
            sps.add(sp); root.addView(sp)
        }
        sp = sps
        root.addView(label("Переводить на", true))
        dstSp = Spinner(this).apply { adapter = ArrayAdapter(this@StActivity, android.R.layout.simple_spinner_dropdown_item, names)
            val c = prefs.getString("st_dst", "").let { if (it.isNullOrEmpty()) uiCode(this@StActivity) else it }
            setSelection(LANGS.indexOfFirst { it.code == c }.coerceAtLeast(0)) }
        root.addView(dstSp)
        liveCb = CheckBox(this).apply { text = "Сразу включить живой перевод"; setTextColor(Color.WHITE); isChecked = prefs.getBoolean("st_live", false) }
        root.addView(liveCb)
        offCb = CheckBox(this).apply { text = "Сначала встроенный офлайн-переводчик (без интернета), Google — запасной"; setTextColor(Color.WHITE); isChecked = prefs.getBoolean("st_offline_first", true) }
        root.addView(offCb)
        root.addView(label("Офлайн-перевод работает между 59 языками (через английский). Модели выбранных языков скачиваются один раз при запуске (около 30 МБ на язык) и дальше работают без интернета.", false, 12f, Color.rgb(170, 190, 235)))
        fun btn(t: String, idx: Int, f: () -> Unit) = Button(this).apply { text = t; isAllCaps = false; textSize = 16f; Pill.style(this, idx); setOnClickListener { f() }
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) } }
        root.addView(btn("📷 Сфотографировать текст и перевести", 1) { save(); startActivity(Intent(this, PhotoActivity::class.java).putExtra("camera", true)) })
        root.addView(btn("🖼 Перевести фото из галереи", 0) { save(); startActivity(Intent(this, PhotoActivity::class.java).putExtra("gallery", true)) })
        root.addView(btn("▶ Запустить панель на экране (маленькое меню вверху: Перевод, Распознать, 📷, Меню)", 1) { save(); start() })
        root.addView(btn("◀ Назад в меню 4 программ", 5) { finish(); Launcher.show(applicationContext) })
        root.addView(btn("✖ Полное закрытие программы", 4) { com.babelo.app.FullClose.run(applicationContext); finishAndRemoveTask() })
        if (ScreenTranslatorService.active)
            root.addView(btn("✖ Выключить ScreenTranslator", 4) {
                startService(Intent(this, ScreenTranslatorService::class.java).setAction("STOP")); Toast.makeText(this, "Выключено", Toast.LENGTH_SHORT).show() })
        root.addView(label("Журнал (что делал ScreenTranslator в последний раз)", true))
        val logTv = TextView(this).apply { text = StLog.text(this@StActivity).ifEmpty { "пока пусто" }; textSize = 11f; setTextColor(Color.rgb(190, 205, 240)); setTextIsSelectable(true) }
        root.addView(logTv)
        root.addView(btn("📋 Скопировать журнал", 0) {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("log", StLog.text(this)))
            Toast.makeText(this, "Журнал скопирован — пришлите его мне", Toast.LENGTH_SHORT).show() })
        setContentView(ScrollView(this).apply { isFillViewport = true; setBackgroundColor(Color.rgb(12, 20, 44)); addView(root) })
    }

    private fun save() {
        if (!::sp.isInitialized) return
        val e = prefs.edit()
        for (i in 0 until 3) {
            val pos = sp[i].selectedItemPosition - (if (i == 0) 0 else 1)
            e.putString("st_l${i + 1}", if (pos >= 0 && pos < LANGS.size) LANGS[pos].code else "")
        }
        e.putString("st_dst", LANGS[dstSp.selectedItemPosition].code).putBoolean("st_live", liveCb.isChecked).putBoolean("st_offline_first", offCb.isChecked).apply()
    }

    private fun start() {
        if (ScreenTranslatorService.active) {    // захват экрана уже разрешён и держится: просто показать панель, без вопросов
            startService(Intent(this, ScreenTranslatorService::class.java).setAction("WAKE")); finish(); return
        }
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Разрешите показ поверх других окон для Super Translation Panacea", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))); finish(); return
        }
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) else askProjection()
    }

    private fun askProjection() {
        projLauncher.launch(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent())
    }
}
