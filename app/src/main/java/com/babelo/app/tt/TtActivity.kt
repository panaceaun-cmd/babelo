package com.babelo.app.tt

import com.babelo.app.Pill
import android.Manifest
import android.app.Activity
import android.animation.Animator
import com.google.android.gms.tasks.Tasks
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Dialog
import android.content.DialogInterface
import android.content.ServiceConnection
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.view.Window
import android.view.animation.LinearInterpolator
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.text.InputType
import android.widget.*
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/** Нейросетевая озвучка (реализация PiperImpl подключается при сборке, если доступна). */
interface NeuralTts {
    fun load(modelDir: String): Boolean
    fun speak(text: String): Float
    fun stop()
    fun release()
    /** Синтез без воспроизведения (для непрерывного перевода): звук, скорость 1.0 — обычная. */
    fun synth(text: String, speed: Float): FloatArray = FloatArray(0)
    fun sampleRate(): Int = 22050
    fun playSamples(samples: FloatArray) { }
}

/** Офлайн-распознавание речи (реализация WhisperImpl подключается при сборке, если доступна). */
interface OfflineAsr {
    fun load(modelDir: String, lang: String, maxLoaded: Int): Boolean
    fun transcribe(samples: FloatArray, lang: String): String
    fun release()
}

class TtActivity : Activity() {
    class Lang(val name: String, val tag: String)
    class Voice(val id: String, val title: String, val model: String)

    private val langs = listOf(
        Lang("русский", "ru-RU"), Lang("английский", "en-US"), Lang("немецкий", "de-DE"),
        Lang("французский", "fr-FR"), Lang("испанский", "es-ES"), Lang("итальянский", "it-IT"),
        Lang("португальский", "pt-BR"), Lang("польский", "pl-PL"), Lang("украинский", "uk-UA"),
        Lang("турецкий", "tr-TR"), Lang("китайский", "zh-CN"), Lang("японский", "ja-JP"),
        Lang("корейский", "ko-KR"), Lang("арабский", "ar-SA")
    )

    // нейросетевые голоса Piper (офлайн)
    private val voicesOld: Map<String, List<Voice>> = mapOf(
        "ru" to listOf(
            Voice("irina", "Ирина (жен.)", "vits-piper-ru_RU-irina-medium"),
            Voice("denis", "Денис (муж.)", "vits-piper-ru_RU-denis-medium"),
            Voice("dmitri", "Дмитрий (муж.)", "vits-piper-ru_RU-dmitri-medium"),
            Voice("ruslan", "Руслан (муж.)", "vits-piper-ru_RU-ruslan-medium")),
        "en" to listOf(
            Voice("lessac", "Lessac (жен.)", "vits-piper-en_US-lessac-medium"),
            Voice("ryan", "Ryan (муж.)", "vits-piper-en_US-ryan-medium")),
        "es" to listOf(Voice("davefx", "DaveFX (муж.)", "vits-piper-es_ES-davefx-medium")),
        "de" to listOf(Voice("thorsten", "Thorsten (муж.)", "vits-piper-de_DE-thorsten-medium")),
        "fr" to listOf(Voice("siwis", "Siwis (жен.)", "vits-piper-fr_FR-siwis-medium"))
    )
    /** Общая база голосов: тот же каталог и те же файлы, что у остальных направлений (ModelStore). */
    private fun voicesFor(key: String): List<Voice> =
        com.babelo.app.ModelStore.voicesFor(key).map { Voice(it.id, it.label, it.archive) }
    private val voices: Map<String, List<Voice>> get() = langs.map { it.tag.substringBefore('-') }.distinct()
        .associateWith { voicesFor(it) }.filterValues { it.isNotEmpty() }
    private val sampleText = mapOf(
        "ru" to "Здравствуйте! Это проверка голоса.", "en" to "Hello! This is a voice test.",
        "es" to "¡Hola! Esto es una prueba de voz.", "de" to "Hallo! Das ist ein Stimmtest.",
        "fr" to "Bonjour ! Ceci est un test de voix.")

    private val TEAL get() = TtTheme.main
    private val DARK get() = TtTheme.deep
    private val LIGHT get() = TtTheme.chip
    private val GOOGLE = "com.google.android.googlequicksearchbox"
    private val GTTS = "com.google.android.tts"
    private val REPO = "pugachej4-sudo/talking-translator-android"
    private val ACTION_INSTALL = "com.babelo.app.tt.INSTALL_RESULT"

    private val prefs: SharedPreferences get() = getSharedPreferences("tt", MODE_PRIVATE)
    private val ui = Handler(Looper.getMainLooper())

    private var topText = ""
    private var botText = ""
    private var lastSide = 0                                    // 0 — оригинал внизу, 1 — оригинал наверху
    private var listeningSide = -1
    private var pendingSide = -1
    private var rec: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var ttsEngine: String? = null
    private var ttsRetry = 0

    private lateinit var topTv: TextView
    private lateinit var botTv: TextView
    private lateinit var micTop: MicView
    private lateinit var micBot: MicView
    private fun micFor(side: Int) = if (side == 0) micBot else micTop
    private lateinit var spSrc: Spinner
    private lateinit var spDst: Spinner
    private lateinit var pb: ProgressBar
    private lateinit var ttsInfo: TextView

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    /** цвет кнопки -> «таблетка» как у Video Translation: зелёная — главная, оранжевая — пауза, красная — удалить, тёмно-синяя — прочее */
    private fun pillOf(c: Int) = when (c) { TEAL -> 1; DARK -> 2; Color.parseColor("#C62828") -> 4; TtTheme.neutral -> 5; else -> 0 }
    private fun src() = langs[spSrc.selectedItemPosition]
    private fun dst() = langs[spDst.selectedItemPosition]

    // ---------------------------------------------------------------- интерфейс
    /** Значки из набора пользователя вместо символов: те же, что в Talking Translator на Windows. */
    private val ttIcons = mapOf("⧉" to "doc", "✎" to "pencil", "★" to "star", "🕘" to "history", "🎓" to "cap", "🎙" to "mic",
        "⚙" to "gear", "⇄" to "refresh", "🔊" to "volume", "✕" to "broom")

    private fun iconView(label: String, w: Int, h: Int, pad: Int): View? {
        val id = resources.getIdentifier("ic_" + (ttIcons[label] ?: return null), "drawable", packageName)
        if (id == 0) return null
        return android.widget.ImageView(this).apply {
            setImageResource(id); scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            setPadding(pad, pad, pad, pad); layoutParams = LinearLayout.LayoutParams(w, h)
        }
    }

    private fun circle(label: String, bg: Int, size: Int, onClick: () -> Unit): View {
        val v = iconView(label, dp(size), dp(size), dp(4))
        if (v != null) {
            (v.layoutParams as LinearLayout.LayoutParams).setMargins(dp(12), dp(6), dp(12), dp(6))
            v.setOnClickListener { onClick() }
            return v
        }
        return TextView(this).apply {
            text = label; textSize = 24f; gravity = Gravity.CENTER; setTextColor(TtTheme.text)
            background = TtTheme.circleBg(bg, ::dp)
            layoutParams = LinearLayout.LayoutParams(dp(size), dp(size)).apply { setMargins(dp(12), dp(6), dp(12), dp(6)) }
            setOnClickListener { onClick() }
        }
    }

    private fun icon(label: String, color: Int, onClick: () -> Unit): View {
        val v = iconView(label, dp(40), dp(40), dp(4))
        if (v != null) { v.setOnClickListener { onClick() }; return v }
        return TextView(this).apply {
            text = label; textSize = 22f; setTextColor(color)
            setPadding(dp(7), dp(8), dp(7), dp(8)); setOnClickListener { onClick() }
        }
    }

    /** Быстрая громкость озвучки: значок (нажатие — выключить/включить) и ползунок 0–100 %. */
    private fun volRow(): View {
        TtVol.set(prefs.getInt("tt_vol", 100) / 100f)
        val pct = TextView(this).apply { textSize = 13f; setTextColor(TtTheme.sub); minWidth = dp(44); gravity = Gravity.END }
        var seek: SeekBar? = null
        var last = prefs.getInt("tt_vol_last", 100).coerceAtLeast(10)
        val ic = icon("🔊", TEAL) {
            val cur = seek?.progress ?: 100
            if (cur > 0) { last = cur; prefs.edit().putInt("tt_vol_last", cur).apply(); seek?.progress = 0 } else seek?.progress = last
        }
        seek = SeekBar(this).apply {
            max = 100; progress = prefs.getInt("tt_vol", 100).coerceIn(0, 100)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            pct.text = if (progress == 0) "выкл" else "$progress%"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    TtVol.set(p / 100f); pct.text = if (p == 0) "выкл" else "$p%"
                    prefs.edit().putInt("tt_vol", p).apply()
                    if (p == 0) { try { tts?.stop() } catch (e: Throwable) { }; try { neural?.stop() } catch (e: Throwable) { } }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        return LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(8), 0, dp(12), 0)
            addView(ic); addView(seek); addView(pct)
        }
    }

    private fun spacer() = View(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) }

    private fun makeSpinner(sel: Int, key: String) = Spinner(this).apply {
        adapter = ArrayAdapter(this@TtActivity, android.R.layout.simple_spinner_dropdown_item, langs.map { it.name })
        // язык восстанавливается по коду (надёжнее номера), запасной вариант — сохранённый номер
        val savedTag = prefs.getString(key + "_tag", null)
        val byTag = if (savedTag != null) langs.indexOfFirst { it.tag == savedTag } else -1
        setSelection((if (byTag >= 0) byTag else prefs.getInt(key, sel)).coerceIn(0, langs.size - 1))
        onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                // commit() — запись сразу, чтобы язык не потерялся, даже если приложение закроют мгновенно
                prefs.edit().putInt(key, pos).putString(key + "_tag", langs[pos].tag).commit()
                runSetup(); ensureModel(langs[pos]); preloadAsr()
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
    }

    companion object {
        @Volatile var inst: TtActivity? = null
        /** «Лекция» идёт — направление работает (значок открывает именно его окно). */
        fun working() = inst?.let { it.lecLive && !it.lecPaused } == true
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        inst = this
        TtTheme.load(prefs)
        setTheme(if (TtTheme.dark) android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar)
        super.onCreate(savedInstanceState)
        window.statusBarColor = TtTheme.bg; window.navigationBarColor = TtTheme.bg
        window.decorView.setBackgroundColor(TtTheme.bg)
        window.decorView.systemUiVisibility = if (TtTheme.dark) 0 else View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        // запись причины вылета (покажем при следующем запуске)
        val oldHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try { File(filesDir, "crash.txt").writeText(android.util.Log.getStackTraceString(e)) } catch (x: Throwable) { }
            oldHandler?.uncaughtException(t, e)
        }
        val inf = IntentFilter(ACTION_INSTALL)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(installReceiver, inf, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(installReceiver, inf)
        thread { runCatching { com.babelo.app.ModelStore.loadCatalog(this) }; runOnUiThread { runCatching { runSetup() } } }   // полный каталог голосов (все языки)
        thread { migrateOldModels() }
        initTts("com.google.android.tts")
        // освободить место: удалить старые офлайн-модели (Vosk, ИИ-перевод)
        thread { File(filesDir, "vosk").deleteRecursively(); File(filesDir, "llm").deleteRecursively() }

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; fitsSystemWindows = true; background = TtTheme.screen() }

        // верхняя половина: перевёрнута на 180° для собеседника
        val micRes = resources.getIdentifier("tt_mic", "drawable", packageName)
        micTop = MicView(this, 84, 54, micRes).apply { setOnClickListener { listen(1) } }
        topTv = TextView(this).apply {
            textSize = 20f; setTextColor(Color.WHITE); gravity = Gravity.CENTER; text = "Собеседник…"
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setOnClickListener { inlineEdit(false) }                      // нажмите на текст — правка прямо на месте
        }
        topScroll = ScrollView(this).apply {                              // весь текст собеседника можно листать
            isFillViewport = true; isVerticalScrollBarEnabled = true
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(topTv)
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            background = TtTheme.panel(::dp); rotation = 180f; setPadding(dp(16), dp(16), dp(16), dp(8))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(topScroll)                                              // текст сверху, а ряд [🔊 микрофон ⧉] — внизу панели собеседника (панель перевёрнута: у него это низ экрана, как у меня)
            addView(LinearLayout(this@TtActivity).apply {
                gravity = Gravity.CENTER
                addView(circle("🔊", LIGHT, 60) { speak(topText, dst()) })
                addView(micTop)
                addView(circle("⧉", LIGHT, 60) { copy(topText) })
            })
        }

        // нижняя половина
        val tools = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(Button(this@TtActivity).apply {                       // назад в меню выбора 4 программ
                text = "◀ Назад"; Pill.style(this, Pill.NAVY); minHeight = dp(38); minimumHeight = dp(38); textSize = 13f
                setPadding(dp(14), 0, dp(14), 0)
                setOnClickListener { com.babelo.app.Launcher.show(applicationContext); finish() }
            })
            addView(spacer())
            addView(icon("🕘", TEAL) { showHist(false) })
            addView(icon("🎓", TEAL) { showLecture() })
            addView(icon("🎙", TEAL) { showDictaphone() })
            addView(icon("✕", TEAL) { clearAll() })                      // метла - в ряду значков
            addView(icon("⚙", TtTheme.sub) { showSettings() })
            addView(Button(this@TtActivity).apply {                       // красная кнопка: полностью закрыть программу
                text = "✖"; Pill.style(this, 4); minHeight = dp(38); minimumHeight = dp(38); minWidth = dp(44); textSize = 14f
                setPadding(dp(10), 0, dp(10), 0)
                setOnClickListener { com.babelo.app.FullClose.run(applicationContext); finishAndRemoveTask() }
            })
        }
        botTv = TextView(this).apply {
            textSize = 18f; setTextColor(TtTheme.text); gravity = Gravity.CENTER; text = "Нажмите микрофон"
            setPadding(dp(16), 0, dp(16), 0)
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setOnClickListener { inlineEdit(true) }
        }
        botScroll = ScrollView(this).apply {                              // весь мой текст можно листать
            isFillViewport = true; isVerticalScrollBarEnabled = true
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(botTv)
        }
        ttsInfo = TextView(this).apply {
            textSize = 12f; setTextColor(TtTheme.sub); gravity = Gravity.CENTER; text = ""
            setPadding(dp(16), 0, dp(16), dp(4))
        }
        pb = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { setMargins(dp(32), 0, dp(32), dp(8)) }
        }
        micBot = MicView(this, 104, 68, micRes).apply { setOnClickListener { listen(0) } }
        val bar = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            addView(circle("🔊", LIGHT, 60) { speak(botText, src()) })
            addView(micBot)
            addView(circle("⧉", LIGHT, 60) { copy(botText) })              // копировать - справа от микрофона
        }
        spSrc = makeSpinner(0, "lang_src")
        spDst = makeSpinner(1, "lang_dst")
        val lp = { LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) }
        val langRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(12), 0, dp(12), dp(12))
            addView(spSrc, lp())
            addView(icon("⇄", TtTheme.sub) { swap() })
            addView(spDst, lp())
        }
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(botScroll); addView(ttsInfo); addView(pb); addView(bar); addView(langRow)
        }
        dupBtn = Button(this@TtActivity).apply {                           // отдельная функция: выключена (серая) — перевод идёт в обычном режиме; включена — зелёная
            isAllCaps = false; textSize = 14f; minHeight = dp(40); minimumHeight = dp(40)
            setOnClickListener { dupToggle() }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { setMargins(dp(8), dp(2), dp(4), dp(4)) }
        }
        val dupSet = Button(this@TtActivity).apply {                       // настройки режима: наушники
            text = "⚙ Наушники"; isAllCaps = false; Pill.style(this, 0); textSize = 13f; minHeight = dp(40); minimumHeight = dp(40)
            setPadding(dp(12), 0, dp(12), 0)
            setOnClickListener { dupEarDialog() }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(dp(4), dp(2), dp(8), dp(4)) }
        }
        dupLabel()
        val band = LinearLayout(this).apply {                              // по центру экрана: ряд значков меню и сразу под ним кнопка «Собеседник»
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            addView(tools)
            addView(LinearLayout(this@TtActivity).apply { gravity = Gravity.CENTER_VERTICAL; addView(dupBtn); addView(dupSet) })
        }
        root.addView(top); root.addView(band); root.addView(bottom)
        TtVol.set(1f); prefs.edit().putInt("tt_vol", 100).apply()          // громкость — боковыми кнопками телефона
        volumeControlStream = android.media.AudioManager.STREAM_MUSIC
        // кнопка в правом верхнем углу: текст собеседника перевёрнут (как сидит напротив) или обычный - как удобнее читать
        top.rotation = if (prefs.getBoolean("flip_top", true)) 180f else 0f
        val flipBtn = (iconView("⇄", dp(44), dp(44), dp(5)) ?: TextView(this).apply { text = "⇅"; textSize = 22f; gravity = Gravity.CENTER }).apply {
            setOnClickListener {
                val f = top.rotation == 0f
                top.animate().rotation(if (f) 180f else 0f).setDuration(220).start()
                prefs.edit().putBoolean("flip_top", f).apply()
                Toast.makeText(this@TtActivity, if (f) "Текст собеседника перевёрнут" else "Текст собеседника обычный", Toast.LENGTH_SHORT).show()
            }
        }
        val sbId = resources.getIdentifier("status_bar_height", "dimen", "android")
        val wrap = FrameLayout(this).apply {
            addView(root, FrameLayout.LayoutParams(-1, -1))
            addView(flipBtn, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.TOP or Gravity.END).apply {
                topMargin = (if (sbId > 0) resources.getDimensionPixelSize(sbId) else dp(24)) + dp(2); rightMargin = dp(6)
            })
        }
        setContentView(wrap)
        mainRoot = wrap
        botText = prefs.getString("last_bot", "") ?: ""
        topText = prefs.getString("last_top", "") ?: ""
        if (botText.isNotEmpty()) botTv.text = botText
        if (topText.isNotEmpty()) topTv.text = topText
        lastSide = prefs.getInt("last_side", 0)
        root.post { runSetup(); autoMaintenance() }
        if (asrOk || parakeetOk) {
            try { bindService(Intent(this, AsrService::class.java), asrConn, Context.BIND_AUTO_CREATE) } catch (e: Throwable) { }
        }
        val cf = File(filesDir, "crash.txt")
        if (cf.exists()) {
            val txt = try { cf.readText().take(1800) } catch (e: Throwable) { "" }
            cf.delete()
            root.post {
                XD(this).setTitle("Приложение закрылось из-за ошибки")
                    .setMessage(txt + "\n\nПришлите этот текст разработчику.")
                    .setPositiveButton("OK", null).show()
            }
        }
    }

    // ---------------------------------------------------------------- распознавание речи
    private var retryLeft = 1
    private var failCount = 0
    private var useDefaultRec = false
    private var dlgSide = 0
    private var dlgA: Lang? = null
    private var dlgB: Lang? = null

    private fun newRecognizer(): SpeechRecognizer {
        if (useDefaultRec) return SpeechRecognizer.createSpeechRecognizer(this)
        val cn = ComponentName("com.google.android.googlequicksearchbox",
            "com.google.android.voicesearch.serviceapi.GoogleRecognitionService")
        return try {
            val found = packageManager.queryIntentServices(
                Intent(RecognitionService.SERVICE_INTERFACE).setComponent(cn), 0).isNotEmpty()
            if (found) SpeechRecognizer.createSpeechRecognizer(this, cn)
            else SpeechRecognizer.createSpeechRecognizer(this)
        } catch (e: Exception) { SpeechRecognizer.createSpeechRecognizer(this) }
    }

    private fun idle() { listeningSide = -1; micBot.text = "🎙"; micTop.text = "🎙" }

    private fun errText(c: Int) = when (c) {
        7 -> "Не расслышал. Нажмите микрофон и говорите сразу, ближе к телефону."
        6 -> "Не услышал речь. Нажмите микрофон и начните говорить."
        1, 2 -> "Нет интернета. Для работы без интернета скачайте офлайн-пакеты: ⋮ → ⚙ → Офлайн: состояние и скачивание."
        3 -> "Ошибка записи звука."
        8 -> "Распознаватель занят, повторите."
        9 -> "Нет разрешения на микрофон."
        12, 13 -> "Служба распознавания не поддерживает этот язык (код $c). Включите системное окно: ⋮ → ⚙ → Распознавание речи."
        else -> "Ошибка распознавания ($c)."
    }

    // ---------- режим «Собеседник»: один раз запоминаем голоса, дальше слушаем без нажатий ----------
    private var dup: Duplex? = null
    private var dupEnroll = -1                       // -1 — не записываем голос; 0 — сейчас говорю я; 1 — сейчас говорит собеседник
    private lateinit var dupBtn: Button
    private lateinit var topScroll: ScrollView
    private lateinit var botScroll: ScrollView
    private val dupLogBot = StringBuilder()
    private val dupLogTop = StringBuilder()

    private fun dupActive() = dup?.running == true

    private fun dupLabel() {
        if (!::dupBtn.isInitialized) return
        val on = dupActive() || dupEnroll >= 0
        dupBtn.text = if (on) "👥 Собеседник: ВКЛ (нажмите — выключить)" else "👥 Распознавать голос собеседника"
        com.babelo.app.Pill.style(dupBtn, if (on) 1 else 5)                    // выключена — серая, включена — зелёная
        dupBtn.setTextColor(Color.WHITE)
        dupBtn.setAutoSizeTextTypeUniformWithConfiguration(10, 14, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
    }

    private fun dupToggle() {
        if (dupActive() || dupEnroll >= 0) { dup?.stop(); dupEnroll = -1; dupLabel(); botTv.text = "Режим «Собеседник» выключен. Перевод работает как обычно."; return }
        if (!whisperReady()) { botTv.text = "Режим «Собеседник» работает с офлайн-распознаванием: скачайте модель (⋮ → ⚙ → Модель офлайн-распознавания)."; return }
        dup = Duplex(dupHost)
        dupLogBot.setLength(0); dupLogTop.setLength(0)
        dupEnroll = 0; dupLabel()
        botTv.text = "Шаг 1: нажмите МОЙ микрофон (нижний) и скажите любую фразу."
        topTv.text = "Собеседник…"
    }

    /** Запись голоса для отпечатка закончена (вызывается из потока записи). */
    private fun dupEnrolled(side: Int, pcm: FloatArray) {
        val d = dup ?: return
        val p = VoicePrint.compute(pcm)
        if (p == null) { runOnUiThread { idle(); botTv.text = "Голос не запомнился: говорите дольше и громче, потом нажмите микрофон ещё раз." }; return }
        d.vp[side] = p
        runOnUiThread {
            micFor(side).complete {
                idle()
                if (side == 0) { dupEnroll = 1; botTv.text = "Голос запомнен ✓"; topTv.text = "Шаг 2: собеседник нажимает СВОЙ микрофон (верхний) и говорит одну фразу." }
                else {
                    dupEnroll = -1; d.start(); dupLabel()
                    botTv.text = "Слушаю обоих. Говорите — нажимать микрофон больше не нужно."
                    topTv.text = "Режим «Собеседник» включён"
                }
            }
        }
    }

    private val dupHost = object : Duplex.Host {
        override fun asr(samples: FloatArray, lang: Int): Pair<String, String?> = asrBlocking(samples, langs[lang])
        override fun translate(text: String, from: Int, to: Int) = translateBlocking(text, langs[from], langs[to])
        override fun identify(text: String): String = try {
            com.google.android.gms.tasks.Tasks.await(com.google.mlkit.nl.languageid.LanguageIdentification.getClient().identifyLanguage(text), 5, TimeUnit.SECONDS).substringBefore('-')
        } catch (e: Throwable) { "und" }
        override fun shown(side: Int, orig: String, tr: String, from: Int, to: Int) {
            runOnUiThread {
                show(side, orig, tr, langs[from], langs[to])                // в историю
                // ленты разговора: у меня — мои слова и перевод слов собеседника, у собеседника — его слова и перевод моих; листаются
                if (side == 0) { dupLogBot.append("🗣 ").append(orig).append("\n\n"); dupLogTop.append("🌐 ").append(tr).append("\n\n") }
                else { dupLogTop.append("🗣 ").append(orig).append("\n\n"); dupLogBot.append("🌐 ").append(tr).append("\n\n") }
                botTv.text = dupLogBot.toString().trim(); topTv.text = dupLogTop.toString().trim()
                botScroll.post { botScroll.fullScroll(View.FOCUS_DOWN) }; topScroll.post { topScroll.fullScroll(View.FOCUS_DOWN) }
            }
        }
        override fun say(msg: String) { runOnUiThread { ttsInfo.text = msg } }
        override fun level(v: Float) { }
        override fun src() = langs.indexOf(this@TtActivity.src())
        override fun dst() = langs.indexOf(this@TtActivity.dst())
        override fun micGain() = micMaxGain()
        override fun headphones() = prefs.getBoolean("dup_phones", lecHeadphones())
        override fun myEarLeft() = prefs.getBoolean("dup_my_left", true)
        override fun baseDir(): File = File(getExternalFilesDir(null) ?: filesDir, "Conversations")
        override fun tagOf(i: Int) = langs[i].tag.substringBefore('-')
        override fun slowText(lang: Int): String = if (langs[lang].tag.startsWith("ru")) "Говорите помедленнее."
            else (translateBlocking("Говорите помедленнее.", langs.first { it.tag.startsWith("ru") }, langs[lang]) ?: "Please speak slower.")
        override fun speakPanned(text: String, lang: Int, left: Float, right: Float) = dupSpeak(text, langs[lang], left, right)
    }

    /** Озвучка с блокировкой до конца; left/right выбирают наушник (нейроголос). Системный голос — в оба уха. */
    private fun dupSpeak(text: String, l: Lang, left: Float, right: Float) {
        if (text.isBlank() || TtVol.gain <= 0.001f) return
        val n = neural; val v = selectedVoice(l)
        if (prefs.getString("tts", "neural") == "neural" && n != null && v != null && voiceReady(v)) {
            try {
                val samples = synchronized(neuralLock) {
                    if (loadedModel != v.model) {
                        if (!n.load(voiceDir(v).absolutePath)) throw Exception("файлы голоса не найдены")
                        loadedModel = v.model
                    }
                    n.synth(text, 1.0f)
                }
                if (samples.isEmpty()) return
                playStereo(samples, n.sampleRate(), left * TtVol.gain, right * TtVol.gain)
                return
            } catch (e: Throwable) { runOnUiThread { ttsInfo.text = "Нейроголос: ${e.message}" } }
        }
        val t = tts
        if (t != null && ttsReady) {
            t.setLanguage(Locale.forLanguageTag(l.tag))
            t.speak(text, TextToSpeech.QUEUE_FLUSH, ttsParams(), "dup")
            Thread.sleep(300)
            var g = 0
            while (t.isSpeaking && g < 300) { Thread.sleep(100); g++ }
        }
    }

    private fun playStereo(mono: FloatArray, rate: Int, left: Float, right: Float) {
        val pcm = ShortArray(mono.size * 2)
        for (i in mono.indices) {
            val v = mono[i].coerceIn(-1f, 1f)
            pcm[2 * i] = (v * left * 32767f).toInt().toShort()
            pcm[2 * i + 1] = (v * right * 32767f).toInt().toShort()
        }
        val track = android.media.AudioTrack.Builder()
            .setAudioAttributes(android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
            .setBufferSizeInBytes(pcm.size * 2).setTransferMode(android.media.AudioTrack.MODE_STATIC).build()
        try {
            track.write(pcm, 0, pcm.size)
            track.play()
            val frames = mono.size
            var guard = 0
            while (track.playbackHeadPosition < frames - 200 && guard < 1500) { Thread.sleep(40); guard++ }
            Thread.sleep(150)
        } finally { try { track.stop() } catch (e: Throwable) { }; track.release() }
    }

    /** Окно настроек режима «Собеседник» (как на Windows): галочка «два наушника» и выбор моего наушника. */
    private fun dupEarDialog() {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(10), dp(20), dp(6)) }
        col.addView(TextView(this).apply {
            text = "Программа сама определяет, кто говорит: я или собеседник — по голосу и языку, и переводит сказанное тому, кому нужно."
            textSize = 14f
        })
        val cb = CheckBox(this).apply {
            text = "У меня два наушника: один я, другой отдаю собеседнику"
            isChecked = prefs.getBoolean("dup_phones", lecHeadphones()); textSize = 15f
        }
        col.addView(cb)
        col.addView(TextView(this).apply { text = "Мой наушник:"; textSize = 14f; setPadding(dp(32), dp(6), 0, 0) })
        val rg = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL; setPadding(dp(32), 0, 0, 0) }
        val rl = RadioButton(this).apply { text = "левый"; id = 101 }
        val rr = RadioButton(this).apply { text = "правый"; id = 102 }
        rg.addView(rl); rg.addView(rr)
        rg.check(if (prefs.getBoolean("dup_my_left", true)) 101 else 102)
        col.addView(rg)
        col.addView(TextView(this).apply {
            text = "В мой наушник идёт перевод слов собеседника, в наушник собеседника — перевод моих слов. Без наушников каждый перевод звучит из динамика сразу после фразы " +
                "(мои слова — на языке собеседника, его слова — на моём), в это время микрофон не слушает. Раздельная озвучка по наушникам работает с нейроголосом."
            textSize = 12f; setTextColor(TtTheme.sub); setPadding(0, dp(8), 0, 0)
        })
        XD(this).setTitle("👥 Режим «Собеседник»").setView(col)
            .setPositiveButton("Сохранить") { _, _ ->
                prefs.edit().putBoolean("dup_phones", cb.isChecked).putBoolean("dup_my_left", rg.checkedRadioButtonId != 102).apply()
                note("Сохранено.")
            }.setNegativeButton("Отмена", null).show()
    }

    private fun listen(side: Int, retry: Boolean = false) {
        if (dupActive()) { botTv.text = "Идёт режим «Собеседник»: микрофоны нажимать не нужно. Чтобы выключить — кнопка «Собеседник»."; return }
        if (dupEnroll >= 0 && side != dupEnroll) { botTv.text = if (dupEnroll == 0) "Сначала нажмите МОЙ микрофон (нижний)." else "Теперь пусть собеседник нажмёт СВОЙ микрофон (верхний)."; return }
        if (listeningSide == side) { if (recording) recording = false else rec?.stopListening(); return }
        if (listeningSide != -1) return
        if (!retry) { retryLeft = 1; asrNote = "" }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingSide = side
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1); return
        }
        val a = if (side == 0) src() else dst()
        val b = if (side == 0) dst() else src()
        if (useOffline() || dupEnroll >= 0) { listenOffline(side, a, b); return }
        if (prefs.getBoolean("sys", false)) {
            dlgSide = side; dlgA = a; dlgB = b
            val di = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, a.tag)
                .putExtra(RecognizerIntent.EXTRA_PROMPT, "Говорите: ${a.name}")
            try { startActivityForResult(di, 3) } catch (e: Exception) { botTv.text = "Нет системного голосового ввода." }
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            botTv.text = "Нет службы распознавания речи. Установите приложение «Google»."; return
        }
        rec?.destroy()
        rec = newRecognizer().apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(p: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(v: Float) { micFor(side).level((v + 2f) / 12f) }
                override fun onBufferReceived(buf: ByteArray?) {}
                override fun onEndOfSpeech() { micFor(side).complete { } }
                override fun onEvent(t: Int, p: Bundle?) {}
                override fun onPartialResults(p: Bundle?) {
                    val t = p?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: return
                    if (side == 0) botTv.text = t else topTv.text = t
                }
                override fun onError(code: Int) {
                    idle()
                    if (code == 9) { botTv.text = errText(code); return }
                    if (code != 7 && code != 6 && engineAvailable(whisperSize()) && whisperReady()) {
                        botTv.text = "Переключаюсь на офлайн-распознавание…"
                        ui.postDelayed({ if (listeningSide == -1) listenOffline(side, a, b) }, 200)
                        return
                    }
                    if (code == 1 || code == 2) { botTv.text = errText(code); return }
                    if ((code == 7 || code == 6) && retryLeft > 0) {
                        retryLeft--
                        botTv.text = "Слушаю…"
                        ui.postDelayed({ if (listeningSide == -1) listen(side, true) }, 300)
                        return
                    }
                    if (code != 7 && code != 6 && !useDefaultRec) {
                        useDefaultRec = true
                        botTv.text = "Пробую другую службу распознавания…"
                        ui.postDelayed({ if (listeningSide == -1) listen(side, true) }, 300)
                        return
                    }
                    failCount++
                    if (failCount >= 2 && !prefs.getBoolean("sys", false)) {
                        prefs.edit().putBoolean("sys", true).apply()
                        botTv.text = "Встроенное распознавание не сработало ($code). Включил системное окно голосового ввода — нажмите микрофон ещё раз."
                    } else botTv.text = errText(code)
                }
                override fun onResults(r: Bundle?) {
                    idle(); failCount = 0
                    val t = r?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    if (t.isNullOrBlank()) { botTv.text = "Речь не распознана"; return }
                    translate(side, t, a, b)
                }
            })
        }
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, a.tag)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        listeningSide = side
        (if (side == 0) micBot else micTop).text = "⏹"
        botTv.text = "Слушаю…"
        rec?.startListening(i)
    }

    override fun onRequestPermissionsResult(c: Int, p: Array<out String>, g: IntArray) {
        if (c == 6) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) lecStart()
            else lecSay("Без доступа к микрофону непрерывный перевод не работает.")
            return
        }
        if (c == 2) { runSetup(); return }
        if (g.isNotEmpty() && g[0] == PackageManager.PERMISSION_GRANTED && pendingSide != -1) listen(pendingSide)
        pendingSide = -1
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 5) { if (resultCode == RESULT_OK) data?.data?.let { lecExport(it) }; return }
        if (requestCode != 3) return
        val t = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        val a = dlgA; val b = dlgB
        if (resultCode == RESULT_OK && !t.isNullOrBlank() && a != null && b != null) translate(dlgSide, t, a, b)
        else botTv.text = "Речь не распознана. Нажмите микрофон и повторите."
    }

    // ---------------------------------------------------------------- сеть и офлайн-режим
    private fun hasNet(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val n = cm.activeNetwork ?: return false
        val c = cm.getNetworkCapabilities(n) ?: return false
        return c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun useOffline() = prefs.getBoolean("offline_only", false) || !hasNet()

    // --- офлайн-перевод (Google ML Kit) ---
    private fun mlCode(l: Lang): String? = TranslateLanguage.fromLanguageTag(l.tag.substringBefore('-'))

    private fun translateMl(side: Int, text: String, a: Lang, b: Lang) {
        val sc = mlCode(a); val tc = mlCode(b)
        if (sc == null || tc == null) { botTv.text = "Этот язык не поддерживается офлайн-переводом."; return }
        val t = Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(sc).setTargetLanguage(tc).build())
        t.downloadModelIfNeeded(DownloadConditions.Builder().build())
            .addOnSuccessListener {
                t.translate(text)
                    .addOnSuccessListener { res -> show(side, text, res, a, b); speak(res, b) }
                    .addOnFailureListener { botTv.text = "Ошибка офлайн-перевода: ${it.message}" }
            }
            .addOnFailureListener {
                botTv.text = "Нет языковой модели для офлайн-перевода. Подключитесь к интернету: модели скачаются сами."
            }
    }

    private fun ensureModel(l: Lang) {
        val code = mlCode(l) ?: return
        if (code == TranslateLanguage.ENGLISH || !hasNet()) return
        val mm = RemoteModelManager.getInstance()
        val m = TranslateRemoteModel.Builder(code).build()
        mm.isModelDownloaded(m).addOnSuccessListener { ok ->
            if (!ok) {
                val k = "Офлайн-перевод: ${l.name}"
                taskStart(k)
                mm.download(m, DownloadConditions.Builder().build())
                    .addOnSuccessListener { taskDone(k, "Офлайн-перевод «${l.name}» скачан ✓") }
                    .addOnFailureListener { taskDone(k, "Не удалось скачать офлайн-перевод «${l.name}». Нужен интернет.") }
            }
        }
    }

    // --- офлайн-распознавание речи (Whisper через sherpa-onnx, в ОТДЕЛЬНОМ процессе) ---
    private val asrOk: Boolean by lazy {
        try { Class.forName("com.babelo.app.tt.WhisperImpl", false, javaClass.classLoader); true } catch (e: Throwable) { false }
    }
    private val parakeetOk: Boolean by lazy {
        try { Class.forName("com.babelo.app.tt.ParakeetImpl", false, javaClass.classLoader); true } catch (e: Throwable) { false }
    }
    private fun engineAvailable(id: String) = if (wmodel(id).kind == "parakeet") parakeetOk else asrOk
    @Volatile private var recording = false
    private var asrNote = ""

    class WModel(val id: String, val title: String, val repo: String, val prefix: String, val encMb: Int, val decMb: Int,
                 val kind: String = "whisper", val files: List<String>? = null)
    private val wmodels = listOf(
        WModel("parakeet", "Parakeet v3 — быстро и точно (ru, es, en, de, fr, it, pl, pt, uk…) — рекомендую",
            "csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8", "", 622, 18, "parakeet",
            listOf("encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt")),
        WModel("tiny", "Whisper tiny — самая быстрая, качество хуже", "csukuangfj/sherpa-onnx-whisper-tiny", "tiny", 13, 90),
        WModel("base", "Whisper base — быстрая, качество среднее", "csukuangfj/sherpa-onnx-whisper-base", "base", 29, 131),
        WModel("small", "Whisper small — хорошее качество, быстро", "csukuangfj/sherpa-onnx-whisper-small", "small", 110, 260),
        WModel("medium", "Whisper medium — очень хорошее качество, медленнее", "csukuangfj/sherpa-onnx-whisper-medium", "medium", 330, 490),
        WModel("turbo", "Whisper large-v3-turbo — высокое качество, долго", "soniqo/Whisper-Large-v3-Turbo-ONNX", "turbo", 643, 344),
        WModel("large-v3", "Whisper large-v3 — максимум качества, очень долго", "csukuangfj/sherpa-onnx-whisper-large-v3", "large-v3", 767, 1010))
    private fun wmodel(id: String) = wmodels.firstOrNull { it.id == id } ?: wmodels.first { it.id == "small" }
    private fun whisperSize() = prefs.getString("whisper", com.babelo.app.Cfg.whisper(this)) ?: "small"
    private fun whisperMb(id: String) = wmodel(id).encMb + wmodel(id).decMb
    private fun isParakeet(id: String = whisperSize()) = wmodel(id).kind == "parakeet"
    // Whisper всегда работает с явным языком (так меньше «бреда»); Parakeet определяет язык сам
    private fun asrLang(l: Lang, size: String = whisperSize()) = if (isParakeet(size)) "" else l.tag.substringBefore('-')
    private fun maxLoadedFor(size: String) = if (isParakeet(size) || size == "large-v3") 1 else 2
    private val parakeetLangs = setOf("bg", "hr", "cs", "da", "nl", "en", "et", "fi", "fr", "de", "el", "hu", "it", "lv", "lt",
        "mt", "pl", "pt", "ro", "sk", "sl", "es", "sv", "ru", "uk")
    // общая база: Whisper — в <общая папка>/whisper (файлы «<размер>-…»), Parakeet — в <общая папка>/parakeet
    private fun modelsRoot() = com.babelo.app.ModelStore.root(this)
    private fun whisperDir(size: String) = if (isParakeet(size)) File(modelsRoot(), "parakeet") else com.babelo.app.ModelStore.whisperPath(this)
    private fun modelFiles(size: String): List<String> { val m = wmodel(size)
        return m.files ?: listOf("${m.prefix}-encoder.int8.onnx", "${m.prefix}-decoder.int8.onnx", "${m.prefix}-tokens.txt") }
    private fun whisperReady(size: String = whisperSize()) = modelFiles(size).all { File(whisperDir(size), it).length() > 0 }
    private fun deleteModel(size: String) { if (isParakeet(size)) whisperDir(size).deleteRecursively() else modelFiles(size).forEach { File(whisperDir(size), it).delete() } }

    private fun fetchFile(url: String, dest: File, onPct: (Int) -> Unit) {
        if (dest.exists() && dest.length() > 0) { onPct(100); return }
        val part = File(dest.path + ".part")
        var existing = if (part.exists()) part.length() else 0L
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 20000; c.readTimeout = 30000
        c.setRequestProperty("User-Agent", "TalkingTranslator")
        if (existing > 0) c.setRequestProperty("Range", "bytes=$existing-")
        val code = c.responseCode
        if (code == 416) { part.renameTo(dest); onPct(100); return }
        if (code != 200 && code != 206) throw Exception("HTTP $code (${url.substringAfterLast('/')})")
        if (code == 200) existing = 0L
        val total = existing + c.contentLengthLong
        c.inputStream.use { inp ->
            java.io.FileOutputStream(part, code == 206).use { out ->
                val buf = ByteArray(1 shl 16); var done = existing; var last = -1
                while (true) {
                    val n = inp.read(buf); if (n < 0) break
                    out.write(buf, 0, n); done += n
                    if (total > 0) { val pc = (done * 100 / total).toInt(); if (pc != last) { last = pc; onPct(pc) } }
                }
            }
        }
        part.renameTo(dest)
        onPct(100)
    }

    private fun downloadWhisper(size: String = whisperSize()) {
        val m = wmodel(size)
        val k = "Распознавание речи офлайн (${m.id})"
        if (tasks.containsKey(k)) return
        val need = (m.encMb + m.decMb) * 1048576L * 12 / 10
        if (modelsRoot().apply { mkdirs() }.usableSpace < need) { note("Недостаточно места: нужно около ${need / 1048576} МБ свободно."); return }
        taskStart(k, 0, 7200000)
        thread {
            try {
                val dir = whisperDir(size); dir.mkdirs()
                val base = "https://huggingface.co/${m.repo}/resolve/main/"
                val names = m.files ?: listOf("${m.prefix}-encoder.int8.onnx", "${m.prefix}-decoder.int8.onnx", "${m.prefix}-tokens.txt")
                val sizesMb = if (m.files != null) listOf(m.encMb.toDouble(), 12.0, 6.0, 0.1)
                              else listOf(m.encMb.toDouble(), m.decMb.toDouble(), 1.0)
                val tot = sizesMb.sum()
                val start = DoubleArray(names.size)
                val weight = DoubleArray(names.size)
                var acc = 0.0
                for (i in names.indices) { start[i] = acc / tot; weight[i] = sizesMb[i] / tot; acc += sizesMb[i] }
                for (idx in names.indices) {
                    fetchFile(base + names[idx], File(dir, names[idx])) { pc ->
                        val total = ((start[idx] + pc / 100.0 * weight[idx]) * 100).toInt().coerceIn(0, 99)
                        runOnUiThread { taskStart(k, total) }
                    }
                }
                runOnUiThread {
                    taskDone(k, "Модель распознавания «${m.id}» скачана ✓")
                    if (size == whisperSize()) preloadAsr()
                }
            } catch (e: Throwable) {
                runOnUiThread { taskDone(k, "Загрузка прервана: ${e.message}. Нажмите «Скачать» ещё раз — она продолжится с того же места.") }
            }
        }
    }

    // --- связь с отдельным процессом распознавания (если он упадёт, приложение останется) ---
    private var asrMessenger: Messenger? = null
    private var asrReqId = 0
    private val asrCallbacks = HashMap<Int, (String, String?, Long) -> Unit>()
    private val loadedKeys = LinkedHashSet<String>()

    private val asrReply = Messenger(object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(m: Message) {
            val cb = asrCallbacks.remove(m.arg1) ?: return
            val d = m.data
            cb(d.getString("text") ?: "", d.getString("err"), d.getLong("ms"))
        }
    })

    private val asrConn = object : ServiceConnection {
        override fun onServiceConnected(n: ComponentName?, b: IBinder?) { asrMessenger = Messenger(b); preloadAsr() }
        override fun onServiceDisconnected(n: ComponentName?) {
            asrMessenger = null; loadedKeys.clear()
            failPendingAsr("Процесс распознавания остановился — вероятно, не хватило памяти. Выберите модель поменьше (small).")
        }
    }

    private fun failPendingAsr(msg: String) {
        val list = ArrayList(asrCallbacks.values); asrCallbacks.clear()
        list.forEach { it("", msg, 0L) }
    }

    private fun asrSend(what: Int, data: Bundle, cb: (String, String?, Long) -> Unit) {
        val m = asrMessenger
        if (m == null) { cb("", "служба распознавания ещё не запущена, повторите через секунду", 0L); return }
        val id = ++asrReqId
        asrCallbacks[id] = cb
        val msg = Message.obtain(null, what, id, 0)
        msg.data = data; msg.replyTo = asrReply
        try { m.send(msg) } catch (e: Exception) { asrCallbacks.remove(id); cb("", e.message ?: "ошибка связи", 0L) }
    }

    private fun ensureAsr(l: Lang, cb: (String?) -> Unit) {
        val size = whisperSize()
        val lang = asrLang(l, size)
        val key = "$size:$lang"
        if (loadedKeys.contains(key)) { cb(null); return }
        val maxN = maxLoadedFor(size)
        val b = Bundle().apply {
            putString("engine", wmodel(size).kind)
            putString("dir", whisperDir(size).absolutePath + (if (isParakeet(size)) "" else "#" + wmodel(size).prefix))
            putString("lang", lang)
            putInt("max", maxN)
        }
        asrSend(1, b) { _, err, _ ->
            if (err == null) {
                loadedKeys.removeAll { !it.startsWith("$size:") }
                while (loadedKeys.size >= maxN) loadedKeys.remove(loadedKeys.first())
                loadedKeys.add(key)
            }
            cb(err)
        }
    }

    // заранее загружаем модель в память, чтобы первая фраза не ждала загрузки
    private fun preloadAsr() {
        if (!engineAvailable(whisperSize()) || !whisperReady() || asrMessenger == null) return
        ensureAsr(src()) { }
        if (maxLoadedFor(whisperSize()) > 1) ensureAsr(dst()) { }
    }

    private fun releaseAsr() {
        loadedKeys.clear()
        if (asrMessenger != null) asrSend(3, Bundle()) { _, _, _ -> }
    }

    // проверка: распознанный текст должен быть в алфавите нужного языка (иначе это «бред» модели)
    /** Фраза на языке, НА КОТОРЫЙ переводим лекцию (комментарий слушателя, не лектор): не переводить, не озвучивать, не записывать. */
    private fun lecIsComment(text: String, srcL: Lang): Boolean {
        val dstTag = lecDst.tag.substringBefore('-'); val srcTag = srcL.tag.substringBefore('-')
        if (dstTag == srcTag || text.length < 12) return false
        return try {
            val id = com.google.android.gms.tasks.Tasks.await(
                com.google.mlkit.nl.languageid.LanguageIdentification.getClient().identifyLanguage(text), 5, TimeUnit.SECONDS)
            id.substringBefore('-') == dstTag
        } catch (e: Throwable) { false }
    }

    private fun scriptOk(text: String, lang: String): Boolean {
        var cyr = 0; var lat = 0; var other = 0
        for (ch in text) {
            if (!ch.isLetter()) continue
            if (Character.UnicodeBlock.of(ch) == Character.UnicodeBlock.CYRILLIC) cyr++
            else if (ch.code < 0x250) lat++
            else other++
        }
        val total = cyr + lat + other
        if (total == 0) return false
        return when (lang) {
            "ru", "uk" -> cyr * 100 / total >= 60
            "en", "de", "fr", "es", "it", "pt", "pl", "tr" -> lat * 100 / total >= 70
            else -> true
        }
    }

    private fun listenOffline(side: Int, a: Lang, b: Lang) {
        val size = whisperSize()
        if (!engineAvailable(size)) {
            botTv.text = "Эта модель распознавания недоступна: сборка ${variantInfo()}. Выберите другую модель (⋮ → ⚙ → Модель офлайн-распознавания)."
            return
        }
        if (!whisperReady()) {
            botTv.text = "Офлайн-распознавание ещё не скачано. Подключитесь к интернету: ⋮ → ⚙ → Модель офлайн-распознавания."
            return
        }
        if (isParakeet(size) && a.tag.substringBefore('-') !in parakeetLangs) {
            botTv.text = "Модель Parakeet не знает язык «${a.name}». Выберите Whisper: ⋮ → ⚙ → Модель офлайн-распознавания."
            return
        }
        listeningSide = side
        micFor(side).text = "⏹"
        botTv.text = "Слушаю… (офлайн)"
        recording = true
        ensureAsr(a) { }   // пока вы говорите, модель уже загружается
        thread {
            val sr = 16000
            val buf = FloatArray(sr * 30)
            var n = 0; var speech = false; var silentMs = 0; var speechChunks = 0
            var agcT = 0.0
            var ar: AudioRecord? = null
            try {
                val minBuf = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val r0 = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, sr,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, sr))
                ar = r0
                val chunk = ShortArray(sr / 10)
                r0.startRecording()
                while (recording && n + chunk.size <= buf.size) {
                    val r = r0.read(chunk, 0, chunk.size)
                    if (r <= 0) continue
                    var s0 = 0.0
                    for (i in 0 until r) { val v = chunk[i] / 32768.0; s0 += v * v }
                    agcT = maxOf(Math.sqrt(s0 / r), agcT * 0.992)                       // автоусиление до предела, заданного чувствительностью
                    val gg = minOf(micMaxGain(), maxOf(1.0, 0.09 / maxOf(agcT, 1e-5)))
                    var sum = 0.0
                    for (i in 0 until r) { val f = (chunk[i] / 32768f * gg.toFloat()).coerceIn(-0.98f, 0.98f); buf[n + i] = f; sum += (f * f).toDouble() }
                    n += r
                    val rms = Math.sqrt(sum / r)
                    val lvl = (rms * 8).toFloat()
                    runOnUiThread { micFor(side).level(lvl) }
                    if (rms > 0.012) { speech = true; speechChunks++; silentMs = 0 }
                    else if (speech) { silentMs += 100; if (silentMs >= 1000) break }
                    else if (n > sr * 8) break
                    if (n > sr * 12) break
                }
            } catch (e: Throwable) {
                recording = false
                runOnUiThread { idle(); botTv.text = "Ошибка записи звука: ${e.message}" }
                return@thread
            } finally {
                try { ar?.stop() } catch (e: Throwable) { }
                try { ar?.release() } catch (e: Throwable) { }
            }
            recording = false
            if (!speech || speechChunks < 3) { runOnUiThread { idle(); botTv.text = errText(6) }; return@thread }
            // выравниваем громкость: тихая запись — главная причина «бреда» у Whisper
            var peak = 0f
            for (i in 0 until n) { val v = Math.abs(buf[i]); if (v > peak) peak = v }
            if (peak < 0.01f) {
                runOnUiThread { idle(); botTv.text = "Слишком тихо. Говорите ближе к микрофону телефона." }
                return@thread
            }
            val gain = minOf(8f, 0.8f / peak)
            if (gain > 1.2f) for (i in 0 until n) buf[i] = buf[i] * gain
            if (dupEnroll == side) { dupEnrolled(side, buf.copyOf(n)); return@thread }      // запоминаем голос, а не переводим
            val f = File(cacheDir, "asr_in.f32")
            try {
                val bb = java.nio.ByteBuffer.allocate(n * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                bb.asFloatBuffer().put(buf, 0, n)
                f.writeBytes(bb.array())
            } catch (e: Throwable) {
                runOnUiThread { idle(); botTv.text = "Ошибка записи файла: ${e.message}" }
                return@thread
            }
            runOnUiThread {
                // кольцо дорисовывается — и сразу начинается распознавание и перевод
                micFor(side).complete {
                    idle()
                    botTv.text = "Распознаю…"
                    ensureAsr(a) { err ->
                        if (err != null) { botTv.text = "Ошибка загрузки модели: $err"; return@ensureAsr }
                        val bd = Bundle().apply {
                            putString("engine", wmodel(size).kind)
                            putString("path", f.absolutePath)
                            putString("lang", asrLang(a, size))
                        }
                        asrSend(2, bd) { text, err2, ms ->
                            if (err2 != null) { botTv.text = "Ошибка офлайн-распознавания: $err2"; return@asrSend }
                            val t = text.trim()
                            if (t.length < 2) { botTv.text = "Речь не распознана. Нажмите микрофон и повторите."; return@asrSend }
                            if (!scriptOk(t, a.tag.substringBefore('-'))) {
                                botTv.text = "Распознан текст не на том языке («$t»). Повторите ближе к микрофону."
                                return@asrSend
                            }
                            asrNote = "⏱ распознавание " + String.format("%.1f", ms / 1000.0) + " с"
                            translate(side, t, a, b)
                        }
                    }
                }
            }
        }
    }

    private fun prepareOffline() {
        if (!hasNet()) { note("Нужен интернет, чтобы скачать офлайн-пакеты."); return }
        if (engineAvailable(whisperSize()) && !whisperReady()) downloadWhisper()
        for (l in listOf(src(), dst()).distinct()) {
            ensureModel(l)
            val v = selectedVoice(l)
            if (v != null && neural != null && !voiceReady(v)) downloadVoice(v)
        }
    }

    private fun showOffline() {
        RemoteModelManager.getInstance().getDownloadedModels(TranslateRemoteModel::class.java)
            .addOnCompleteListener { task ->
                val codes: Set<String> = if (task.isSuccessful) task.result.map { it.language }.toSet() else emptySet()
                val sb = StringBuilder()
                sb.append("Сборка: ").append(variantInfo()).append(" (sherpa-onnx ").append(sherpaInfo()).append(")\n\n")
                sb.append("Распознавание речи (модель ${whisperSize()}): ")
                    .append(if (!engineAvailable(whisperSize())) "недоступно в этой сборке" else if (whisperReady()) "✓ скачано" else "✗ не скачано")
                    .append("\n\n")
                for (l in listOf(src(), dst()).distinct()) {
                    val code = mlCode(l)
                    val tr = code == TranslateLanguage.ENGLISH || (code != null && code in codes)
                    val v = selectedVoice(l)
                    sb.append(l.name).append(":\n   перевод ").append(if (tr) "✓" else "✗")
                        .append("   голос ")
                        .append(if (v == null) "системный" else if (voiceReady(v)) "✓ ${v.title}" else "✗ ${v.title}")
                        .append("\n")
                }
                sb.append("\nСейчас: ").append(
                    if (prefs.getBoolean("offline_only", false)) "всегда офлайн"
                    else if (hasNet()) "есть интернет (без сети включится офлайн)" else "нет сети — работает офлайн")
                XD(this).setTitle("Офлайн-режим").setMessage(sb.toString())
                    .setPositiveButton("Скачать недостающее") { _, _ -> prepareOffline() }
                    .show()
            }
    }

    private fun showWhisperSize() {
        val boxes = ArrayList<CheckBox>()
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(2), dp(14), dp(8)) }
        var dlg: Dialog? = null
        fun label(m: WModel): String {
            val st = if (whisperReady(m.id)) "✓ скачана" else "не скачана"
            val use = if (m.id == whisperSize()) "   ▶ используется" else ""
            val av = if (!engineAvailable(m.id)) " · недоступна в этой сборке" else ""
            return m.title + "\nоколо " + whisperMb(m.id) + " МБ · " + st + av + use
        }
        fun refresh() { wmodels.forEachIndexed { i, m -> boxes[i].text = label(m) } }
        for (m in wmodels) {
            val cb = CheckBox(this).apply { textSize = 14f; setPadding(dp(4), dp(8), dp(4), dp(8)) }
            boxes.add(cb); col.addView(cb)
        }
        refresh()
        fun selected() = wmodels.filterIndexed { i, _ -> boxes[i].isChecked }
        fun btn(t: String, bg: Int, onClick: () -> Unit) = Button(this).apply {
            text = t; setTextColor(Color.WHITE); textSize = 13f; isAllCaps = false
            Pill.style(this, pillOf(bg)); textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f).apply { setMargins(dp(3), dp(10), dp(3), 0) }
            setOnClickListener { onClick() }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(btn("Скачать", TEAL) {
                val sel = selected()
                if (sel.isEmpty()) { note("Отметьте модели галочками"); return@btn }
                if (!hasNet()) { note("Нужен интернет, чтобы скачать модель."); return@btn }
                val todo = sel.filter { !whisperReady(it.id) && engineAvailable(it.id) }
                if (todo.isEmpty()) { note("Выбранные модели уже скачаны или недоступны в этой сборке."); return@btn }
                dlg?.dismiss()
                todo.forEach { downloadWhisper(it.id) }
            })
            addView(btn("Использовать", DARK) {
                val sel = selected()
                if (sel.size != 1) { note("Отметьте ровно одну модель."); return@btn }
                val m = sel[0]
                if (!engineAvailable(m.id)) { note("Эта модель недоступна в этой сборке."); return@btn }
                if (!whisperReady(m.id)) { note("Сначала скачайте модель «${m.id}»."); return@btn }
                prefs.edit().putString("whisper", m.id).apply()
                releaseAsr(); refresh(); preloadAsr()
                note("Используется модель: ${m.id}")
            })
            addView(btn("Удалить", Color.parseColor("#C62828")) {
                val sel = selected().filter { whisperReady(it.id) }
                if (sel.isEmpty()) { note("Нечего удалять."); return@btn }
                releaseAsr()
                thread {
                    sel.forEach { deleteModel(it.id) }
                    runOnUiThread { refresh(); note("Удалено: " + sel.joinToString { it.id }) }
                }
            })
        }
        col.addView(row)
        dlg = XD(this).setTitle("Модель офлайн-распознавания").setView(ScrollView(this).apply { addView(col) }).show()
    }

    // ---------------------------------------------------------------- непрерывный перевод (лекция)
    private class LSeg(val startMs: Long, val endMs: Long, var text: String, val srcTag: String)
    private class LCap(val startMs: Long, val endMs: Long, val samples: FloatArray, val lang: Lang)

    private val lecLock = Any()
    @Volatile private var inLecture = false
    @Volatile private var lecLive = false
    @Volatile private var lecPaused = true
    @Volatile private var lecReplay = false
    @Volatile private var lecSpeaking = false
    @Volatile private var lecCursor = 0
    @Volatile private var lecGen = 0
    private var mainRoot: View? = null
    private var lecRoot: View? = null
    private var lecStatusTv: TextView? = null
    private var lecMsgTv: TextView? = null
    private var lecTextTv: TextView? = null          // оригинал (верхнее окно)
    private var lecScroll: ScrollView? = null
    private var lecTrTv: TextView? = null            // перевод (нижнее окно)
    private var lecTrScroll: ScrollView? = null
    private var lecOrigR: List<IntArray> = emptyList()   // для каждой показанной фразы: [номер, начало, конец] в окне оригинала
    private var lecTrR: List<IntArray> = emptyList()     // то же в окне перевода
    @Volatile private var lecGainManual = 0f             // ручная чувствительность микрофона (0 = автоусиление)
    private var lecSpeedTv: TextView? = null
    private var lecSpSrc: Spinner? = null
    private var lecSpDst: Spinner? = null
    private var lecSrc: Lang = langs[0]
    private var lecDst: Lang = langs[1]
    private var lecSpeed = 1.0f
    private var lecId = ""
    private var lecTitle = ""
    private var lecCreated = 0L
    private var lecDir: File? = null
    private val lecSegs = ArrayList<LSeg>()
    private val lecTr = HashMap<String, ArrayList<String>>()
    private val lecRates = HashMap<String, Int>()
    private var lecOrigOut: java.io.OutputStream? = null
    private var lecTransOut: java.io.OutputStream? = null
    private var lecTransKey = ""
    private val asrQ = LinkedBlockingQueue<LCap>()
    private val ttsQ = LinkedBlockingQueue<Triple<Int, String, String>>()
    private val mlClients = HashMap<String, com.google.mlkit.nl.translate.Translator>()
    @Volatile private var lecMuteUntil = 0L
    private val lecRecent = ArrayList<Set<String>>()   // слова последних озвученных переводов (защита от «эха»)
    private var lecAudioTv: TextView? = null

    private fun lecSay(msg: String) { runOnUiThread { lecMsgTv?.text = msg } }

    // языки можно менять в любой момент: новый язык действует со следующей фразы
    private fun lecReadLangs() {
        if (!lecReplay) lecSpSrc?.let { lecSrc = langs[it.selectedItemPosition.coerceIn(0, langs.size - 1)] }
        lecSpDst?.let { lecDst = langs[it.selectedItemPosition.coerceIn(0, langs.size - 1)] }
    }

    private fun lecUpdateUi() {
        runOnUiThread {
            val base = when {
                lecLive && !lecPaused -> if (lecReplay) "▶ Воспроизведение…" else "● Слушаю и перевожу…"
                lecLive -> "⏸ Пауза"
                lecReplay -> "Готово · нажмите ▶ Старт, чтобы послушать ещё раз"
                lecSegs.isNotEmpty() -> "Остановлено · фраз: " + lecSegs.size
                else -> "Нажмите ▶ Старт"
            }
            val q = ttsQ.size
            lecStatusTv?.text = base + (if (q > 0) " · в очереди озвучки: $q" else "")
            lecSpSrc?.isEnabled = !lecReplay
            lecSpDst?.isEnabled = true
            lecAudioTv?.text = lecAudioLabel()
        }
    }

    private fun lecShow() {
        val orig = android.text.SpannableStringBuilder(); val trs = android.text.SpannableStringBuilder()
        val oR = ArrayList<IntArray>(); val tR = ArrayList<IntArray>()
        synchronized(lecLock) {
            val total = lecSegs.size
            val from = if (lecReplay) maxOf(0, lecCursor - 2) else 0
            val to = if (lecReplay) minOf(total, lecCursor + 6) else total
            val tr = lecTr[lecDst.tag]
            for (i in from until to) {                                  // сплошной текст, без нумерации фраз
                if (orig.isNotEmpty()) orig.append(' ')
                val s0 = orig.length
                orig.append(lecSegs[i].text); oR.add(intArrayOf(i, s0, orig.length))
                val x = tr?.getOrNull(i) ?: ""
                if (x.isNotEmpty()) {
                    if (trs.isNotEmpty()) trs.append(' ')
                    val t0 = trs.length
                    trs.append(x); tR.add(intArrayOf(i, t0, trs.length))
                }
            }
        }
        runOnUiThread {
            lecOrigR = oR; lecTrR = tR
            lecTextTv?.setText(orig, TextView.BufferType.SPANNABLE)
            lecTrTv?.setText(trs, TextView.BufferType.SPANNABLE)
            if (!lecReplay) {
                lecScroll?.post { lecScroll?.fullScroll(View.FOCUS_DOWN) }
                lecTrScroll?.post { lecTrScroll?.fullScroll(View.FOCUS_DOWN) }
            }
        }
    }

    // ---------- нажатие на слово: подсветка слова и парного слова в другом окне ----------
    private val wordRx = Regex("[\\p{L}\\p{N}][\\p{L}\\p{N}'’\\-]*")
    private fun lecNorm(w: String) = w.lowercase().replace('ё', 'е').trim('.', ',', ';', ':', '!', '?', '…', '"', '\'', '«', '»', '(', ')', '-', ' ')
    private fun lecSameWord(a: String, b: String): Boolean {
        val x = lecNorm(a); val y = lecNorm(b)
        if (x.isEmpty() || y.isEmpty()) return false
        if (x == y) return true
        val n = minOf(x.length, y.length)
        return n >= 4 && x.substring(0, 4) == y.substring(0, 4)
    }

    private fun lecHighlight(tv: TextView?, from: Int, to: Int) {
        val t = tv?.text as? android.text.Spannable ?: return
        for (sp in t.getSpans(0, t.length, android.text.style.BackgroundColorSpan::class.java)) t.removeSpan(sp)
        for (sp in t.getSpans(0, t.length, android.text.style.ForegroundColorSpan::class.java)) t.removeSpan(sp)
        if (from < 0 || to <= from) return
        t.setSpan(android.text.style.BackgroundColorSpan(0xFFFFE94D.toInt()), from, to, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        t.setSpan(android.text.style.ForegroundColorSpan(Color.BLACK), from, to, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    /** Нажатие на слово: запись, перевод и озвучка встают на паузу, слово и парное слово в другом окне подсвечиваются жёлтым. */
    private fun lecTap(side: Int, off: Int) {
        val tv = if (side == 0) lecTextTv else lecTrTv
        val other = if (side == 0) lecTrTv else lecTextTv
        val ranges = if (side == 0) lecOrigR else lecTrR
        val oRanges = if (side == 0) lecTrR else lecOrigR
        val r = ranges.firstOrNull { off >= it[1] && off <= it[2] } ?: return
        val text = tv?.text?.toString() ?: return
        val ws = wordRx.findAll(text.substring(r[1], r[2])).toList()
        val wi = ws.indexOfFirst { off - r[1] >= it.range.first && off - r[1] <= it.range.last + 1 }
        if (wi < 0) return
        if (lecLive && !lecPaused || lecSpeaking) { lecPause(); asrQ.clear(); ttsQ.clear() }
        lecMsgTv?.text = "Пауза: просмотр слов. Нажмите ▶ Старт, чтобы продолжить."
        val w = ws[wi]
        lecHighlight(tv, r[1] + w.range.first, r[1] + w.range.last + 1)
        val orr = oRanges.firstOrNull { it[0] == r[0] }
        if (orr == null) { lecHighlight(other, -1, -1); return }
        val otext = other?.text?.toString() ?: return
        val ows = wordRx.findAll(otext.substring(orr[1], orr[2])).toList()
        if (ows.isEmpty()) return
        val base = Math.round(wi.toFloat() * (ows.size - 1) / maxOf(ws.size - 1, 1))
        fun mark(j: Int) { val o = ows[j.coerceIn(0, ows.size - 1)]; lecHighlight(other, orr[1] + o.range.first, orr[1] + o.range.last + 1) }
        mark(base)
        val a = if (side == 0) lecSrc else lecDst
        val b = if (side == 0) lecDst else lecSrc
        thread {                                                       // уточняем: переводим само слово и ищем его в другом окне
            val rev = try { translateBlocking(w.value, a, b) } catch (e: Throwable) { null }
            if (rev.isNullOrBlank()) return@thread
            val toks = wordRx.findAll(rev).map { it.value }.toList()
            val cand = ows.indices.filter { k -> toks.any { lecSameWord(it, ows[k].value) } }
            if (cand.isNotEmpty()) { val j = cand.minByOrNull { Math.abs(it - base) } ?: base; runOnUiThread { mark(j) } }
        }
    }

    private fun wordPane(sideN: Int): TextView = TextView(this).apply {
        textSize = if (sideN == 0) 16f else 16f; setTextColor(TtTheme.text); setPadding(dp(8), dp(8), dp(8), dp(8))
        if (sideN == 1) typeface = android.graphics.Typeface.DEFAULT_BOLD
        isClickable = true
        var dx = 0f; var dy = 0f
        setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> { dx = ev.x; dy = ev.y }
                android.view.MotionEvent.ACTION_UP -> if (Math.abs(ev.x - dx) < dp(10) && Math.abs(ev.y - dy) < dp(10)) {
                    val off = (v as TextView).getOffsetForPosition(ev.x, ev.y)
                    lecTap(sideN, off)
                }
            }
            false
        }
    }

    private fun showLecture() {
        if (inLecture) return
        if (lecRoot == null) buildLecture()
        val r = lecRoot ?: return
        inLecture = true
        setContentView(r)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        lecShow(); lecUpdateUi()
    }

    private fun lecExit() {
        lecStopAll()
        lecReplay = false
        inLecture = false
        window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        mainRoot?.let { setContentView(it) }
    }

    private fun buildLecture() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; fitsSystemWindows = true
            background = TtTheme.screen(); setPadding(dp(12), dp(6), dp(12), dp(8))
        }
        val head = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(this@TtActivity).apply {
                text = "🎓 Непрерывный перевод"; textSize = 18f; setTextColor(TtTheme.text)
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(TextView(this@TtActivity).apply {
                text = "✕"; textSize = 26f; setTextColor(TtTheme.sub)
                setPadding(dp(14), dp(6), dp(6), dp(6)); setOnClickListener { lecExit() }
            })
        }
        fun spin(key: String, def: Int) = Spinner(this).apply {
            adapter = ArrayAdapter(this@TtActivity, android.R.layout.simple_spinner_dropdown_item, langs.map { it.name })
            setSelection(prefs.getInt(key, def).coerceIn(0, langs.size - 1))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    if (!lecReplay) prefs.edit().putInt(key, pos).apply()
                    lecReadLangs()
                }
                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        }
        lecSpSrc = spin("lec_src", prefs.getInt("lang_src", 0))
        lecSpDst = spin("lec_dst", prefs.getInt("lang_dst", 1))
        lecReadLangs()
        val lp = { LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) }
        val langRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(this@TtActivity).apply { text = "Лекция:"; textSize = 12f })
            addView(lecSpSrc, lp())
            addView(TextView(this@TtActivity).apply { text = "→"; textSize = 18f; setPadding(dp(6), 0, dp(6), 0) })
            addView(lecSpDst, lp())
        }
        lecStatusTv = TextView(this).apply { textSize = 15f; setTextColor(TtTheme.light); setPadding(dp(4), dp(6), dp(4), 0) }
        lecMsgTv = TextView(this).apply { textSize = 12f; setTextColor(TtTheme.sub); setPadding(dp(4), 0, dp(4), dp(4)) }
        lecTextTv = wordPane(0); lecTrTv = wordPane(1)
        fun pane(tv: TextView) = ScrollView(this).apply {
            addView(tv)
            background = GradientDrawable().apply { setColor(TtTheme.card); cornerRadius = dp(16).toFloat(); setStroke(dp(1), TtTheme.deep) }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        lecScroll = pane(lecTextTv!!); lecTrScroll = pane(lecTrTv!!)
        fun cap(t: String) = TextView(this).apply { text = t; textSize = 12f; setTextColor(TtTheme.sub); setPadding(dp(6), dp(4), dp(6), dp(2)) }
        val gainTv = TextView(this).apply { textSize = 12f; setPadding(dp(4), dp(6), dp(4), 0) }
        val gainBar = SeekBar(this).apply {
            max = 40; progress = prefs.getInt("lec_gain", 0).coerceIn(0, 40); lecGainManual = progress.toFloat()
            gainTv.text = "Чувствительность микрофона: " + (if (progress == 0) "авто" else "×$progress")
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    lecGainManual = p.toFloat()
                    gainTv.text = "Чувствительность микрофона: " + (if (p == 0) "авто (подстраивается к тихому звуку)" else "×$p")
                    if (fromUser) prefs.edit().putInt("lec_gain", p).apply()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        lecSpeedTv = TextView(this).apply { textSize = 13f; setPadding(dp(4), dp(8), dp(4), 0) }
        val seek = SeekBar(this).apply {
            max = 15
            progress = ((prefs.getFloat("lec_speed", 1.0f) - 0.7f) * 10f + 0.5f).toInt().coerceIn(0, 15)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    lecSpeed = 0.7f + p / 10f
                    lecSpeedTv?.text = "Скорость озвучки перевода: ×" + String.format("%.1f", lecSpeed) + "  (при отставании ускоряется само)"
                    if (fromUser) prefs.edit().putFloat("lec_speed", lecSpeed).apply()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        lecSpeed = 0.7f + seek.progress / 10f
        lecSpeedTv?.text = "Скорость озвучки перевода: ×" + String.format("%.1f", lecSpeed) + "  (при отставании ускоряется само)"
        fun lbtn(t: String, bg: Int, onClick: () -> Unit) = Button(this).apply {
            text = t; setTextColor(Color.WHITE); textSize = 14f; isAllCaps = false
            Pill.style(this, pillOf(bg)); textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0, dp(50), 1f).apply { setMargins(dp(3), dp(6), dp(3), 0) }
            setOnClickListener { onClick() }
        }
        val row1 = LinearLayout(this).apply {
            addView(lbtn("▶ Старт", TEAL) { lecStart() })
            addView(lbtn("⏸ Пауза", DARK) { lecPause() })
        }
        val row2 = LinearLayout(this).apply {
            addView(lbtn("💾 Сохранить", TtTheme.neutral) { lecSaveText() })
            addView(lbtn("📝 Текст", TtTheme.neutral) { lecOpenText() })
            addView(lbtn("📚 Лекции", TtTheme.neutral) { lecLibrary() })
            addView(lbtn("🆕 Новая", TtTheme.neutral) { lecNew() })
        }
        root.addView(head); root.addView(langRow); root.addView(lecStatusTv); root.addView(lecMsgTv)
        lecAudioTv = TextView(this).apply {
            textSize = 12f; setTextColor(TtTheme.neutral); setPadding(dp(4), dp(6), dp(4), dp(2))
            text = lecAudioLabel()
            setOnClickListener {
                prefs.edit().putInt("lec_audio", (prefs.getInt("lec_audio", 0) + 1) % 3).apply()
                text = lecAudioLabel()
            }
        }
        val row3 = LinearLayout(this).apply {
            addView(lbtn("🎧 Слушать запись", TtTheme.neutral) { lecListen() })
            addView(lbtn("📤 Отправить", TEAL) { lecShare() })
        }
        root.addView(cap("Оригинал — нажмите на слово: оно и его перевод подсветятся жёлтым"))
        root.addView(lecScroll); root.addView(cap("Перевод")); root.addView(lecTrScroll)
        root.addView(lecSpeedTv); root.addView(seek); root.addView(gainTv); root.addView(gainBar); root.addView(lecAudioTv); root.addView(row1); root.addView(row2); root.addView(row3)
        lecRoot = root
    }

    // ---------- управление ----------
    private fun lecStart() {
        lecReadLangs()
        if (!lecLive && lecReplay) { val d = lecDir; if (d != null) { lecReplayStart(d, lecDst); return } }
        if (!lecLive) { if (!lecBegin()) return }
        lecPaused = false
        lecUpdateUi()
    }

    private fun lecPause() {
        if (!lecLive) return
        lecPaused = true
        try { neural?.stop() } catch (e: Throwable) { }
        try { tts?.stop() } catch (e: Throwable) { }
        lecUpdateUi()
    }

    private fun lecNew() {
        XD(this).setTitle("Начать новую лекцию?")
            .setMessage("Текущая лекция останется в библиотеке «📚 Лекции».")
            .setPositiveButton("Да") { _, _ ->
                lecStopAll(); lecReplay = false; lecDir = null
                synchronized(lecLock) { lecSegs.clear(); lecTr.clear(); lecRates.clear() }
                lecMsgTv?.text = ""; lecShow(); lecUpdateUi()
            }
            .setNegativeButton("Отмена", null).show()
    }

    private fun lecForeground(on: Boolean) {
        if (on && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        try {
            val i = Intent(this, LectureKeepService::class.java)
            if (on) { if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i) } else stopService(i)
        } catch (e: Throwable) { }
    }

    private fun lecBegin(): Boolean {
        val size = whisperSize()
        if (!engineAvailable(size) || !whisperReady()) {
            lecSay("Для непрерывного перевода нужна офлайн-модель распознавания. Скачайте её: ⋮ → ⚙ → Модель офлайн-распознавания (рекомендую Parakeet v3).")
            return false
        }
        if (isParakeet(size) && lecSrc.tag.substringBefore('-') !in parakeetLangs) {
            lecSay("Модель Parakeet не знает язык «${lecSrc.name}». Выберите модель Whisper.")
            return false
        }
        val perms = ArrayList<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) perms.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            && wizardSeen.add("notif")) perms.add(Manifest.permission.POST_NOTIFICATIONS)
        if (perms.isNotEmpty()) { requestPermissions(perms.toTypedArray(), 6); return false }
        val id = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val dir = File(filesDir, "lectures/$id")
        dir.mkdirs()
        synchronized(lecLock) {
            lecSegs.clear(); lecTr.clear(); lecRates.clear()
            lecId = id; lecCreated = System.currentTimeMillis(); lecDir = dir
            lecTitle = "Лекция " + SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(Date())
            lecOrigOut = java.io.BufferedOutputStream(java.io.FileOutputStream(File(dir, "orig.pcm")))
        }
        lecReplay = false
        lecOpenTrans(lecDst.tag, true)
        asrQ.clear(); ttsQ.clear()
        lecLive = true; lecPaused = true
        lecForeground(true)
        thread { lecCapture() }
        thread { lecProcess() }
        thread { lecSpeaker() }
        lecMsgTv?.text = "Лекция «$lecTitle» записывается в библиотеку приложения."
        lecShow()
        return true
    }

    private fun lecOpenTrans(tag: String, truncate: Boolean) {
        val dir = lecDir ?: return
        synchronized(lecLock) {
            try { lecTransOut?.close() } catch (e: Throwable) { }
            lecTransKey = tag
            lecTransOut = java.io.BufferedOutputStream(java.io.FileOutputStream(File(dir, "trans_$tag.pcm"), !truncate))
        }
    }

    private fun lecStopAll() {
        lecGen++
        lecLive = false; lecPaused = true
        lecForeground(false)
        asrQ.clear(); ttsQ.clear()
        try { neural?.stop() } catch (e: Throwable) { }
        try { tts?.stop() } catch (e: Throwable) { }
        synchronized(lecLock) {
            try { lecOrigOut?.close() } catch (e: Throwable) { }
            lecOrigOut = null
            try { lecTransOut?.close() } catch (e: Throwable) { }
            lecTransOut = null
        }
        synchronized(mlClients) {
            for (c in mlClients.values) { try { c.close() } catch (e: Throwable) { } }
            mlClients.clear()
        }
        lecSaveJson()
        lecUpdateUi()
    }

    // ---------- хранение ----------
    private fun setTr(tag: String, idx: Int, t: String) {
        synchronized(lecLock) {
            val l = lecTr.getOrPut(tag) { ArrayList() }
            while (l.size <= idx) l.add("")
            l[idx] = t
        }
    }

    private fun getTr(tag: String, idx: Int): String = synchronized(lecLock) { lecTr[tag]?.getOrNull(idx) ?: "" }

    private fun lecSaveJson() {
        val dir = lecDir ?: return
        try {
            val o = JSONObject()
            synchronized(lecLock) {
                o.put("id", lecId); o.put("title", lecTitle); o.put("src", lecSrc.tag); o.put("created", lecCreated)
                val segs = JSONArray()
                for (sg in lecSegs) segs.put(JSONObject().put("s", sg.startMs).put("e", sg.endMs).put("t", sg.text).put("l", sg.srcTag))
                o.put("segs", segs)
                val tr = JSONObject()
                for ((k, v) in lecTr) { val arr = JSONArray(); for (x in v) arr.put(x); tr.put(k, arr) }
                o.put("tr", tr)
                val rt = JSONObject()
                for ((k, v) in lecRates) rt.put(k, v)
                o.put("rates", rt)
            }
            File(dir, "lecture.json").writeText(o.toString())
        } catch (e: Throwable) { }
    }

    private fun lecLoad(dir: File): Boolean {
        try {
            val o = JSONObject(File(dir, "lecture.json").readText())
            synchronized(lecLock) {
                lecSegs.clear(); lecTr.clear(); lecRates.clear()
                lecId = o.optString("id", dir.name); lecTitle = o.optString("title", dir.name); lecCreated = o.optLong("created")
                val srcTag = o.optString("src", "ru-RU")
                lecSrc = langs.firstOrNull { it.tag == srcTag } ?: langs[0]
                val segs = o.getJSONArray("segs")
                for (i in 0 until segs.length()) {
                    val sg = segs.getJSONObject(i)
                    lecSegs.add(LSeg(sg.getLong("s"), sg.getLong("e"), sg.getString("t"), sg.optString("l", srcTag)))
                }
                val tr = o.optJSONObject("tr")
                if (tr != null) {
                    val keys = tr.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val arr = tr.getJSONArray(k)
                        val l = ArrayList<String>()
                        for (i in 0 until arr.length()) l.add(arr.getString(i))
                        lecTr[k] = l
                    }
                }
                val rt = o.optJSONObject("rates")
                if (rt != null) {
                    val keys = rt.keys()
                    while (keys.hasNext()) { val k = keys.next(); lecRates[k] = rt.getInt(k) }
                }
            }
            lecDir = dir
            return true
        } catch (e: Throwable) { return false }
    }

    // ---------- запись звука и разбиение на фразы ----------
    private fun lecFlush(parts: List<FloatArray>, startMs: Long, endMs: Long) {
        var total = 0
        for (pt in parts) total += pt.size
        if (total < 8000) return
        val all = FloatArray(total)
        var o = 0
        for (pt in parts) { System.arraycopy(pt, 0, all, o, pt.size); o += pt.size }
        var peak = 0f
        for (v in all) { val a = Math.abs(v); if (a > peak) peak = a }
        if (peak < 0.01f) return
        val gain = minOf(8f, 0.8f / peak)
        if (gain > 1.2f) for (i in all.indices) all[i] = all[i] * gain
        asrQ.offer(LCap(startMs, endMs, all, lecSrc))
        lecUpdateUi()
    }

    private fun lecCapture() {
        val gen = lecGen
        val sr = 16000
        var ar: AudioRecord? = null
        var active = false
        try {
            val minBuf = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val rec0 = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, sr,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, sr * 2))
            ar = rec0
            val chunk = ShortArray(sr / 10)
            val pre = kotlin.collections.ArrayDeque<FloatArray>()
            val seg = ArrayList<FloatArray>()
            var inSeg = false
            var silentMs = 0
            var segLenMs = 0
            var segStart = 0L
            var totalMs = 0L
            var noise = 0.008
            var halfDuplex = true
            var lastHd = 0L
            var agcTrack = 0.0
            try { android.media.audiofx.AutomaticGainControl.create(rec0.audioSessionId)?.enabled = true } catch (e: Throwable) { }
            while (lecLive && gen == lecGen) {
                if (lecPaused) {
                    if (active) { rec0.stop(); active = false }
                    Thread.sleep(120)
                    continue
                }
                if (!active) { rec0.startRecording(); active = true }
                val r = rec0.read(chunk, 0, chunk.size)
                if (r <= 0) continue
                val ms = r * 1000 / sr
                // автоусиление: тихий звук (телевизор, далёкий голос) поднимается до уровня, удобного для распознавания
                run {
                    var s2 = 0.0
                    for (i in 0 until r) { val v = chunk[i] / 32768.0; s2 += v * v }
                    agcTrack = maxOf(Math.sqrt(s2 / r), agcTrack * 0.992)
                    val g = if (lecGainManual > 0f) lecGainManual.toDouble() else minOf(micMaxGain(), maxOf(1.0, 0.09 / maxOf(agcTrack, 1e-5)))
                    if (g > 1.01) for (i in 0 until r) chunk[i] = (chunk[i] * g).toInt().coerceIn(-32000, 32000).toShort()
                }
                val nowMs = System.currentTimeMillis()
                if (nowMs - lastHd > 2000) { halfDuplex = lecHalfDuplex(); lastHd = nowMs }
                // перевод звучит через динамик: микрофон его не слушает, а в запись пишется тишина
                if (halfDuplex && (lecSpeaking || nowMs < lecMuteUntil)) {
                    if (inSeg) { lecFlush(seg, segStart, totalMs); inSeg = false; silentMs = 0 }
                    pre.clear()
                    try { synchronized(lecLock) { lecOrigOut?.write(ByteArray(r * 2)) } } catch (e: Throwable) { }
                    totalMs += ms
                    continue
                }
                val f = FloatArray(r)
                var sum = 0.0
                for (i in 0 until r) { val v = chunk[i] / 32768f; f[i] = v; sum += (v * v).toDouble() }
                try {
                    val bb = ByteArray(r * 2)
                    for (i in 0 until r) {
                        bb[2 * i] = (chunk[i].toInt() and 0xFF).toByte()
                        bb[2 * i + 1] = ((chunk[i].toInt() shr 8) and 0xFF).toByte()
                    }
                    synchronized(lecLock) { lecOrigOut?.write(bb) }
                } catch (e: Throwable) { }
                val rms = Math.sqrt(sum / r)
                val speechNow = rms > maxOf(0.012, noise * 3.0)
                if (!inSeg) {
                    noise = noise * 0.95 + rms * 0.05
                    if (speechNow) {
                        inSeg = true
                        seg.clear(); seg.addAll(pre); pre.clear(); seg.add(f)
                        silentMs = 0
                        segLenMs = ms * seg.size
                        segStart = maxOf(0L, totalMs - (seg.size - 1).toLong() * ms)
                    } else {
                        pre.addLast(f)
                        if (pre.size > 3) pre.removeFirst()
                    }
                } else {
                    seg.add(f); segLenMs += ms
                    if (speechNow) silentMs = 0 else silentMs += ms
                    // фраза заканчивается после паузы около секунды (или через 20 секунд непрерывной речи)
                    if (silentMs >= 800 || segLenMs >= 15000) {
                        lecFlush(seg, segStart, totalMs + ms)
                        inSeg = false; silentMs = 0
                    }
                }
                totalMs += ms
            }
            if (inSeg) lecFlush(seg, segStart, totalMs)
        } catch (e: Throwable) {
            lecSay("Ошибка записи звука: ${e.message}")
            lecPaused = true
        } finally {
            try { ar?.stop() } catch (e: Throwable) { }
            try { ar?.release() } catch (e: Throwable) { }
        }
    }

    // ---------- распознавание и перевод ----------
    private fun asrBlocking(samples: FloatArray, l: Lang): Pair<String, String?> {
        val f = File(cacheDir, "lec_seg.f32")
        try {
            val bb = java.nio.ByteBuffer.allocate(samples.size * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            bb.asFloatBuffer().put(samples, 0, samples.size)
            f.writeBytes(bb.array())
        } catch (e: Throwable) { return Pair("", "ошибка записи файла: ${e.message}") }
        val latch = CountDownLatch(1)
        var text = ""
        var err: String? = null
        val size = whisperSize()
        runOnUiThread {
            ensureAsr(l) { e ->
                if (e != null) { err = e; latch.countDown() }
                else {
                    val bd = Bundle().apply {
                        putString("engine", wmodel(size).kind)
                        putString("path", f.absolutePath)
                        putString("lang", asrLang(l, size))
                    }
                    asrSend(2, bd) { t, e2, _ -> text = t; err = e2; latch.countDown() }
                }
            }
        }
        if (!latch.await(180, TimeUnit.SECONDS)) return Pair("", "превышено время ожидания распознавания")
        return Pair(text, err)
    }

    private fun mlTranslateBlocking(text: String, a: Lang, b: Lang): String? {
        val sc = mlCode(a) ?: return null
        val tc = mlCode(b) ?: return null
        return try {
            val t = synchronized(mlClients) {
                mlClients.getOrPut("$sc>$tc") {
                    Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(sc).setTargetLanguage(tc).build())
                }
            }
            Tasks.await(t.downloadModelIfNeeded(DownloadConditions.Builder().build()), 120, TimeUnit.SECONDS)
            Tasks.await(t.translate(text), 60, TimeUnit.SECONDS)
        } catch (e: Throwable) { null }
    }

    private fun translateBlocking(text: String, a: Lang, b: Lang): String? {
        if (!useOffline()) {
            var r: String? = try { googleTranslate(text, a, b) } catch (e: Exception) { null }
            if (r.isNullOrBlank()) r = try { edgeTranslate(text, a, b) } catch (e: Exception) { null }
            if (!r.isNullOrBlank()) return r
        }
        return mlTranslateBlocking(text, a, b)
    }

    // --- наушники / динамик ---
    private fun lecHeadphones(): Boolean {
        return try {
            val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            am.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS).any {
                val t = it.type
                t == android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES || t == android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    t == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || t == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    t == android.media.AudioDeviceInfo.TYPE_USB_HEADSET || t == android.media.AudioDeviceInfo.TYPE_HEARING_AID ||
                    (Build.VERSION.SDK_INT >= 31 && t == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET)
            }
        } catch (e: Throwable) { false }
    }

    // true — перевод звучит через динамик, и микрофон на это время надо отключать
    private fun lecHalfDuplex(): Boolean = when (prefs.getInt("lec_audio", 0)) {
        1 -> false
        2 -> true
        else -> !lecHeadphones()
    }

    private fun lecAudioLabel(): String = when (prefs.getInt("lec_audio", 0)) {
        1 -> "🎧 Звук: наушники — микрофон слушает всегда (нажмите, чтобы изменить)"
        2 -> "🔊 Звук: динамик — пока звучит перевод, запись молчит (нажмите, чтобы изменить)"
        else -> if (lecHeadphones()) "🎧 Звук: авто — наушники найдены (нажмите, чтобы изменить)"
                else "🔊 Звук: авто — наушников нет, на время озвучки запись молчит (нажмите, чтобы изменить)"
    }

    // --- слова распознанного текста: чтобы не переводить повторно то, что программа сама только что сказала ---
    private fun lecWords(t: String): Set<String> =
        t.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length > 1 }.toSet()

    private fun lecIsEcho(text: String): Boolean {
        val w = lecWords(text)
        if (w.size < 2) return false
        synchronized(lecRecent) {
            for (r in lecRecent) {
                val common = w.count { it in r }
                if (common * 100 / w.size >= 60) return true
            }
        }
        return false
    }

    // --- деление текста на законченные предложения; остаток — начало следующего ---
    private fun lecSplit(text: String): Pair<List<String>, String> {
        val done = ArrayList<String>()
        val cur = StringBuilder()
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            cur.append(ch)
            var term = ch == '.' || ch == '!' || ch == '?' || ch == '…' || ch == '。' || ch == '！' || ch == '？'
            if (term && ch == '.') {
                // «т. е.», «А. С.», «Dr.» — короткие сокращения не считаем концом предложения
                var j = cur.length - 2
                var n = 0
                while (j >= 0 && cur[j].isLetter()) { n++; j-- }
                if (n in 1..2) term = false
            }
            if (term) {
                while (i + 1 < text.length && (text[i + 1] == '.' || text[i + 1] == '!' || text[i + 1] == '?' ||
                        text[i + 1] == '…' || text[i + 1] == '"' || text[i + 1] == '»')) { i++; cur.append(text[i]) }
                val cjk = ch == '。' || ch == '！' || ch == '？'
                if (i + 1 >= text.length || text[i + 1].isWhitespace() || cjk) {
                    val sent = cur.toString().trim()
                    if (sent.length > 1) done.add(sent)
                    cur.setLength(0)
                }
            }
            i++
        }
        return Pair(done, cur.toString().trim())
    }

    private fun lecEmit(raw: String, start: Long, end: Long, srcL: Lang) {
        val text = try { TextFix.fix(raw, srcL.tag.substringBefore('-'), prefs.getBoolean("dict_online", true)) } catch (e: Throwable) { raw }   // знаки препинания и ошибки
        val dstL = lecDst
        val idx = synchronized(lecLock) { lecSegs.add(LSeg(start, end, text, srcL.tag)); lecSegs.size - 1 }
        lecShow()
        val tr = translateBlocking(text, srcL, dstL)
        if (tr.isNullOrBlank()) { lecSay("Не удалось перевести фразу ${idx + 1}"); return }
        setTr(dstL.tag, idx, tr)
        lecSaveJson()
        lecShow()
        ttsQ.offer(Triple(idx, tr, dstL.tag))
        lecUpdateUi()
    }

    private fun lecProcess() {
        val gen = lecGen
        val buf = StringBuilder()          // распознанный текст, пока предложение не закончено
        var bufStart = 0L
        var bufEnd = 0L
        var bufLang: Lang = lecSrc
        var lastAdd = 0L
        fun flushBuf() {
            val t = buf.toString().trim()
            buf.setLength(0)
            if (t.length >= 2) lecEmit(t, bufStart, bufEnd, bufLang)
        }
        while (lecLive && gen == lecGen) {
            val cap = asrQ.poll(300, TimeUnit.MILLISECONDS)
            if (cap == null) {
                // лектор замолчал или пауза — переводим то, что накопилось, как предложение
                if (buf.isNotEmpty() && (lecPaused || System.currentTimeMillis() - lastAdd > 2500)) flushBuf()
                continue
            }
            val srcL = cap.lang
            val res = asrBlocking(cap.samples, srcL)
            if (res.second != null) { lecSay("Ошибка распознавания: " + res.second); continue }
            val t = res.first.trim()
            if (t.length < 2 || !scriptOk(t, srcL.tag.substringBefore('-')) || lecIsEcho(t)) continue
            if (lecIsComment(t, srcL)) { lecSay("Пропускаю комментарий на языке перевода — записывается только лектор"); continue }
            if (buf.isNotEmpty() && bufLang.tag != srcL.tag) flushBuf()
            if (buf.isEmpty()) { bufStart = cap.startMs; bufLang = srcL } else buf.append(' ')
            buf.append(t)
            bufEnd = cap.endMs
            lastAdd = System.currentTimeMillis()
            val parts = lecSplit(buf.toString())
            if (parts.first.isNotEmpty()) {
                buf.setLength(0)
                buf.append(parts.second)
                for (sent in parts.first) lecEmit(sent, bufStart, bufEnd, srcL)
                bufStart = cap.endMs
            }
            if (buf.length > 300) flushBuf()
            lecUpdateUi()
        }
    }

    // ---------- озвучка перевода ----------
    private fun lecEffectiveSpeed(): Float {
        val boost = if (lecReplay) 0f else 0.12f * maxOf(0, ttsQ.size - 1)
        return minOf(2.2f, lecSpeed + boost)
    }

    private fun lecWritePcm(tag: String, samples: FloatArray, rate: Int) {
        try {
            if (lecTransKey != tag) lecOpenTrans(tag, false)
            val bb = ByteArray(samples.size * 2)
            for (i in samples.indices) {
                val v = (samples[i] * 32767f).toInt().coerceIn(-32768, 32767)
                bb[2 * i] = (v and 0xFF).toByte()
                bb[2 * i + 1] = ((v shr 8) and 0xFF).toByte()
            }
            val gap = ByteArray((rate * 0.3).toInt() * 2)
            synchronized(lecLock) { lecTransOut?.write(bb); lecTransOut?.write(gap); lecRates[tag] = rate }
        } catch (e: Throwable) { }
    }

    private fun lecSpeak(text: String, tag: String) {
        val l = langs.firstOrNull { it.tag == tag } ?: lecDst
        val speed = lecEffectiveSpeed()
        val n = neural
        val v = selectedVoice(l)
        synchronized(lecRecent) { lecRecent.add(lecWords(text)); if (lecRecent.size > 6) lecRecent.removeAt(0) }
        try {
            if (prefs.getString("tts", "neural") == "neural" && n != null && v != null && voiceReady(v)) {
                val samples = synchronized(neuralLock) {
                    if (loadedModel != v.model) {
                        if (!n.load(voiceDir(v).absolutePath)) throw Exception("файлы голоса не найдены")
                        loadedModel = v.model
                    }
                    n.synth(text, speed)
                }
                if (samples.isEmpty()) return
                lecWritePcm(l.tag, samples, n.sampleRate())
                n.playSamples(samples)
            } else {
                val t = tts
                if (t != null && ttsReady) {
                    t.setLanguage(Locale.forLanguageTag(l.tag))
                    t.setSpeechRate(minOf(2.5f, maxOf(0.5f, speed)))
                    t.speak(text, TextToSpeech.QUEUE_ADD, ttsParams(), "lec")
                    Thread.sleep(300)
                    var guard = 0
                    while (lecLive && !lecPaused && t.isSpeaking && guard < 600) { Thread.sleep(100); guard++ }
                }
            }
        } catch (e: Throwable) {
            lecSay("Озвучка: ${e.message}")
        } finally {
            lecMuteUntil = System.currentTimeMillis() + 500
        }
    }

    private fun lecSpeaker() {
        val gen = lecGen
        while (lecLive && gen == lecGen) {
            val item = ttsQ.poll(300, TimeUnit.MILLISECONDS)
            if (item == null) continue
            while (lecLive && gen == lecGen && lecPaused) Thread.sleep(150)
            if (!(lecLive && gen == lecGen)) break
            lecSpeaking = true
            lecCursor = item.first
            if (lecReplay) lecShow()
            lecSpeak(item.second, item.third)
            lecSpeaking = false
            lecUpdateUi()
        }
    }

    // ---------- библиотека лекций и повторное прослушивание на другом языке ----------
    private fun fmtMs(ms: Long) = String.format("%02d:%02d", ms / 60000, (ms / 1000) % 60)

    private fun lecLibrary() {
        val root = File(filesDir, "lectures")
        val dirs = (root.listFiles() ?: emptyArray()).filter { File(it, "lecture.json").exists() }.sortedByDescending { it.name }
        if (dirs.isEmpty()) { note("Сохранённых лекций пока нет."); return }
        val labels = dirs.map { d ->
            try {
                val o = JSONObject(File(d, "lecture.json").readText())
                val n = o.optJSONArray("segs")?.length() ?: 0
                o.optString("title", d.name) + "\n" +
                    SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(Date(o.optLong("created"))) + " · фраз: " + n
            } catch (e: Throwable) { d.name }
        }.toTypedArray()
        XD(this).setTitle("📚 Мои лекции").setItems(labels) { _, i -> lecOpen(dirs[i]) }.show()
    }

    private fun lecOpen(dir: File) {
        val items = (listOf("📝 Текст лекции (править, перевести, отправить)") + langs.map { "Слушать на языке: " + it.name } + "🗑 Удалить эту лекцию").toTypedArray()
        XD(this).setTitle("Лекция").setItems(items) { _, i ->
            if (i == 0) { if (lecLoad(dir)) lecOpenText() else note("Не удалось открыть лекцию.") }
            else if (i <= langs.size) lecReplayStart(dir, langs[i - 1])
            else XD(this).setTitle("Удалить лекцию?").setMessage("Аудио и тексты этой лекции будут удалены из приложения. Сохранённые в папку копии не затрагиваются.")
                .setPositiveButton("Удалить") { _, _ ->
                    if (lecDir == dir) { lecStopAll(); lecDir = null; synchronized(lecLock) { lecSegs.clear(); lecTr.clear() }; lecShow() }
                    dir.deleteRecursively(); note("Лекция удалена.")
                }.setNegativeButton("Отмена", null).show()
        }.show()
    }

    private fun lecReplayStart(dir: File, lang: Lang) {
        lecStopAll()
        if (!lecLoad(dir)) { note("Не удалось открыть лекцию."); return }
        lecReplay = true
        lecDst = lang
        lecSpSrc?.setSelection(langs.indexOf(lecSrc))
        lecSpDst?.setSelection(langs.indexOf(lang))
        lecOpenTrans(lang.tag, true)
        synchronized(lecLock) { lecTr.getOrPut(lang.tag) { ArrayList() } }
        asrQ.clear(); ttsQ.clear()
        lecCursor = 0
        lecLive = true; lecPaused = false
        lecForeground(true)
        showLecture()
        thread { lecReplayProducer() }
        thread { lecSpeaker() }
        lecMsgTv?.text = "«$lecTitle» — перевод на язык «${lang.name}»"
        lecShow(); lecUpdateUi()
    }

    private fun lecReplayProducer() {
        val gen = lecGen
        var i = 0
        while (lecLive && gen == lecGen) {
            val total = synchronized(lecLock) { lecSegs.size }
            if (i >= total) break
            while (lecLive && gen == lecGen && ttsQ.size >= 2) Thread.sleep(150)
            if (!(lecLive && gen == lecGen)) return
            val sg = synchronized(lecLock) { lecSegs[i] }
            val dstL = lecDst     // язык перевода можно менять и во время прослушивания
            val srcL = langs.firstOrNull { it.tag == sg.srcTag } ?: lecSrc
            var tr = getTr(dstL.tag, i)
            if (tr.isEmpty()) {
                tr = translateBlocking(sg.text, srcL, dstL) ?: ""
                if (tr.isEmpty()) { lecSay("Не удалось перевести фразу ${i + 1}"); i++; continue }
                setTr(dstL.tag, i, tr)
                lecSaveJson()
            }
            ttsQ.offer(Triple(i, tr, dstL.tag))
            lecUpdateUi()
            i++
        }
        while (lecLive && gen == lecGen && (ttsQ.size > 0 || lecSpeaking)) Thread.sleep(200)
        if (!(lecLive && gen == lecGen)) return
        synchronized(lecLock) { try { lecTransOut?.flush() } catch (e: Throwable) { } }
        lecLive = false; lecPaused = true
        lecForeground(false)
        lecSaveJson()
        lecSay("Лекция прослушана до конца. Нажмите 💾, чтобы сохранить текст и аудио перевода в папку.")
        lecUpdateUi()
    }

    // ---------- текст лекции: сплошной текст с правкой, переводом, озвучкой и отправкой ----------
    private fun lecJoined(): String = synchronized(lecLock) { lecSegs.joinToString(" ") { it.text } }

    private fun lecTextNow(): String {
        val dir = lecDir
        val f = if (dir != null) File(dir, "text.txt") else null
        val j = if (dir != null) File(dir, "lecture.json") else null
        return if (f != null && j != null && f.exists() && f.lastModified() >= j.lastModified()) f.readText() else lecJoined()
    }

    // ---------- звук (m4a) и текстовый файл; прослушивание и отправка ----------
    /** Android не умеет кодировать mp3 сам, поэтому звук лекции сжимается в m4a (AAC) — его играют все мессенджеры и плееры. */
    private fun lecEncodeM4a(pcm: File, out: File, rate: Int = 16000) {
        val fmt = android.media.MediaFormat.createAudioFormat(android.media.MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1).apply {
            setInteger(android.media.MediaFormat.KEY_AAC_PROFILE, android.media.MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(android.media.MediaFormat.KEY_BIT_RATE, 48000); setInteger(android.media.MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val codec = android.media.MediaCodec.createEncoderByType(android.media.MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(fmt, null, null, android.media.MediaCodec.CONFIGURE_FLAG_ENCODE); codec.start()
        if (out.exists()) out.delete()
        val muxer = android.media.MediaMuxer(out.path, android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var track = -1; var started = false
        val info = android.media.MediaCodec.BufferInfo(); val buf = ByteArray(8192)
        var inDone = false; var outDone = false; var pts = 0L
        try {
            pcm.inputStream().buffered().use { ins ->
                while (!outDone) {
                    if (!inDone) {
                        val ii = codec.dequeueInputBuffer(10000)
                        if (ii >= 0) {
                            val ib = codec.getInputBuffer(ii)!!; ib.clear()
                            val n = ins.read(buf, 0, minOf(buf.size, ib.capacity()))
                            if (n <= 0) { codec.queueInputBuffer(ii, 0, 0, pts, android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                            else { ib.put(buf, 0, n); codec.queueInputBuffer(ii, 0, n, pts, 0); pts += (n / 2) * 1_000_000L / rate }
                        }
                    }
                    val oi = codec.dequeueOutputBuffer(info, 10000)
                    if (oi == android.media.MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { track = muxer.addTrack(codec.outputFormat); muxer.start(); started = true }
                    else if (oi >= 0) {
                        val ob = codec.getOutputBuffer(oi)!!
                        if (info.flags and android.media.MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                        if (info.size > 0 && started) { ob.position(info.offset); ob.limit(info.offset + info.size); muxer.writeSampleData(track, ob, info) }
                        codec.releaseOutputBuffer(oi, false)
                        if (info.flags and android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
                    }
                }
            }
        } finally {
            try { codec.stop() } catch (e: Throwable) { }
            try { codec.release() } catch (e: Throwable) { }
            try { if (started) muxer.stop() } catch (e: Throwable) { }
            try { muxer.release() } catch (e: Throwable) { }
        }
    }

    /** Текст лекции: каждое предложение — оригинал и под ним перевод. */
    private fun lecPairsText(): String {
        val sb = StringBuilder(lecTitle).append("\n").append(lecSrc.name).append(" → ").append(lecDst.name).append("\n\n")
        synchronized(lecLock) {
            val tr = lecTr[lecDst.tag]
            for (i in lecSegs.indices) {
                sb.append(i + 1).append(". [").append(fmtMs(lecSegs[i].startMs)).append("] ").append(lecSegs[i].text).append("\n")
                val x = tr?.getOrNull(i) ?: ""
                if (x.isNotEmpty()) sb.append("   ").append(x).append("\n")
                sb.append("\n")
            }
        }
        return sb.toString()
    }

    /** Готовит звук (m4a) и текст (txt) лекции и передаёт список файлов. Идущая лекция ставится на паузу. */
    private fun lecPrepareFiles(cb: (List<File>) -> Unit) {
        val dir = lecDir
        if (dir == null || lecSegs.isEmpty()) { note("Пока нечего отправлять: начните лекцию."); return }
        if (lecLive && !lecPaused) lecPause()
        lecSay("Готовлю файлы…")
        thread {
            val files = ArrayList<File>()
            try {
                synchronized(lecLock) { try { lecOrigOut?.flush() } catch (e: Throwable) { } }
                lecSaveJson()
                val pcm = File(dir, "orig.pcm")
                val m4a = File(dir, "lecture_audio.m4a")
                if (pcm.exists() && pcm.length() > 3200) {
                    if (!m4a.exists() || m4a.lastModified() < pcm.lastModified()) lecEncodeM4a(pcm, m4a)
                    if (m4a.exists() && m4a.length() > 0) files.add(m4a)
                }
                val txt = File(dir, "lecture_text.txt")
                txt.writeText(lecPairsText(), Charsets.UTF_8)
                files.add(txt)
                lecSay("Файлы готовы: звук m4a и текст txt.")
            } catch (e: Throwable) { lecSay("Не удалось подготовить файлы: ${e.message}") }
            runOnUiThread { if (files.isNotEmpty()) cb(files) }
        }
    }

    private fun lecShare() {
        lecPrepareFiles { files ->
            try {
                val uris = ArrayList<Uri>(files.map { androidx.core.content.FileProvider.getUriForFile(this, "com.babelo.app.updates", it) })
                val i = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                    type = "*/*"; putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                    putExtra(Intent.EXTRA_SUBJECT, lecTitle); putExtra(Intent.EXTRA_TEXT, lecTitle)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(i, "Отправить лекцию (звук + текст)"))
            } catch (e: Throwable) { note("Не удалось открыть отправку: ${e.message}") }
        }
    }

    private fun lecListen() {
        lecPrepareFiles { files ->
            val f = files.firstOrNull { it.extension == "m4a" } ?: run { note("Звука пока нет: нажмите ▶ Старт и запишите лекцию."); return@lecPrepareFiles }
            try {
                val mp = android.media.MediaPlayer().apply { setDataSource(f.path); prepare(); start() }
                val h = Handler(Looper.getMainLooper())
                val time = TextView(this).apply { textSize = 22f; gravity = Gravity.CENTER; setTextColor(TtTheme.text); setPadding(0, dp(8), 0, dp(8)) }
                var alive = true
                val tick = object : Runnable {
                    override fun run() {
                        if (!alive) return
                        try {
                            val p = mp.currentPosition / 1000; val t = mp.duration / 1000
                            time.text = String.format("%d:%02d / %d:%02d", p / 60, p % 60, t / 60, t % 60)
                        } catch (e: Throwable) { }
                        h.postDelayed(this, 300)
                    }
                }
                fun b(t: String, onClick: () -> Unit) = Button(this).apply {
                    text = t; Pill.styleVivid(this, 0); minHeight = dp(44)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { setMargins(dp(3), 0, dp(3), 0) }
                    setOnClickListener { onClick() }
                }
                val row = LinearLayout(this).apply {
                    addView(b("⏪ 10") { try { mp.seekTo(maxOf(0, mp.currentPosition - 10000)) } catch (e: Throwable) { } })
                    addView(b("⏯") { try { if (mp.isPlaying) mp.pause() else mp.start() } catch (e: Throwable) { } })
                    addView(b("10 ⏩") { try { mp.seekTo(minOf(mp.duration, mp.currentPosition + 10000)) } catch (e: Throwable) { } })
                }
                val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(4), dp(16), dp(8)); addView(time); addView(row) }
                XD(this).setTitle("🎧 Запись лекции").setView(col).setNegativeButton("Закрыть", null)
                    .setOnDismissListener { alive = false; try { mp.stop() } catch (e: Throwable) { }; try { mp.release() } catch (e: Throwable) { } }.show()
                h.post(tick)
            } catch (e: Throwable) { note("Не удалось воспроизвести: ${e.message}") }
        }
    }

    /** «Сохранить»: лекция остаётся в «📚 Лекции», затем открывается её текст. */
    private fun lecSaveText() {
        if (lecDir == null || lecSegs.isEmpty()) { note("Пока нечего сохранять: начните лекцию."); return }
        lecPause()
        lecSaveJson()
        try { File(lecDir!!, "text.txt").writeText(lecTextNow()) } catch (e: Throwable) { }
        note("Лекция сохранена в «📚 Лекции».")
        lecOpenText()
    }

    private fun lecOpenText() {
        val dir = lecDir
        if (dir == null || lecSegs.isEmpty()) { note("Пока нет текста лекции."); return }
        lecSaveJson()
        val ls = langs.map { Pair(it.name, it.tag) }
        val host = object : DictHost {
            override fun check(langIdx: Int): String? {
                val size = whisperSize(); val l = langs[langIdx]
                if (!engineAvailable(size) || !whisperReady()) return "Для дозаписи голосом нужна офлайн-модель распознавания: ⚙ → «Модель офлайн-распознавания»."
                if (isParakeet(size) && l.tag.substringBefore('-') !in parakeetLangs) return "Модель Parakeet не знает язык «${l.name}». Выберите модель Whisper."
                return null
            }
            override fun asr(samples: FloatArray, langIdx: Int) = asrBlocking(samples, langs[langIdx])
            override fun translate(text: String, from: Int, to: Int) = translateBlocking(text, langs[from], langs[to])
            override fun speak(text: String, langIdx: Int) { this@TtActivity.speak(text, langs[langIdx]) }
            override fun stopSpeak() { try { neural?.stop() } catch (e: Throwable) { } }
            override fun foreground(on: Boolean) { }
            override fun micGranted() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            override fun askMic() { requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 6) }
        }
        Dictaphone(this, ls, host, langs.indexOf(lecDst), langs.indexOf(lecSrc), lecTextNow(), "📝 Текст лекции",
            onSave = { s -> try { File(dir, "text.txt").writeText(s) } catch (e: Throwable) { } },
            extra = Pair("📁 В папку (с аудио)") { lecSaveDialog() }).show()
    }

    // ---------- сохранение в выбранную папку ----------
    private fun lecSaveDialog() {
        if (lecDir == null || lecSegs.isEmpty()) { note("Пока нечего сохранять: начните лекцию."); return }
        lecPause()
        lecSaveJson()
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), dp(8)) }
        col.addView(TextView(this).apply {
            text = "Название лекции (так будет называться новая папка). Дальше откроется выбор места: там можно выбрать существующую папку или создать новую."
            textSize = 14f
        })
        val et = EditText(this).apply { setText(lecTitle); setSingleLine(true) }
        col.addView(et)
        XD(this).setTitle("💾 Сохранить лекцию").setView(col)
            .setPositiveButton("Выбрать папку…") { _, _ ->
                val nm = et.text.toString().trim()
                if (nm.isNotEmpty()) lecTitle = nm
                lecSaveJson()
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
                try { startActivityForResult(i, 5) } catch (e: Exception) { note("Не удалось открыть выбор папки.") }
            }
            .setNegativeButton("Отмена", null).show()
    }

    private fun writeWav(os: java.io.OutputStream, pcm: File, rate: Int) {
        val len = pcm.length()
        val h = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()); h.putInt((36 + len).toInt()); h.put("WAVE".toByteArray())
        h.put("fmt ".toByteArray()); h.putInt(16); h.putShort(1); h.putShort(1); h.putInt(rate); h.putInt(rate * 2)
        h.putShort(2); h.putShort(16)
        h.put("data".toByteArray()); h.putInt(len.toInt())
        os.write(h.array())
        pcm.inputStream().use { it.copyTo(os) }
    }

    private fun lecExport(tree: Uri) {
        val dir = lecDir ?: return
        lecSay("Сохраняю лекцию в выбранную папку…")
        thread {
            try {
                try {
                    contentResolver.takePersistableUriPermission(tree,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                } catch (e: Throwable) { }
                synchronized(lecLock) {
                    try { lecOrigOut?.flush() } catch (e: Throwable) { }
                    try { lecTransOut?.flush() } catch (e: Throwable) { }
                }
                lecSaveJson()
                val parent = android.provider.DocumentsContract.buildDocumentUriUsingTree(
                    tree, android.provider.DocumentsContract.getTreeDocumentId(tree))
                val name = lecTitle.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().ifEmpty { lecId }
                val folder = android.provider.DocumentsContract.createDocument(
                    contentResolver, parent, android.provider.DocumentsContract.Document.MIME_TYPE_DIR, name)
                    ?: throw Exception("не удалось создать папку «$name». Выберите другую папку (в корне «Загрузок» Android запрещает запись — создайте внутри неё свою папку)")
                fun put(mime: String, fname: String, body: (java.io.OutputStream) -> Unit) {
                    val u = android.provider.DocumentsContract.createDocument(contentResolver, folder, mime, fname)
                        ?: throw Exception("не удалось создать файл $fname")
                    val os = contentResolver.openOutputStream(u) ?: throw Exception("не удалось записать $fname")
                    os.use { body(it) }
                }
                val orig = StringBuilder()
                val trTexts = HashMap<String, StringBuilder>()
                synchronized(lecLock) {
                    for (sg in lecSegs) orig.append("[").append(fmtMs(sg.startMs)).append("] ").append(sg.text).append("\n")
                    for ((tag, list) in lecTr) {
                        val sb = StringBuilder()
                        for (i in lecSegs.indices) {
                            val t = list.getOrNull(i) ?: ""
                            if (t.isNotEmpty()) sb.append("[").append(fmtMs(lecSegs[i].startMs)).append("] ").append(t).append("\n")
                        }
                        if (sb.isNotEmpty()) trTexts[tag] = sb
                    }
                }
                put("text/plain", "original.txt") { it.write(orig.toString().toByteArray()) }
                put("text/plain", "lecture_text.txt") { it.write(lecPairsText().toByteArray(Charsets.UTF_8)) }
                try {
                    val pcm0 = File(dir, "orig.pcm"); val m4a0 = File(dir, "lecture_audio.m4a")
                    if (pcm0.exists() && pcm0.length() > 3200) {
                        if (!m4a0.exists() || m4a0.lastModified() < pcm0.lastModified()) lecEncodeM4a(pcm0, m4a0)
                        put("audio/mp4", "lecture_audio.m4a") { it.write(m4a0.readBytes()) }
                    }
                } catch (e: Throwable) { }
                val origPcm = File(dir, "orig.pcm")
                if (origPcm.exists() && origPcm.length() > 0) put("audio/wav", "original.wav") { writeWav(it, origPcm, 16000) }
                for ((tag, sb) in trTexts) {
                    put("text/plain", "translation_$tag.txt") { it.write(sb.toString().toByteArray()) }
                    val pcm = File(dir, "trans_$tag.pcm")
                    if (pcm.exists() && pcm.length() > 0) {
                        val rate = synchronized(lecLock) { lecRates[tag] ?: 22050 }
                        put("audio/wav", "translation_$tag.wav") { writeWav(it, pcm, rate) }
                    }
                }
                put("application/json", "lecture.json") { it.write(File(dir, "lecture.json").readBytes()) }
                lecSay("Готово: лекция сохранена в папку «$name» (тексты .txt, аудио .wav).")
            } catch (e: Throwable) {
                lecSay("Не удалось сохранить: ${e.message}")
            }
        }
    }

    // ---------------------------------------------------------------- перевод (онлайн: Google → Microsoft Edge)
    private fun translate(side: Int, text: String, a: Lang, b: Lang) {
        botTv.text = "Перевожу…"
        if (useOffline()) { translateMl(side, text, a, b); return }
        thread {
            var r: String? = try { googleTranslate(text, a, b) } catch (e: Exception) { null }
            if (r.isNullOrBlank()) r = try { edgeTranslate(text, a, b) } catch (e: Exception) { null }
            val res = r
            runOnUiThread {
                if (!res.isNullOrBlank()) { show(side, text, res, a, b); speak(res, b) }
                else translateMl(side, text, a, b)
            }
        }
    }

    private fun gcode(l: Lang) = l.tag.substringBefore('-').let { if (it == "zh") "zh-CN" else it }

    private fun googleTranslate(text: String, a: Lang, b: Lang): String? {
        val u = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=${gcode(a)}&tl=${gcode(b)}&dt=t&q=" +
            java.net.URLEncoder.encode(text, "UTF-8")
        val c = URL(u).openConnection() as HttpURLConnection
        c.connectTimeout = 8000; c.readTimeout = 8000
        c.setRequestProperty("User-Agent", "Mozilla/5.0")
        if (c.responseCode != 200) return null
        val arr = JSONArray(c.inputStream.bufferedReader().readText()).getJSONArray(0)
        val sb = StringBuilder()
        for (i in 0 until arr.length()) sb.append(arr.getJSONArray(i).optString(0))
        return sb.toString().trim()
    }

    private var edgeToken: String? = null
    private fun ecode(l: Lang) = l.tag.substringBefore('-').let { if (it == "zh") "zh-Hans" else it }

    private fun edgeTranslate(text: String, a: Lang, b: Lang): String? {
        if (edgeToken == null) {
            val t = URL("https://edge.microsoft.com/translate/auth").openConnection() as HttpURLConnection
            t.connectTimeout = 8000; t.readTimeout = 8000
            t.setRequestProperty("User-Agent", "Mozilla/5.0")
            if (t.responseCode != 200) return null
            edgeToken = t.inputStream.bufferedReader().readText().trim()
        }
        val u = "https://api-edge.cognitive.microsofttranslator.com/translate?from=${ecode(a)}&to=${ecode(b)}&api-version=3.0"
        val c = URL(u).openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true
        c.connectTimeout = 8000; c.readTimeout = 8000
        c.setRequestProperty("Authorization", "Bearer $edgeToken")
        c.setRequestProperty("Content-Type", "application/json")
        c.outputStream.use { it.write(JSONArray().put(JSONObject().put("Text", text)).toString().toByteArray()) }
        if (c.responseCode == 401) { edgeToken = null; return null }
        if (c.responseCode != 200) return null
        return JSONArray(c.inputStream.bufferedReader().readText())
            .getJSONObject(0).getJSONArray("translations").getJSONObject(0).getString("text")
    }

    private fun show(side: Int, text: String, res: String, a: Lang, b: Lang) {
        if (side == 0) { botText = text; topText = res } else { topText = text; botText = res }
        lastSide = side; prefs.edit().putInt("last_side", side).apply()
        botTv.text = botText; topTv.text = topText
        prefs.edit().putString("last_bot", botText).putString("last_top", topText).apply()
        val h = loadHist()
        h.add(0, JSONObject().put("src", a.name).put("dst", b.name).put("text", text).put("tr", res)
            .put("fav", false).put("time", SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(Date())))
        saveHist(h)
    }

    // ---------------------------------------------------------------- озвучка
    private val neural: NeuralTts? by lazy {
        try { Class.forName("com.babelo.app.tt.PiperImpl").getDeclaredConstructor().newInstance() as NeuralTts }
        catch (e: Throwable) { null }
    }
    private val neuralLock = Any()
    private var loadedModel = ""

    private fun voiceDir(v: Voice) = File(modelsRoot(), "piper/" + v.id)
    private fun voiceReady(v: Voice) = File(voiceDir(v), "model.onnx").exists() && File(modelsRoot(), "espeak-ng-data").exists()
    private fun selectedVoice(l: Lang): Voice? {
        val key = l.tag.substringBefore('-')
        val list = voicesFor(key); if (list.isEmpty()) return null
        val id = com.babelo.app.Cfg.voiceId(this, key)                   // выбор голоса общий для всех направлений
        if (id == null || id.startsWith("sys")) return null              // «системный голос телефона»
        return list.firstOrNull { it.id == id } ?: list[0]
    }

    private fun initTts(engine: String?) {
        ttsEngine = engine
        val cb = TextToSpeech.OnInitListener { st ->
            if (st == TextToSpeech.SUCCESS) { ttsReady = true; runSetup() }
            else if (engine != null) initTts(null)
        }
        tts = if (engine != null) TextToSpeech(this, cb, engine) else TextToSpeech(this, cb)
    }

    private fun sherpaInfo(): String =
        try { assets.open("sherpa.txt").bufferedReader().readText().trim() } catch (e: Exception) { "нет" }

    private fun variantInfo(): String = try {
        when (assets.open("variant.txt").bufferedReader().readText().trim()) {
            "full" -> "полная (нейроголоса + офлайн-распознавание)"
            "noparakeet" -> "без Parakeet (есть Whisper и нейроголоса)"
            "tts" -> "без офлайн-распознавания (только нейроголоса)"
            "none" -> "без sherpa-onnx (нет ни нейроголосов, ни офлайн-распознавания)"
            else -> "неизвестно"
        }
    } catch (e: Exception) { "неизвестно" }

    private fun note(msg: String) { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }

    private fun ttsStatus(msg: String) { runOnUiThread { ttsInfo.text = (if (asrNote.isNotEmpty()) "$asrNote · " else "") + msg } }

    private fun systemSpeak(text: String, l: Lang): Boolean {
        val t = tts
        if (t == null || !ttsReady) return false
        val r = t.setLanguage(Locale.forLanguageTag(l.tag))
        if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) return false
        t.speak(text, TextToSpeech.QUEUE_FLUSH, ttsParams(), "u")
        ttsStatus("🔊 Системный синтезатор")
        return true
    }

    private fun speakNeural(n: NeuralTts, v: Voice, text: String, l: Lang) {
        ttsStatus("🔊 Нейроголос «${v.title}»: готовлю звук…")
        thread {
            try {
                val sec = synchronized(neuralLock) {
                    n.stop()
                    if (loadedModel != v.model) {
                        if (!n.load(voiceDir(v).absolutePath)) throw Exception("файлы голоса не найдены")
                        loadedModel = v.model
                    }
                    n.speak(text)
                }
                if (sec <= 0f) throw Exception("голос вернул пустой звук")
                ttsStatus("🔊 Нейроголос «${v.title}» (" + String.format("%.1f", sec) + " с)")
            } catch (e: Throwable) {
                loadedModel = ""
                runOnUiThread {
                    ttsInfo.text = "🔇 Нейроголос не сработал"
                    XD(this).setTitle("Нейроголос не сработал")
                        .setMessage("${e.javaClass.simpleName}: ${e.message}\n\nПришлите этот текст разработчику. Пробую системный синтезатор.")
                        .setPositiveButton("OK", null).show()
                    if (!systemSpeak(text, l)) ttsInfo.text = "🔇 Озвучки нет: нейроголос не сработал, а у системы нет голоса"
                }
            }
        }
    }

    private fun ttsParams() = android.os.Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, TtVol.gain) }

    private fun speak(text: String, l: Lang) {
        if (text.isBlank()) return
        if (TtVol.gain <= 0.001f) { ttsStatus("🔇 Озвучка выключена (ползунок громкости)"); return }
        val n = neural
        val v = selectedVoice(l)
        val wantNeural = prefs.getString("tts", "neural") == "neural"
        if (wantNeural && n != null && v != null && voiceReady(v)) { speakNeural(n, v, text, l); return }
        if (systemSpeak(text, l)) return
        // у системного синтезатора нет голоса для языка — берём нейроголос, если он скачан
        if (n != null && v != null && voiceReady(v)) { speakNeural(n, v, text, l); return }
        val why = when {
            n == null -> "нейроголоса недоступны в этой сборке"
            v == null -> "для языка «${l.name}» нет нейроголоса, а у системы нет голоса"
            else -> "голос «${v.title}» не скачан (⋮ → Озвучка → Выбрать голос)"
        }
        ttsStatus("🔇 Нет озвучки: $why")
        note("Нет озвучки: $why")
    }

    private fun downloadVoice(v: Voice, then: (() -> Unit)? = null) {
        val k = "Голос: ${v.title}"
        if (tasks.containsKey(k)) return
        taskStart(k, 0, 1800000)
        thread {
            try {
                val sv = com.babelo.app.ModelStore.Voice(v.id, v.title, v.model)
                com.babelo.app.ModelStore.downloadVoice(this, sv) { p -> runOnUiThread { taskStart(k, p) } }
                runOnUiThread { taskDone(k, "Голос «${v.title}» установлен ✓ Он работает без интернета и общий для всех направлений."); then?.invoke() }
            } catch (e: Throwable) {
                runOnUiThread { taskDone(k, "Не удалось скачать голос «${v.title}»: ${e.message}") }
            }
        }
    }

    private fun untarBz2(src: File, dest: File) {
        org.apache.commons.compress.archivers.tar.TarArchiveInputStream(
            org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream(src.inputStream().buffered())
        ).use { tis ->
            var e = tis.nextTarEntry
            while (e != null) {
                val f = File(dest, e.name)
                if (!f.canonicalPath.startsWith(dest.canonicalPath)) throw Exception("bad archive")
                if (e.isDirectory) f.mkdirs() else { f.parentFile?.mkdirs(); f.outputStream().use { tis.copyTo(it) } }
                e = tis.nextTarEntry
            }
        }
    }

    private fun sample(l: Lang) { speak(sampleText[l.tag.substringBefore('-')] ?: "Test", l) }

    private fun sampleCurrent() {
        val cands = listOf(dst(), src()).distinct().filter { selectedVoice(it) != null }
        val l = cands.firstOrNull { c -> selectedVoice(c)?.let { voiceReady(it) } == true } ?: cands.firstOrNull()
        if (l == null) { note("Для выбранных языков нет нейросетевых голосов. Выберите голос: ⋮ → Озвучка → Выбрать голос."); return }
        sample(l)
    }

    private fun showDiag() {
        val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        val vol = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
        val mx = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
        val ready = voices.values.flatten().filter { voiceReady(it) }.joinToString { it.title }
        val msg = "Сборка: " + variantInfo() + "\n" +
            "sherpa-onnx: " + sherpaInfo() + "\n" +
            "Нейроголоса в этой сборке: " + (if (neural != null) "да" else "НЕТ") + "\n" +
            "Тип озвучки: " + (if (prefs.getString("tts", "neural") == "neural") "нейросетевой" else "системный") + "\n" +
            "Скачанные голоса: " + (if (ready.isEmpty()) "нет" else ready) + "\n" +
            "Системный синтезатор: " + (if (ttsReady) "готов" else "не готов") + (ttsEngine?.let { " ($it)" } ?: " (по умолчанию)") + "\n" +
            "Громкость мультимедиа: $vol из $mx" + (if (vol == 0) " — ВЫКЛЮЧЕНА!" else "")
        XD(this).setTitle("Проверка озвучки").setMessage(msg).setPositiveButton("OK", null).show()
    }

    /** Один раз: модели и голоса, скачанные раньше отдельно в переводчике, переносятся в общую базу. */
    private fun migrateOldModels() {
        try {
            val root = modelsRoot()
            File(filesDir, "whisper").listFiles()?.forEach { d ->
                if (!d.isDirectory || !File(d, ".ok").exists()) return@forEach
                val par = d.name == "parakeet"
                val dst = if (par) File(root, "parakeet") else File(root, "whisper")
                d.walkTopDown().filter { it.isFile && (it.name.endsWith(".onnx") || it.name.endsWith("tokens.txt")) }.forEach { f ->
                    val target = File(dst, if (par) f.name else (if (f.name.startsWith(d.name + "-")) f.name else d.name + "-" + f.name.substringAfter('-', f.name)))
                    if (!target.exists()) { target.parentFile!!.mkdirs(); f.copyTo(target) }
                }
                d.deleteRecursively()
            }
            File(filesDir, "piper").listFiles()?.forEach { d ->
                val onnx = d.walkTopDown().firstOrNull { it.isFile && it.name.endsWith(".onnx") } ?: return@forEach
                val id = d.name.removePrefix("vits-piper-")
                val vd = File(root, "piper/$id")
                if (!File(vd, "model.onnx").exists()) { vd.mkdirs(); onnx.copyTo(File(vd, "model.onnx")); File(onnx.parentFile, "tokens.txt").takeIf { it.exists() }?.copyTo(File(vd, "tokens.txt"), true) }
                val es = File(onnx.parentFile, "espeak-ng-data")
                if (es.exists() && !File(root, "espeak-ng-data").exists()) es.copyRecursively(File(root, "espeak-ng-data"))
                d.deleteRecursively()
            }
        } catch (e: Throwable) { }
    }

    private fun showVoiceDialog() {
        val neuralOn = prefs.getString("tts", "neural") == "neural"
        val items = arrayOf(
            "Тип озвучки: " + if (neuralOn) "НЕЙРОСЕТЕВОЙ ГОЛОС, офлайн (переключить на системный)" else "СИСТЕМНЫЙ (переключить на нейросетевой)",
            "Выбрать голос…",
            "Прослушать текущий голос",
            "Проверка озвучки (диагностика)")
        XD(this)
            .setTitle("Озвучка" + if (neural == null) " (нейроголоса недоступны в этой сборке)" else "")
            .setItems(items) { _, i ->
                when (i) {
                    0 -> { prefs.edit().putString("tts", if (neuralOn) "system" else "neural").apply()
                           Toast.makeText(this, if (neuralOn) "Системная озвучка" else "Нейросетевой голос", Toast.LENGTH_SHORT).show()
                           wizardSeen.clear(); runSetup() }
                    1 -> pickVoiceLang()
                    2 -> sampleCurrent()
                    3 -> showDiag()
                }
            }.show()
    }

    private fun pickVoiceLang() {
        val ls = langs.filter { voicesFor(it.tag.substringBefore('-')).isNotEmpty() }
        val labels = ls.map { it.name + " — " + (selectedVoice(it)?.title ?: "") }.toTypedArray()
        XD(this).setTitle("Язык озвучки").setItems(labels) { _, i -> showVoices(ls[i]) }.show()
    }

    private fun showVoices(l: Lang) {
        val key = l.tag.substringBefore('-')
        val list = voicesFor(key); if (list.isEmpty()) return
        val cur = list.indexOfFirst { it.id == selectedVoice(l)?.id }
        val labels = list.map { it.title + if (voiceReady(it)) "   ✓ скачан" else "   — скачать (~70 МБ)" }.toTypedArray()
        XD(this).setTitle("Голос: ${l.name}")
            .setSingleChoiceItems(labels, cur) { d, i ->
                val v = list[i]
                com.babelo.app.Cfg.p(this).edit().putString("voice_$key", v.id).apply(); prefs.edit().putString("tts", "neural").apply()
                d.dismiss()
                if (voiceReady(v)) sample(l) else downloadVoice(v) { sample(l) }
            }.show()
    }

    // ---------------------------------------------------------------- мастер настройки
    private val wizardSeen = HashSet<String>()
    private var dialogOpen = false
    private var resumeWizard = false

    private fun installed(pkg: String) =
        try { packageManager.getPackageInfo(pkg, 0); true } catch (e: Exception) { false }

    private fun openPlay(pkg: String) {
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$pkg"))) }
        catch (e: Exception) {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$pkg")))
        }
    }

    private fun ask(key: String, title: String, msg: String, yes: String, action: () -> Unit): Boolean {
        if (dialogOpen) return true
        if (!wizardSeen.add(key)) return false
        dialogOpen = true
        var answered = false
        XD(this).setTitle(title).setMessage(msg)
            .setPositiveButton(yes) { _, _ ->
                answered = true; dialogOpen = false; resumeWizard = true
                try { action() } catch (e: Exception) { resumeWizard = false; runSetup() }
            }
            .setNegativeButton("Позже") { _, _ -> }
            .setOnDismissListener { if (!answered) { dialogOpen = false; runSetup() } }
            .show()
        return true
    }

    private fun runSetup() {
        if (dialogOpen) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
            && wizardSeen.add("mic")) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2); return
        }
        if (!installed(GOOGLE) && ask("g", "Нужно приложение Google",
                "Для распознавания речи нужно приложение «Google». Открыть Google Play? Останется нажать «Установить».",
                "Да, открыть") { openPlay(GOOGLE) }) return
        if (engineAvailable(whisperSize()) && !whisperReady() && hasNet() && ask("off", "Офлайн-режим",
                "Скачать распознавание речи для работы без интернета (модель ${whisperSize()}, около ${whisperMb(whisperSize())} МБ, лучше по Wi-Fi)? Перевод и голоса для выбранных языков скачаются сами.",
                "Да, скачать") { prepareOffline() }) return
        val neuralOn = prefs.getString("tts", "neural") == "neural" && neural != null
        if (neuralOn) {
            for (l in listOf(src(), dst()).distinct()) {
                val v = selectedVoice(l) ?: continue
                if (!voiceReady(v) && ask("pv:" + v.id, "Нейросетевой голос",
                        "Скачать голос «${v.title}» для языка «${l.name}» (около 70 МБ)? Он работает без интернета.",
                        "Да, скачать") { downloadVoice(v) }) return
            }
        } else {
            if (!installed(GTTS) && ask("t", "Голоса Google",
                    "Для озвучки нужны «Службы речи от Google». Открыть Google Play? Останется нажать «Установить».",
                    "Да, открыть") { openPlay(GTTS) }) return
            if (ttsReady) {
                val miss = listOf(src(), dst()).filter {
                    tts?.isLanguageAvailable(Locale.forLanguageTag(it.tag)) == TextToSpeech.LANG_MISSING_DATA
                }
                if (miss.isNotEmpty() && ask("v:" + miss.joinToString { it.tag }, "Голоса для озвучки",
                        "Нужно скачать голоса: ${miss.joinToString { it.name }}. Открыть список голосов? Нажмите на язык и значок загрузки.",
                        "Да, открыть") { startActivity(Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA)) }) return
            }
        }
    }

    // страховка: языки записываются при уходе с экрана и при закрытии приложения
    private fun saveLangs() {
        if (!::spSrc.isInitialized || !::spDst.isInitialized) return
        val a = spSrc.selectedItemPosition.coerceIn(0, langs.size - 1)
        val b = spDst.selectedItemPosition.coerceIn(0, langs.size - 1)
        prefs.edit().putInt("lang_src", a).putString("lang_src_tag", langs[a].tag)
            .putInt("lang_dst", b).putString("lang_dst_tag", langs[b].tag).commit()
    }

    override fun onPause() { saveLangs(); super.onPause() }

    override fun onStop() { saveLangs(); super.onStop() }

    override fun onResume() {
        super.onResume()
        val rw = resumeWizard; resumeWizard = false
        pendingApk?.let { f ->
            if (Build.VERSION.SDK_INT < 26 || packageManager.canRequestPackageInstalls()) { pendingApk = null; installApk(f) }
        }
        if (ttsEngine != GTTS && ttsRetry < 3 && installed(GTTS)) {
            ttsRetry++; ttsReady = false; tts?.shutdown(); initTts(GTTS); return
        }
        if (rw) runSetup()
    }

    // ---------------------------------------------------------------- индикатор загрузок
    private val tasks = LinkedHashMap<String, Int>()
    private var totalTasks = 0
    private var doneTasks = 0
    private var startMs = 0L
    private var ticking = false
    private val tick: Runnable = object : Runnable {
        override fun run() {
            if (tasks.isNotEmpty()) { showTasks(); ui.postDelayed(this, 1000) } else ticking = false
        }
    }

    private fun taskStart(key: String, pct: Int = -1, timeoutMs: Long = 180000) {
        if (!tasks.containsKey(key)) {
            if (tasks.isEmpty()) { totalTasks = 0; doneTasks = 0; startMs = System.currentTimeMillis() }
            totalTasks++
            ui.postDelayed({
                if (tasks.containsKey(key)) taskDone(key, "$key: загрузка идёт в фоне.")
            }, timeoutMs)
        }
        tasks[key] = pct
        showTasks()
        if (!ticking) { ticking = true; ui.postDelayed(tick, 1000) }
    }

    private fun taskDone(key: String, msg: String) {
        if (tasks.remove(key) != null) doneTasks++
        if (tasks.isEmpty()) { pb.visibility = View.GONE; botTv.text = msg } else showTasks()
    }

    private fun showTasks() {
        val sec = ((System.currentTimeMillis() - startMs) / 1000).toInt()
        val lines = tasks.entries.joinToString("\n") { it.key + if (it.value >= 0) " — ${it.value}%" else "…" }
        botTv.text = lines + "\n\nЗагружено $doneTasks из $totalTasks · прошло %d:%02d\nПодождите, пожалуйста".format(sec / 60, sec % 60)
        pb.visibility = View.VISIBLE
        val partial = tasks.values.filter { it >= 0 }.sum() / 100.0
        if (totalTasks <= 1 && partial == 0.0) pb.isIndeterminate = true
        else {
            pb.isIndeterminate = false
            pb.progress = (((doneTasks + partial) / totalTasks) * 100).toInt().coerceIn(0, 100)
        }
    }

    // ---------------------------------------------------------------- обновление приложения
    private var pendingApk: File? = null

    private val installReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    @Suppress("DEPRECATION")
                    val conf = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                    conf?.let { it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); startActivity(it) }
                }
                PackageInstaller.STATUS_SUCCESS -> botTv.text = "Обновление установлено ✓"
                else -> botTv.text = "Не удалось установить обновление: " +
                    i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) +
                    ". Если это ошибка подписи — удалите старую версию и поставьте новую вручную."
            }
        }
    }

    private fun autoMaintenance() { if (prefs.getBoolean("auto", true)) checkUpdate(true) }

    private fun checkUpdate(silent: Boolean) {
        if (silent) com.babelo.app.Updater.autoCheck(this) else com.babelo.app.Updater.run(this) { s -> botTv.text = s }
    }

    private fun askUpdate(remote: Int, url: String) {
        XD(this).setTitle("Доступно обновление")
            .setMessage("Новая версия $remote (у вас ${com.babelo.app.Updater.current(this)}). Скачать и установить?")
            .setPositiveButton("Да, обновить") { _, _ -> downloadApk(url) }
            .setNegativeButton("Позже", null).show()
    }

    private fun downloadApk(url: String) {
        taskStart("Обновление приложения", 0, 600000)
        thread {
            try {
                val c = URL(url).openConnection() as HttpURLConnection
                c.connectTimeout = 15000; c.readTimeout = 30000
                val total = c.contentLengthLong
                val f = File(cacheDir, "update.apk")
                c.inputStream.use { inp ->
                    f.outputStream().use { out ->
                        val buf = ByteArray(65536); var done = 0L; var last = -1
                        while (true) {
                            val n = inp.read(buf); if (n < 0) break
                            out.write(buf, 0, n); done += n
                            if (total > 0) {
                                val p = (done * 100 / total).toInt()
                                if (p != last) { last = p; runOnUiThread { taskStart("Обновление приложения", p, 600000) } }
                            }
                        }
                    }
                }
                runOnUiThread { taskDone("Обновление приложения", "Устанавливаю обновление…"); installApk(f) }
            } catch (e: Exception) {
                runOnUiThread { taskDone("Обновление приложения", "Ошибка загрузки обновления: ${e.message}") }
            }
        }
    }

    private fun installApk(f: File) {
        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            pendingApk = f
            botTv.text = "Разрешите приложению устанавливать обновления и вернитесь назад."
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            return
        }
        try {
            val pi = packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            val id = pi.createSession(params)
            pi.openSession(id).use { sess ->
                f.inputStream().use { inp ->
                    sess.openWrite("app.apk", 0, f.length()).use { out -> inp.copyTo(out); sess.fsync(out) }
                }
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                val pend = PendingIntent.getBroadcast(this, id, Intent(ACTION_INSTALL).setPackage(packageName), flags)
                sess.commit(pend.intentSender)
            }
            botTv.text = "Устанавливаю обновление…"
        } catch (e: Exception) { botTv.text = "Ошибка установки: ${e.message}" }
    }

    // ---------------------------------------------------------------- меню, настройки, история
    private fun menu(@Suppress("UNUSED_PARAMETER") anchor: View) = showSettings()

    /** Чувствительность микрофона 0–100 % (по умолчанию 100 — максимум: слышит издалека). Это верхний предел автоусиления тихого звука. */
    private fun micMaxGain(): Double = 1.0 + 59.0 * Math.pow(prefs.getInt("mic_sens", 100).coerceIn(0, 100) / 100.0, 2.0)

    private fun showMicSens() {
        val dens = resources.displayMetrics.density
        fun dp(v: Int) = (v * dens).toInt()
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), dp(8)) }
        val tv = TextView(this).apply { textSize = 15f; setTextColor(TtTheme.text) }
        val bar = SeekBar(this).apply {
            max = 100; progress = prefs.getInt("mic_sens", 100).coerceIn(0, 100)
            tv.text = "Чувствительность: $progress%" + if (progress == 100) " (максимум: слышит издалека)" else ""
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    tv.text = "Чувствительность: $p%" + if (p == 100) " (максимум: слышит издалека)" else ""
                    if (fromUser) prefs.edit().putInt("mic_sens", p).apply()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        box.addView(tv); box.addView(bar)
        box.addView(TextView(this).apply { text = "Выше — микрофон лучше слышит тихую и далёкую речь (телевизор, собеседник через комнату). Ниже — меньше лишних шумов."; textSize = 12f; setTextColor(TtTheme.sub); setPadding(0, dp(10), 0, 0) })
        XD(this).setTitle("🎚 Чувствительность микрофона").setView(box).setPositiveButton("Готово", null).show()
    }

    private fun showSettings() {
        val auto = prefs.getBoolean("auto", true)
        val tt = if (prefs.getString("tts", "neural") == "neural") "нейросетевой" else "системный"
        val items = arrayOf(
            "🎓 Непрерывный перевод (лекция)",
            "🎚 Чувствительность микрофона: ${prefs.getInt("mic_sens", 100)}%",
            "🕘 История",
            "🎨 Оформление (стиль, тёмный режим)",
            "Озвучка: $tt, голоса",
            "Офлайн: состояние и скачивание",
            "Всегда офлайн (без интернета): " + if (prefs.getBoolean("offline_only", false)) "ВКЛ" else "ВЫКЛ",
            "Модель офлайн-распознавания: ${whisperSize()}",
            "Автообновление при запуске: " + if (auto) "ВКЛ" else "ВЫКЛ",
            "Распознавание речи онлайн: " + if (prefs.getBoolean("sys", false)) "СИСТЕМНОЕ ОКНО (переключить на встроенное)" else "ВСТРОЕННОЕ (переключить на системное окно)",
            "Мастер настройки (Google, голоса)",
            "Обновить приложение (версия ${com.babelo.app.Updater.current(this)})",
            "♻ Сбросить настройки по умолчанию")
        XD(this).setTitle("Настройки").pills().setItems(items) { _, i ->
            when (i) {
                0 -> showLecture()
                1 -> showMicSens()
                2 -> showHist(false)
                3 -> showAppearance()
                4 -> showVoiceDialog()
                5 -> showOffline()
                6 -> { val v = !prefs.getBoolean("offline_only", false); prefs.edit().putBoolean("offline_only", v).apply()
                       Toast.makeText(this, if (v) "Всегда офлайн: включено" else "Офлайн только без сети", Toast.LENGTH_SHORT).show() }
                7 -> showWhisperSize()
                8 -> { prefs.edit().putBoolean("auto", !auto).apply()
                       Toast.makeText(this, if (!auto) "Автообновление включено" else "Автообновление выключено", Toast.LENGTH_SHORT).show() }
                9 -> { val v = !prefs.getBoolean("sys", false); prefs.edit().putBoolean("sys", v).apply(); failCount = 0
                       Toast.makeText(this, if (v) "Системное окно голосового ввода" else "Встроенное распознавание", Toast.LENGTH_LONG).show() }
                10 -> { wizardSeen.clear(); runSetup() }
                11 -> checkUpdate(false)
                12 -> resetSettings()
            }
        }.show()
    }

    // ---------------------------------------------------------------- оформление
    private fun showAppearance() {
        val names = TtTheme.styles.map { it.name }.toTypedArray()
        val items = arrayOf("Стиль цвета: " + TtTheme.styles[TtTheme.style].name,
            "Тёмный режим: " + if (TtTheme.dark) "ВКЛ" else "ВЫКЛ",
            "Сбросить оформление по умолчанию")
        XD(this).setTitle("Оформление").pills().setItems(items) { _, i ->
            when (i) {
                0 -> XD(this).setTitle("Стиль цвета").setSingleChoiceItems(names, TtTheme.style) { d, w ->
                        TtTheme.save(prefs, w, TtTheme.dark); d.dismiss(); recreate() }.show()
                1 -> { TtTheme.save(prefs, TtTheme.style, !TtTheme.dark); recreate() }
                2 -> { TtTheme.reset(prefs); Toast.makeText(this, "Оформление сброшено", Toast.LENGTH_SHORT).show(); recreate() }
            }
        }.show()
    }

    private fun resetSettings() {
        XD(this).setTitle("Сбросить настройки?")
            .setMessage("Все настройки программы вернутся к исходным (языки, озвучка, оформление, режимы). История переводов и скачанные модели останутся.")
            .setPositiveButton("Сбросить") { _, _ ->
                val keep = prefs.getString("h", null)
                val e = prefs.edit().clear(); if (keep != null) e.putString("h", keep); e.commit()
                TtTheme.load(prefs); Toast.makeText(this, "Настройки сброшены", Toast.LENGTH_SHORT).show(); recreate()
            }.setNegativeButton("Отмена", null).show()
    }

    private fun loadHist(): MutableList<JSONObject> {
        val arr = JSONArray(prefs.getString("h", "[]"))
        return MutableList(arr.length()) { arr.getJSONObject(it) }
    }

    private fun saveHist(l: List<JSONObject>) { prefs.edit().putString("h", JSONArray(l).toString()).apply() }

    private fun fav() {
        val h = loadHist(); if (h.isEmpty()) return
        val f = !h[0].optBoolean("fav"); h[0].put("fav", f); saveHist(h)
        Toast.makeText(this, if (f) "★ В избранном" else "Убрано из избранного", Toast.LENGTH_SHORT).show()
    }

    private fun showHist(onlyFav: Boolean) {
        val items = loadHist().filter { !onlyFav || it.optBoolean("fav") }
        if (items.isEmpty()) { Toast.makeText(this, "Пусто", Toast.LENGTH_SHORT).show(); return }
        val labels = items.map { (if (it.optBoolean("fav")) "★ " else "") + it.getString("time") + "\n" + it.getString("text") + "  →  " + it.getString("tr") }
        XD(this).setTitle(if (onlyFav) "Избранное" else "История")
            .setItems(labels.toTypedArray()) { _, i ->
                val h = items[i]
                spSrc.setSelection(langs.indexOfFirst { it.name == h.getString("src") })
                spDst.setSelection(langs.indexOfFirst { it.name == h.getString("dst") })
                botText = h.getString("text"); topText = h.getString("tr")
                botTv.text = botText; topTv.text = topText
            }.show()
    }

    private fun swap() {
        val a = spSrc.selectedItemPosition; spSrc.setSelection(spDst.selectedItemPosition); spDst.setSelection(a)
    }

    private fun clearAll() {
        topText = ""; botText = ""; topTv.text = "Собеседник…"; botTv.text = "Нажмите микрофон"
        prefs.edit().remove("last_bot").remove("last_top").apply()
    }

    private var inlineEd: EditText? = null

    /** Нажатие на текст: он становится редактируемым на том же месте. «Готово» на клавиатуре или уход фокуса — сохранить. */
    private fun inlineEdit(bottom: Boolean) {
        val tv = if (bottom) botTv else topTv
        val cur = if (bottom) botText else topText
        if (cur.isBlank()) { Toast.makeText(this, "Пока нечего исправлять", Toast.LENGTH_SHORT).show(); return }
        if (inlineEd != null) return
        val parent = tv.parent as? ViewGroup ?: return
        val idx = parent.indexOfChild(tv)
        val isOrig = if (bottom) lastSide == 0 else lastSide == 1
        val et = EditText(this).apply {
            setText(cur); setSelection(cur.length); textSize = tv.textSize / resources.displayMetrics.scaledDensity
            setTextColor(tv.currentTextColor); gravity = tv.gravity; setPadding(tv.paddingLeft, tv.paddingTop, tv.paddingRight, tv.paddingBottom)
            background = GradientDrawable().apply { setColor(0x33FFFFFF); cornerRadius = dp(10).toFloat(); setStroke(dp(2), TtTheme.main) }
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
            setHorizontallyScrolling(false); maxLines = 8
            layoutParams = tv.layoutParams
        }
        var done = false
        fun finish(commit: Boolean) {
            if (done) return; done = true
            val nt = et.text.toString().trim()
            val i2 = parent.indexOfChild(et)
            if (i2 >= 0) { parent.removeViewAt(i2); parent.addView(tv, i2) }
            inlineEd = null
            (getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(et.windowToken, 0)
            if (!commit || nt.isEmpty() || nt == cur) return
            if (bottom) { botText = nt; botTv.text = nt } else { topText = nt; topTv.text = nt }
            saveEdited()
            if (isOrig) {                                                  // исправленный оригинал переводим заново на другую сторону
                val (from, to) = if (bottom) src() to dst() else dst() to src()
                val oppTv = if (bottom) topTv else botTv
                oppTv.text = "Перевожу…"
                thread {
                    val r = try { translateBlocking(nt, from, to) } catch (e: Exception) { null }
                    runOnUiThread {
                        if (r.isNullOrBlank()) { Toast.makeText(this, "Не удалось перевести заново (нет сети или модели)", Toast.LENGTH_LONG).show(); oppTv.text = if (bottom) topText else botText }
                        else { if (bottom) { topText = r; topTv.text = r } else { botText = r; botTv.text = r }; saveEdited(); speak(r, to) }
                    }
                }
            }
        }
        et.setOnEditorActionListener { _, a, _ -> if (a == android.view.inputmethod.EditorInfo.IME_ACTION_DONE) { finish(true); true } else false }
        et.setOnFocusChangeListener { _, f -> if (!f) finish(true) }
        parent.removeViewAt(idx); parent.addView(et, idx)
        inlineEd = et
        et.requestFocus()
        (getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).showSoftInput(et, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
    }

    /** Ручное исправление текста: оригинала или перевода. Можно сразу перевести исправленное заново на другую сторону. */
    private fun editText(bottom: Boolean) {
        val cur = if (bottom) botText else topText
        if (cur.isBlank()) { Toast.makeText(this, "Пока нечего исправлять", Toast.LENGTH_SHORT).show(); return }
        val isOrig = if (bottom) lastSide == 0 else lastSide == 1
        val et = EditText(this).apply {
            setText(cur); setSelection(cur.length); textSize = 18f; setTextColor(TtTheme.text)
            minLines = 3; gravity = Gravity.TOP; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        val cb = CheckBox(this).apply {
            text = "Перевести заново на другой язык"; setTextColor(TtTheme.text); isChecked = isOrig
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(6), dp(18), dp(6)); addView(et); addView(cb)
        }
        XD(this).setTitle(if (isOrig) "Исправить оригинал" else "Исправить перевод").setView(col)
            .setPositiveButton("Сохранить") { _, _ ->
                val nt = et.text.toString().trim(); if (nt.isEmpty()) return@setPositiveButton
                if (bottom) { botText = nt; botTv.text = nt } else { topText = nt; topTv.text = nt }
                saveEdited()
                if (cb.isChecked) {
                    val (from, to) = if (bottom) src() to dst() else dst() to src()
                    val oppTv = if (bottom) topTv else botTv
                    oppTv.text = "Перевожу…"
                    thread {
                        val r = try { translateBlocking(nt, from, to) } catch (e: Exception) { null }
                        runOnUiThread {
                            if (r.isNullOrBlank()) { Toast.makeText(this, "Не удалось перевести заново (нет сети или модели)", Toast.LENGTH_LONG).show(); oppTv.text = if (bottom) topText else botText }
                            else { if (bottom) { topText = r; topTv.text = r } else { botText = r; botTv.text = r }; saveEdited(); speak(r, to) }
                        }
                    }
                }
            }.setNegativeButton("Отмена", null).show()
    }

    /** Исправленные тексты запоминаются: последний показ и последняя запись истории. */
    private fun saveEdited() {
        prefs.edit().putString("last_bot", botText).putString("last_top", topText).apply()
        val h = loadHist(); if (h.isEmpty()) return
        val o = h[0]
        if (lastSide == 0) { o.put("text", botText); o.put("tr", topText) } else { o.put("text", topText); o.put("tr", botText) }
        saveHist(h)
    }

    /** Диктофон: речь → текст со знаками препинания (распознавание, перевод и озвучка — общие с остальным экраном). */
    private fun showDictaphone() {
        val ls = langs.map { Pair(it.name, it.tag) }
        val host = object : DictHost {
            override fun check(langIdx: Int): String? {
                val size = whisperSize(); val l = langs[langIdx]
                if (!engineAvailable(size) || !whisperReady()) return "Для диктофона нужна офлайн-модель распознавания: ⚙ → «Модель офлайн-распознавания» (лучше Whisper small или Parakeet v3)."
                if (isParakeet(size) && l.tag.substringBefore('-') !in parakeetLangs) return "Модель Parakeet не знает язык «${l.name}». Выберите модель Whisper."
                return null
            }
            override fun asr(samples: FloatArray, langIdx: Int) = asrBlocking(samples, langs[langIdx])
            override fun translate(text: String, from: Int, to: Int) = translateBlocking(text, langs[from], langs[to])
            override fun speak(text: String, langIdx: Int) { this@TtActivity.speak(text, langs[langIdx]) }
            override fun stopSpeak() { try { neural?.stop() } catch (e: Throwable) { } }
            override fun foreground(on: Boolean) = lecForeground(on)
            override fun micGranted() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            override fun askMic() { requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 6) }
        }
        Dictaphone(this, ls, host, spDst.selectedItemPosition, spSrc.selectedItemPosition).show()
    }

    private fun copy(s: String) {
        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("t", s))
        Toast.makeText(this, "Скопировано", Toast.LENGTH_SHORT).show()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() { if (inLecture) lecExit() else super.onBackPressed() }

    override fun onDestroy() {
        if (inst === this) inst = null
        try { lecStopAll() } catch (e: Throwable) { }
        try { unregisterReceiver(installReceiver) } catch (e: Exception) { }
        try { neural?.release() } catch (e: Throwable) { }
        try { unbindService(asrConn) } catch (e: Throwable) { }
        rec?.destroy(); tts?.shutdown()
        super.onDestroy()
    }
}


/** Окно с крестиком ✕ в правом верхнем углу (замена AlertDialog). */
class XD(private val ctx: Activity) {
    private var title = ""
    private var message: CharSequence? = null
    private var items: Array<String>? = null
    private var itemClick: ((DialogInterface, Int) -> Unit)? = null
    private var checked = -1
    private var pos: Pair<String, ((DialogInterface, Int) -> Unit)?>? = null
    private var neg: Pair<String, ((DialogInterface, Int) -> Unit)?>? = null
    private var body: View? = null
    private var onDismiss: (() -> Unit)? = null
    private var pillMode = false
    fun pills() = apply { pillMode = true }

    fun setTitle(t: CharSequence) = apply { title = t.toString() }
    fun setMessage(m: CharSequence) = apply { message = m }
    fun setCancelable(b: Boolean) = apply { }
    fun setView(v: View) = apply { body = v }
    fun setItems(arr: Array<String>, l: (DialogInterface, Int) -> Unit) = apply { items = arr; itemClick = l; checked = -1 }
    fun setSingleChoiceItems(arr: Array<String>, c: Int, l: (DialogInterface, Int) -> Unit) = apply { items = arr; itemClick = l; checked = maxOf(c, 0) }
    fun setPositiveButton(t: String, l: ((DialogInterface, Int) -> Unit)?) = apply { pos = Pair(t, l) }
    fun setNegativeButton(t: String, l: ((DialogInterface, Int) -> Unit)?) = apply { neg = Pair(t, l) }
    fun setOnDismissListener(l: () -> Unit) = apply { onDismiss = l }

    fun show(): Dialog {
        val d = Dialog(ctx)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val dens = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * dens).toInt()
        val its = items
        val single = checked >= 0
        val tall = (its != null && its.size > 5) || (message?.length ?: 0) > 260 || body is ScrollView
        val bodyLp = if (tall) LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        else LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply { setColor(TtTheme.surface); cornerRadius = dp(20).toFloat(); setStroke(dp(1), TtTheme.deep) }
        }
        val head = LinearLayout(ctx).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(8), dp(8), dp(8))
            // шапка на сплошном тёмном фоне с белым заголовком — читается при любом стиле
            background = GradientDrawable().apply { setColor(TtTheme.deep); cornerRadii = floatArrayOf(dp(20).toFloat(), dp(20).toFloat(), dp(20).toFloat(), dp(20).toFloat(), 0f, 0f, 0f, 0f) }
            addView(TextView(ctx).apply {
                text = title; textSize = 19f; setTextColor(Color.WHITE); typeface = android.graphics.Typeface.DEFAULT_BOLD
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(TextView(ctx).apply {
                text = "✕"; textSize = 26f; setTextColor(Color.WHITE)
                setPadding(dp(14), dp(6), dp(14), dp(6))
                setOnClickListener { d.dismiss() }
            })
        }
        root.addView(head)
        val m = message
        if (m != null) {
            root.addView(ScrollView(ctx).apply {
                addView(TextView(ctx).apply { text = m; textSize = 15f; setTextColor(TtTheme.text); setPadding(dp(20), dp(8), dp(20), dp(12)) })
            }, bodyLp)
        }
        if (its != null && pillMode) {                                    // кнопки-«таблетки» как в Video Translation
            val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(4), dp(14), dp(10)) }
            its.forEachIndexed { i, label ->
                col.addView(Button(ctx).apply {
                    text = label; Pill.styleVivid(this, if (label.startsWith("♻")) 4 else i % 6)
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(0, dp(5), 0, dp(5)) }
                    setOnClickListener { itemClick?.invoke(d, i); d.dismiss() }
                })
            }
            root.addView(ScrollView(ctx).apply { addView(col) }, bodyLp)
        } else if (its != null) {
            val lv = ListView(ctx)
            lv.adapter = object : ArrayAdapter<String>(ctx, if (single) android.R.layout.simple_list_item_single_choice else android.R.layout.simple_list_item_1, its) {
                override fun getView(position: Int, cv: View?, parent: ViewGroup): View =
                    super.getView(position, cv, parent).also { (it as? TextView)?.setTextColor(TtTheme.text) }
            }
            if (single) { lv.choiceMode = ListView.CHOICE_MODE_SINGLE; lv.setItemChecked(checked, true) }
            lv.setOnItemClickListener { _, _, i, _ ->
                itemClick?.invoke(d, i)
                if (!single) d.dismiss()
            }
            root.addView(lv, bodyLp)
        }
        body?.let { root.addView(it, bodyLp) }
        if (pos != null || neg != null) {
            val row = LinearLayout(ctx).apply { gravity = Gravity.END; setPadding(dp(8), dp(4), dp(12), dp(10)) }
            fun btn(t: String, idx: Int, onClick: () -> Unit) = Button(ctx).apply {
                text = t; Pill.styleVivid(this, idx); minHeight = dp(42); textSize = 14f
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) }
                setOnClickListener { onClick() }
            }
            neg?.let { n -> row.addView(btn(n.first, 5) { n.second?.invoke(d, -2); d.dismiss() }) }
            pos?.let { p -> row.addView(btn(p.first, 1) { p.second?.invoke(d, -1); d.dismiss() }) }
            root.addView(row)
        }
        d.setContentView(root)
        d.setOnDismissListener { onDismiss?.invoke() }
        d.show()
        val dm = ctx.resources.displayMetrics
        d.window?.setLayout((dm.widthPixels * 0.92).toInt(),
            if (tall) (dm.heightPixels * 0.8).toInt() else ViewGroup.LayoutParams.WRAP_CONTENT)
        d.window?.setBackgroundDrawableResource(android.R.color.transparent)
        return d
    }
}

/** Кольцо вокруг микрофона: рисуется зелёная дуга, пока идёт запись; пульсирует от громкости голоса. */
class RingView(ctx: Context) : View(ctx) {
    private val d = ctx.resources.displayMetrics.density
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 5 * d; color = TtTheme.ringTrack
    }
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 6 * d; color = TtTheme.main; strokeCap = Paint.Cap.ROUND
    }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 3 * d; color = TtTheme.ringGlow
    }
    private var active = false
    private var progress = 0f
    private var level = 0f
    private var anim: ValueAnimator? = null

    fun begin(durationMs: Long) {
        anim?.cancel()
        active = true; progress = 0f; level = 0f
        anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs; interpolator = LinearInterpolator()
            addUpdateListener { progress = it.animatedValue as Float; invalidate() }
            start()
        }
        invalidate()
    }

    fun complete(onDone: () -> Unit) {
        if (!active) { onDone(); return }
        val from = progress
        anim?.cancel()
        anim = ValueAnimator.ofFloat(from, 1f).apply {
            duration = 250
            addUpdateListener { progress = it.animatedValue as Float; invalidate() }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) { onDone() }
            })
            start()
        }
    }

    fun end() { anim?.cancel(); anim = null; active = false; progress = 0f; level = 0f; invalidate() }

    fun setLevel(l: Float) { level = l.coerceIn(0f, 1f); invalidate() }

    override fun onDraw(c: Canvas) {
        if (!active) return
        val w = width.toFloat(); val h = height.toFloat()
        val r = minOf(w, h) / 2f - 8 * d
        if (r <= 0f) return
        c.drawCircle(w / 2, h / 2, r, track)
        c.drawCircle(w / 2, h / 2, r + 2 * d + level * 6 * d, glow)
        c.drawArc(RectF(w / 2 - r, h / 2 - r, w / 2 + r, h / 2 + r), -90f, 360f * progress, false, arc)
    }
}

/** Кнопка-микрофон: картинка + кольцо визуализации. Совместима с присвоением text = "⏹" / "🎙". */
class MicView(ctx: Context, sizeDp: Int, imgDp: Int, imgRes: Int) : FrameLayout(ctx) {
    private val dens = ctx.resources.displayMetrics.density
    private val ring = RingView(ctx)
    var text: CharSequence = "🎙"
        set(v) { field = v; if (v.toString() == "⏹") ring.begin(12000) else ring.end() }

    init {
        val s = (sizeDp * dens).toInt()
        layoutParams = LinearLayout.LayoutParams(s, s).apply { val m = (8 * dens).toInt(); setMargins(m, m, m, m) }
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL; setColor(TtTheme.card); setStroke((3 * dens).toInt(), TtTheme.main)
        }
        addView(ring, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        val isz = (imgDp * dens).toInt()
        val iv: View = if (imgRes != 0) ImageView(ctx).apply {
            setImageResource(imgRes); scaleType = ImageView.ScaleType.FIT_CENTER
        } else TextView(ctx).apply { setText("🎙"); textSize = 28f; gravity = Gravity.CENTER }
        addView(iv, FrameLayout.LayoutParams(isz, isz, Gravity.CENTER))
    }

    fun level(l: Float) = ring.setLevel(l)
    fun complete(onDone: () -> Unit) = ring.complete(onDone)
}
