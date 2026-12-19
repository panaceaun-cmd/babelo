package com.babelo.app

import android.app.Activity
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import kotlinx.coroutines.runBlocking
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
    private var probe: TextToSpeech? = null
    private var sysVoices: List<Voice> = emptyList()
    private var voiceIds: List<String> = emptyList()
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
    private var btnN = 0
    private fun btn(t: String, a: () -> Unit) = Button(this).apply {
        text = t; setOnClickListener { a() }
        Pill.style(this, if (t.startsWith("Полное закрытие")) Pill.NAVY else btnN++ % 5)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = (10 * resources.displayMetrics.density).toInt() }
    }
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
        p.edit().putBoolean("closed", false).apply()                    // opening Super Translation Panacea wakes everything up again
        GestureService.instance?.refresh()
        if (p.getBoolean("bubble", false)) FloatingButton.show(this)
        val names = langs.keys.toList()
        val targets = names.drop(1).filter { langs[it] in ModelStore.VOICES }

        val src = spinnerOf(names, names.indexOf(p.getString("src", "Авто")))
        val dst = spinnerOf(targets, targets.indexOf(p.getString("dst", "Русский")))
        val wh = spinnerOf(whisperLabels.keys.toList(), whisperLabels.values.indexOf(Cfg.whisper(this)))
        val voice = spinnerOf(listOf("—"), 0)
        var voiceLang = ""
        fun fillVoices() {
            val code = langs[dst.selectedItem as String] ?: "ru"
            voiceLang = code
            val labels = ArrayList<String>(); val ids = ArrayList<String>()
            labels += "Системный голос телефона (по умолчанию, надёжнее)"; ids += "sys"
            sysVoices.filter { it.locale.language == code }.forEach { labels += "Системный: " + it.name; ids += "sys:" + it.name }
            (ModelStore.VOICES[code] ?: emptyList()).forEach { labels += "Piper (экспериментально): " + it.label; ids += it.id }
            voiceIds = ids
            voice.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
            voice.setSelection(ids.indexOf(Cfg.voiceId(this, code) ?: ids[0]).coerceAtLeast(0))
        }
        src.onPick { i -> p.edit().putString("src", names[i]).also { e -> langs[names[i]]?.let { e.putString("src_code", it) } ?: e.remove("src_code") }.apply() }
        dst.onPick { i ->
            p.edit().putString("dst", targets[i]).putString("dst_code", langs[targets[i]]).apply(); fillVoices()
        }
        wh.onPick { i -> p.edit().putString("whisper", whisperLabels.values.toList()[i]).apply() }
        voice.onPick { i -> voiceIds.getOrNull(i)?.let { p.edit().putString("voice_$voiceLang", it).apply() } }

        val dubSp = spinnerOf(listOf("Медиа (оригинал слышно вместе с переводом)", "Будильник (оригинал полностью заглушается) — рекомендую",
            "Связь (оригинал заглушается)"), Cfg.dubChannel(this))
        dubSp.onPick { i -> p.edit().putInt("dub_ch", i).apply() }
        val modeKeys = listOf("continuous", "interrupted")
        val modeSp = spinnerOf(listOf("Непрерывный: сначала подгрузка, потом только перевод",
            "Прерывистый: оригинал, потом тот же отрывок с переводом"), modeKeys.indexOf(Cfg.mode(this)))
        modeSp.onPick { i -> p.edit().putString("mode", modeKeys[i]).apply() }
        val subKeys = listOf("off", "translated", "original", "both")
        val subSp = spinnerOf(listOf("Не показывать субтитры", "Переведённые субтитры", "Субтитры на языке оригинала",
            "Перевод и оригинал вместе"), subKeys.indexOf(Cfg.subs(this)))
        subSp.onPick { i -> p.edit().putString("subs", subKeys[i]).apply() }
        val status = TextView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(48, 96, 48, 48)
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL
                addView(ImageView(this@MainActivity).apply { setImageResource(R.drawable.babelo_banner); adjustViewBounds = true; scaleType = ImageView.ScaleType.FIT_CENTER },
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                addView(TextView(this@MainActivity).apply {                    // ✕ top right: minimise the app
                    text = "✕"; textSize = 28f; setPadding(32, 8, 8, 8)
                    setOnClickListener { moveTaskToBack(true) }
                })
            })
            this@MainActivity.info = TextView(this@MainActivity).also { addView(it) }
            addView(btn("Полное закрытие программы") { FullClose.run(this@MainActivity); finishAndRemoveTask() })
            val upd = TextView(this@MainActivity)
            addView(btn("Обновить приложение (сборка ${Updater.current(this@MainActivity)})") { Updater.run(this@MainActivity) { t -> upd.text = t } })
            addView(upd)
            addView(tv("Язык оригинала")); addView(src)
            addView(tv("Перевод на")); addView(dst)
            addView(tv("Голос озвучки")); addView(voice)
            addView(tv("Распознавание речи (модель)")); addView(wh)
            addView(tv("Звук озвучки (если тишина — попробуйте другой)")); addView(dubSp)
            addView(tv("Режим перевода")); addView(modeSp)
            addView(tv("Субтитры")); addView(subSp)
            addView(slider("Прерывистый: пауза между фразой и переводом", 0, 10, "pause_s", 2) { "$it с" })
            addView(slider("Прерывистый: сколько раз повторить (оригинал и перевод)", 1, 10, "repeats", 1) { "$it" })
            addView(slider("Непрерывный: длина отрезка подгрузки вперёд (1–180)", 1, 180, "sync_sec", 60) { "$it с" })
            addView(slider("Потоки распознавания (больше — быстрее, но жарче и тяжелее)", 2, 8, "threads", 4) { "$it" })
            addView(slider("Слушать фразу не дольше", 2, 15, "phrase_sec", 5) { "$it с" })
            addView(slider("Размер шрифта субтитров", 12, 48, "sub_size", 20) { "$it" })
            addView(slider("Пауза, после которой фраза считается законченной", 200, 1000, "pause_ms", 400) { "$it мс" })
            addView(slider("Скорость озвучки", 70, 150, "speed_pct", 100) { "$it %" })
            addView(slider("Громкость перевода", 10, 200, "dub_vol", 100) { "$it %" })

            addView(tv("— Запуск перевода —"))
            addView(btn("Добавить плитку «Super Translation Panacea» в быстрые настройки (без задержки касаний)") {
                if (Build.VERSION.SDK_INT >= 33) {
                    runCatching {
                        getSystemService(StatusBarManager::class.java).requestAddTileService(
                            ComponentName(this@MainActivity, BabeloTile::class.java), "Super Translation Panacea",
                            Icon.createWithResource(this@MainActivity, R.drawable.ic_tile), mainExecutor) { _ -> }
                    }
                } else Toast.makeText(this@MainActivity, "Потяните шторку вниз → ✎ → перетащите плитку Super Translation Panacea", Toast.LENGTH_LONG).show()
            })
            addView(Switch(this@MainActivity).apply {
                text = "Проверять обновления при открытии приложения"
                isChecked = p.getBoolean("auto_update", true)
                setOnCheckedChangeListener { _, c -> p.edit().putBoolean("auto_update", c).apply() }
            })
            addView(Switch(this@MainActivity).apply {
                text = "Видео ждёт, пока фраза договорит (если голос не успевает, фраза не обрывается)"
                isChecked = p.getBoolean("pause_speech", false)
                setOnCheckedChangeListener { _, c -> p.edit().putBoolean("pause_speech", c).apply() }
            })
            addView(Switch(this@MainActivity).apply {
                text = "Оставлять звуки видео (музыку, шум), когда никто не говорит (нужен звук озвучки «будильник» или «связь»)"
                isChecked = p.getBoolean("atmosphere", true)
                setOnCheckedChangeListener { _, c -> p.edit().putBoolean("atmosphere", c).apply() }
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
                text = "Ставить видео на паузу на время перевода (для радио и прямых эфиров выключите)"
                isChecked = Cfg.pauseVideo(this@MainActivity)
                setOnCheckedChangeListener { _, c -> p.edit().putBoolean("pause_video", c).apply() }
            })
            addView(Switch(this@MainActivity).apply {
                text = "Не переспрашивать разрешение на захват звука (в шторке остаётся тихое уведомление «Super Translation Panacea готов»)"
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
                        runOnUiThread { status.text = "Загрузка языкового пакета перевода…" }
                        runBlocking { MlKitTranslator().prepare(Cfg.sourceLang(this@MainActivity) ?: "en", t) }
                        runOnUiThread { status.text = "Модели готовы ✓" }
                    } catch (e: Exception) { runOnUiThread { status.text = "Ошибка загрузки: ${e.message}. Нажмите ещё раз." } }
                }.start()
            })
            addView(status)
            addView(btn("Проверить голос (произнести тестовую фразу)") {
                val t = langs[dst.selectedItem as String] ?: "ru"
                status.text = "Проверка голоса…"
                Thread {
                    val msg = try { runBlocking { VoiceTest.run(applicationContext, t) } }
                              catch (e: Throwable) { "Ошибка: ${e.javaClass.simpleName}: ${e.message}" }
                    runOnUiThread { status.text = msg }
                }.start()
            })
            addView(btn("4. Разрешить захват звука и показать кнопку") {
                if (p.getBoolean("bubble", false)) FloatingButton.show(this@MainActivity)
                askConsent()
            })
        }
        setContentView(ScrollView(this).apply { addView(root, ViewGroup.LayoutParams(-1, -2)) })
        fillVoices()
        probe = TextToSpeech(this) { st ->
            if (st == TextToSpeech.SUCCESS) {
                sysVoices = runCatching { probe?.voices?.filter { !it.features.contains("notInstalled") }?.sortedBy { it.name } }.getOrNull() ?: emptyList()
                runOnUiThread { fillVoices() }
            }
        }
    }

    override fun onDestroy() { probe?.shutdown(); super.onDestroy() }

    private var updChecked = false
    override fun onResume() {
        super.onResume(); refreshInfo()
        if (!updChecked && p.getBoolean("auto_update", true)) { updChecked = true; Updater.autoCheck(this) }   // один раз за запуск
    }

    private fun refreshInfo() {
        if (!::info.isInitialized) return
        val on = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            ?.contains(packageName) == true
        val nl = Settings.Secure.getString(contentResolver, "enabled_notification_listeners")?.contains(packageName) == true
        info.text = "Служба Super Translation Panacea: " + (if (on) "включена" else "ВЫКЛЮЧЕНА — нужна только для жеста") +
            "\nДоступ к уведомлениям: " + (if (nl) "включён" else "ВЫКЛЮЧЕН — без него нет синхронного перевода, паузы и перемотки") +
            "\nЖест: " + p.getString("gesture_status", "—") +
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
            if (intent.getBooleanExtra("consent", false))
                startForegroundService(Intent(this, TranslateService::class.java).setAction(TranslateService.ACTION_START))
        }
        if (intent.getBooleanExtra("consent", false)) finish()
    }
}
