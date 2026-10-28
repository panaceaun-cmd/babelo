package com.babelo.app

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.provider.Settings
import android.view.ViewGroup
import android.widget.*

/** Settings screen (languages + permissions). Also re-requests capture consent (Android 14+: one-time token). */
class MainActivity : Activity() {
    private lateinit var info: TextView
    private val langs = linkedMapOf("Авто" to null, "English" to "en", "Русский" to "ru", "Español" to "es",
        "Deutsch" to "de", "Français" to "fr", "中文" to "zh", "日本語" to "ja", "العربية" to "ar", "हिन्दी" to "hi",
        "Português" to "pt", "Türkçe" to "tr", "Українська" to "uk")

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        if (intent.getBooleanExtra("consent", false)) { askConsent(); return }
        requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO, android.Manifest.permission.POST_NOTIFICATIONS), 2)
        val p = getSharedPreferences("b", MODE_PRIVATE)
        val names = langs.keys.toList()
        fun spinner(title: String, items: List<String>, key: String, def: String): Spinner {
            val sp = Spinner(this).apply { adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, items) }
            sp.setSelection(items.indexOf(p.getString(key, def)).coerceAtLeast(0)); return sp
        }
        val src = spinner("Язык оригинала", names, "src", "Авто")
        val dst = spinner("Перевод на", names.drop(1).filter { langs[it] in ModelStore.VOICES }, "dst", "Русский")
        fun btn(t: String, a: () -> Unit) = Button(this).apply { text = t; setOnClickListener { a() } }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(48, 96, 48, 48)
            addView(TextView(this@MainActivity).apply { text = "Babelo"; textSize = 28f })
            this@MainActivity.info = TextView(this@MainActivity).also { addView(it) }
            addView(TextView(this@MainActivity).apply { text = "Язык оригинала" }); addView(src)
            addView(TextView(this@MainActivity).apply { text = "Перевод на" }); addView(dst)
            addView(Switch(this@MainActivity).apply {
                text = "Жест: 3 пальца прижать и держать 0,6 с (экспериментально, по умолчанию выключен)"
                isChecked = p.getBoolean("gesture", false)
                setOnCheckedChangeListener { _, c -> p.edit().putBoolean("gesture", c).apply() }
            })
            addView(Switch(this@MainActivity).apply {
                text = "Показывать кнопку 🌐 на экране (запасной способ, по умолчанию выключена)"
                isChecked = p.getBoolean("bubble", false)
                setOnCheckedChangeListener { _, c ->
                    p.edit().putBoolean("bubble", c).apply()
                    if (c) FloatingButton.show(this@MainActivity) else FloatingButton.hide(this@MainActivity)
                }
            })
            addView(btn("1. Поверх других окон") { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)) })
            addView(btn("2. Специальные возможности (жест)") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) })
            addView(btn("3. Доступ к уведомлениям (управление плеером)") { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) })
            val status = TextView(this@MainActivity)
            addView(btn("0. Скачать модели (Wi‑Fi, ~450 МБ, один раз)") {
                val t = langs[dst.selectedItem as String] ?: "ru"
                Thread {
                    try {
                        ModelStore.download(this@MainActivity, t) { pr, lbl -> runOnUiThread { status.text = "Загрузка: $pr% — $lbl" } }
                        runOnUiThread { status.text = "Модели готовы ✓" }
                    } catch (e: Exception) { runOnUiThread { status.text = "Ошибка загрузки: ${e.message}. Нажмите ещё раз." } }
                }.start()
            })
            addView(status)
            addView(btn("4. Сохранить и разрешить захват звука") {
                p.edit().putString("src", src.selectedItem as String).putString("dst", dst.selectedItem as String).apply()
                TranslateService.sourceLang = langs[src.selectedItem as String]
                TranslateService.targetLang = langs[dst.selectedItem as String] ?: "ru"
                if (p.getBoolean("bubble", false)) FloatingButton.show(this@MainActivity)
                askConsent()
            })
            addView(TextView(this@MainActivity).apply { text = "\nЖест: прижмите три пальца к экрану и держите неподвижно 0,6 с — телефон завибрирует. Повторите, чтобы выключить. Запасной способ: кнопка 🌐." })
        }
        setContentView(ScrollView(this).apply { addView(root, ViewGroup.LayoutParams(-1, -2)) })
    }

    override fun onResume() { super.onResume(); refreshInfo() }

    private fun refreshInfo() {
        if (!::info.isInitialized) return
        val p = getSharedPreferences("b", MODE_PRIVATE)
        val on = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            ?.contains(packageName) == true
        info.text = "Служба Babelo: " + (if (on) "включена" else "ВЫКЛЮЧЕНА — включите в Специальных возможностях") +
            "\nЖест: " + p.getString("gesture_status", "—") +
            "\nПоследняя ошибка: " + p.getString("last_error", "нет")
    }

    private fun askConsent() =
        startActivityForResult(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent(), 1)

    override fun onActivityResult(rq: Int, rc: Int, d: Intent?) {
        if (rc == RESULT_OK) {
            TranslateService.projectionCode = rc; TranslateService.projectionData = d
            if (intent.getBooleanExtra("consent", false))
                startForegroundService(Intent(this, TranslateService::class.java).setAction(TranslateService.ACTION_TOGGLE))
        }
        if (intent.getBooleanExtra("consent", false)) finish()
    }
}
