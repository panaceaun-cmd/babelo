package com.babelo.app

import android.app.Activity
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.drawable.Icon
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.*

/** Settings screen. Everything is saved instantly. Also re-requests capture consent (Android 14+: one-time token). */
class MainActivity : Activity() {
    private lateinit var info: TextView
    private lateinit var p: SharedPreferences
    private val langs = linkedMapOf("Авто" to null, "English" to "en", "Русский" to "ru", "Español" to "es",
        "Deutsch" to "de", "Français" to "fr", "中文" to "zh", "日本語" to "ja", "العربية" to "ar", "हिन्दी" to "hi",
        "Português" to "pt", "Türkçe" to "tr", "Українська" to "uk")
    private val whisperLabels = linkedMapOf("tiny — самая быстрая, грубее" to "tiny", "base — быстрая" to "base",
        "small — точнее, но медленнее" to "small")

    private fun Spinner.onPick(f: (Int) -> Unit) {
        onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(a: AdapterView<*>?, v: View?, pos: Int, id: Long) = f(pos)
            override fun onNothingSelected(a: AdapterView<*>?) {}
        }
    }
    private fun spinnerOf(items: List<String>, sel: Int) = Spinner(this).apply {
        adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, items); setSelection(sel.coerceAtLeast(0))
    }
    private fun tv(t: String) = TextView(this).apply { text = t; setPadding(0, 24, 0, 0) }
    private fun btn(t: String, a: () -> Unit) = Button(this).apply { text = t; setOnClickListener { a() } }
    private fun slider(label: String, min: Int, max: Int, key: String, def: Int, fmt: (Int) -> String): LinearLayout {
        val cur = p.getInt(key, def)
        val t = TextView(this).apply { text = label + ": " + fmt(cur); setPadding(0, 24, 0, 0) }
        val sb = SeekBar(this).apply {
            this.max = max - min; progress = cur - min
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, v: Int, u: Boolean) {
                    val x = v + min; t.text = label + ": " + fmt(x); p.edit().putInt(key, x).apply()
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }
        return LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(t); addView(sb) }
    }

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        if (intent.getBooleanExtra("consent", false)) { askConsent(); return }
        requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO, android.Manifest.permission.POST_NOTIFICATIONS), 2)
        p = Cfg.p(this)
        val names = langs.keys.toList()
        val targets = names.drop(1).filter { langs[it] in ModelStore.VOICES }

        val src = spinnerOf(names, names.indexOf(p.getString("src", "Авто")))
        val dst = spinnerOf(targets, targets.indexOf(p.getString("dst", "Русский")))
        val wh = spinnerOf(whisperLabels.keys.toList(), whisperLabels.values.indexOf(Cfg.whisper(this)))
        val voice = spinnerOf(listOf("—"), 0)
        var voiceLang = ""
        fun fillVoices() {
            val code = langs[dst.selectedItem as String] ?: "ru"
            val list = ModelStore.VOICES[code] ?: return
            voiceLang = code
            voice.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, list.map { it.label })
            voice.setSelection(list.indexOfFirst { it.id == Cfg.voiceId(this, code) }.coerceAtLeast(0))
        }
        src.onPick { i -> p.edit().putString("src", names[i]).also { e -> langs[names[i]]?.let { e.putString("src_code", it) } ?: e.remove("src_code") }.apply() }
        dst.onPick { i ->
            p.edit().putString("dst", targets[i]).putString("dst_code", langs[targets[i]]).apply(); fillVoices()
        }
        wh.onPick { i -> p.edit().putString("whisper", whisperLabels.values.toList()[i]).apply() }
        voice.onPick { i -> ModelStore.VOICES[voiceLang]?.getOrNull(i)?.let { p.edit().putString("voice_$voiceLang", it.id).apply() } }

        val dubSp = spinnerOf(listOf("Медиа (громкость медиа) — рекомендую", "Будильник (оригинал глушится, громкость будильника)",
            "Связь (громкость звонка)"), Cfg.dubChannel(this))
        dubSp.onPick { i -> p.edit().putInt("dub_ch", i).apply() }
        val status = TextView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(48, 96, 48, 48)
            addView(TextView(this@MainActivity).apply { text = "Babelo"; textSize = 28f })
            this@MainActivity.info = TextView(this@MainActivity).also { addView(it) }
            addView(tv("Язык оригинала")); addView(src)
            addView(tv("Перевод на")); addView(dst)
            addView(tv("Голос озвучки")); addView(voice)
            addView(tv("Распознавание речи (модель)")); addView(wh)
            addView(tv("Звук озвучки (если тишина — попробуйте другой)")); addView(dubSp)
            addView(slider("Слушать фразу не дольше", 2, 15, "phrase_sec", 5) { "$it с" })
            addView(slider("Пауза, после которой фраза считается законченной", 200, 1000, "pause_ms", 400) { "$it мс" })
            addView(slider("Скорость озвучки", 70, 150, "speed_pct", 100) { "$it %" })

            addView(tv("— Запуск перевода —"))
            addView(btn("Добавить плитку «Babelo» в быстрые настройки (без задержки касаний)") {
                if (Build.VERSION.SDK_INT >= 33) {
                    runCatching {
                        getSystemService(StatusBarManager::class.java).requestAddTileService(
                            ComponentName(this@MainActivity, BabeloTile::class.java), "Babelo",
                            Icon.createWithResource(this@MainActivity, R.drawable.ic_tile), mainExecutor) { _ -> }
                    }
                } else Toast.makeText(this@MainActivity, "Потяните шторку вниз → ✎ → перетащите плитку Babelo", Toast.LENGTH_LONG).show()
            })
            addView(Switch(this@MainActivity).apply {
                text = "Жест: 3 пальца прижать и держать 0,6 с (включается только пока играет звук; по умолчанию выключен)"
                isChecked = p.getBoolean("gesture", false)
                setOnCheckedChangeListener { _, c -> p.edit().putBoolean("gesture", c).apply() }
            })
            addView(slider("Жест: время на постановку трёх пальцев", 40, 200, "gwin", 80) { "$it мс" })
            addView(Switch(this@MainActivity).apply {
                text = "Показывать кнопку 🌐 на экране (запасной способ, по умолчанию выключена)"
                isChecked = p.getBoolean("bubble", false)
                setOnCheckedChangeListener { _, c ->
                    p.edit().putBoolean("bubble", c).apply()
                    if (c) FloatingButton.show(this@MainActivity) else FloatingButton.hide(this@MainActivity)
                }
            })

            addView(Switch(this@MainActivity).apply {
                text = "Не переспрашивать разрешение на захват звука (в шторке остаётся тихое уведомление «Babelo готов»)"
                isChecked = Cfg.keepReady(this@MainActivity)
                setOnCheckedChangeListener { _, c -> p.edit().putBoolean("keep_ready", c).apply() }
            })
            addView(tv("— Настройка (один раз) —"))
            addView(btn("1. Поверх других окон") { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)) })
            addView(btn("2. Специальные возможности (жест)") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) })
            addView(btn("3. Доступ к уведомлениям (управление плеером)") { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) })
            addView(btn("0. Скачать модели (Wi‑Fi, один раз; после смены голоса или модели нажать снова)") {
                val t = langs[dst.selectedItem as String] ?: "ru"
                Thread {
                    try {
                        ModelStore.download(this@MainActivity, t) { pr, lbl -> runOnUiThread { status.text = "Загрузка: $pr% — $lbl" } }
                        runOnUiThread { status.text = "Модели готовы ✓" }
                    } catch (e: Exception) { runOnUiThread { status.text = "Ошибка загрузки: ${e.message}. Нажмите ещё раз." } }
                }.start()
            })
            addView(status)
            addView(btn("Полностью выключить Babelo (забыть разрешение на захват)") { Toggle.quit(this@MainActivity) })
            addView(btn("4. Разрешить захват звука и показать кнопку") {
                if (p.getBoolean("bubble", false)) FloatingButton.show(this@MainActivity)
                askConsent()
            })
        }
        setContentView(ScrollView(this).apply { addView(root, ViewGroup.LayoutParams(-1, -2)) })
        fillVoices()
    }

    override fun onResume() { super.onResume(); refreshInfo() }

    private fun refreshInfo() {
        if (!::info.isInitialized) return
        val on = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            ?.contains(packageName) == true
        info.text = "Служба Babelo: " + (if (on) "включена" else "ВЫКЛЮЧЕНА — нужна только для жеста") +
            "\nЖест: " + p.getString("gesture_status", "—") +
            "\nОзвучка: " + p.getString("dub_info", "ещё не звучала") +
            "\nПоследняя ошибка: " + p.getString("last_error", "нет")
    }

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
            if (intent.getBooleanExtra("consent", false))
                startForegroundService(Intent(this, TranslateService::class.java).setAction(TranslateService.ACTION_START))
        }
        if (intent.getBooleanExtra("consent", false)) finish()
    }
}
