package com.babelo.app

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.*

/** Menu that slides out from the right edge over any app (video keeps playing underneath). */
object MenuOverlay {
    private val h = Handler(Looper.getMainLooper())
    private var v: View? = null
    val isShown get() = v != null

    fun show(c: Context) { h.post {
        if (v != null) return@post
        val ctx = c.applicationContext
        val d = ctx.resources.displayMetrics.density
        fun dp(x: Int) = (x * d).toInt()
        val p = Cfg.p(ctx)
        val panel = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(16), dp(16), dp(16))
            setBackgroundColor(Color.argb(238, 28, 28, 32))
        }
        fun label(t: String) = TextView(ctx).apply { text = t; setTextColor(Color.WHITE); textSize = 14f; setPadding(0, dp(10), 0, 0) }
        var pillN = 0
        fun button(t: String, f: () -> Unit) = Button(ctx).apply {
            text = t; isAllCaps = false; setOnClickListener { f() }
            Pill.style(this, pillN++ % 5)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
        }
        fun slider(name: String, min: Int, max: Int, key: String, def: Int, fmt: (Int) -> String) {
            val cur = p.getInt(key, def)
            val t = label("$name: ${fmt(cur)}")
            val sb = SeekBar(ctx).apply {
                this.max = max - min; progress = cur - min
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: SeekBar?, v: Int, u: Boolean) { t.text = "$name: ${fmt(v + min)}"; p.edit().putInt(key, v + min).apply() }
                    override fun onStartTrackingTouch(s: SeekBar?) {}
                    override fun onStopTrackingTouch(s: SeekBar?) {}
                })
            }
            panel.addView(t); panel.addView(sb)
        }
        val header = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        header.addView(android.widget.ImageView(ctx).apply { setImageResource(R.drawable.babelo_banner); adjustViewBounds = true; scaleType = android.widget.ImageView.ScaleType.FIT_CENTER },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(TextView(ctx).apply {                                   // ✕ top right: fold the menu away
            text = "✕"; textSize = 22f; setTextColor(Color.WHITE); setPadding(dp(16), dp(4), dp(4), dp(4))
            setOnClickListener { hide(ctx) }
        })
        panel.addView(header)
        val top = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        fun small(t: String, style: Int, f: () -> Unit) = Button(ctx).apply {
            text = t; isAllCaps = false; textSize = 13f; setOnClickListener { f() }; Pill.style(this, style)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { topMargin = dp(8); marginEnd = dp(4) }
        }
        top.addView(small("◀ Назад", 5) { hide(ctx); Launcher.show(ctx) })
        top.addView(small("▶ Начать перевод", 1) { hide(ctx); Toggle.begin(ctx) })
        top.addView(small("■ Стоп", 4) { Toggle.stopNow(ctx) })
        panel.addView(top)
        panel.addView(button("🔇 Выключить / включить звук оригинала") {
            val off = Duck.toggleOriginal(ctx)
            android.widget.Toast.makeText(ctx, if (off) "Оригинал выключен (слышен только перевод)" else "Оригинал включён", android.widget.Toast.LENGTH_SHORT).show()
        })
        val modeNames = listOf("Режим: непрерывный (подгрузка, потом только перевод)",
            "Режим: прерывистый (оригинал, потом тот же отрывок с переводом)")
        val modeKeys = listOf("continuous", "interrupted")
        val mb = button(modeNames[modeKeys.indexOf(Cfg.mode(ctx)).coerceAtLeast(0)]) {}
        mb.setOnClickListener {
            val i = (modeKeys.indexOf(Cfg.mode(ctx)) + 1) % modeKeys.size
            p.edit().putString("mode", modeKeys[i]).apply(); mb.text = modeNames[i]
        }
        panel.addView(mb)
        val subNames = listOf("Субтитры: не показывать", "Субтитры: перевод", "Субтитры: оригинал", "Субтитры: перевод и оригинал")
        val subKeys = listOf("off", "translated", "original", "both")
        val sbtn = button(subNames[subKeys.indexOf(Cfg.subs(ctx)).coerceAtLeast(0)]) {}
        sbtn.setOnClickListener {
            val i = (subKeys.indexOf(Cfg.subs(ctx)) + 1) % 4
            p.edit().putString("subs", subKeys[i]).apply(); sbtn.text = subNames[i]
        }
        panel.addView(sbtn)
        slider("Прерывистый: пауза между фразой и переводом", 0, 10, "pause_s", 2) { "$it с" }
        slider("Прерывистый: сколько раз повторить", 1, 10, "repeats", 1) { "$it" }
        slider("Непрерывный: длина отрезка подгрузки", 1, 180, "sync_sec", 60) { "$it с" }
        slider("Слушать фразу", 2, 15, "phrase_sec", 5) { "$it с" }
        slider("Размер шрифта субтитров", 12, 48, "sub_size", 20) { "$it" }
        slider("Пауза конца фразы", 200, 1000, "pause_ms", 400) { "$it мс" }
        val psBtn = button("") {}
        fun psText() = "Видео ждёт, пока фраза договорит: " + (if (Cfg.pauseSpeech(ctx)) "вкл" else "выкл")
        psBtn.text = psText()
        psBtn.setOnClickListener { p.edit().putBoolean("pause_speech", !Cfg.pauseSpeech(ctx)).apply(); psBtn.text = psText() }
        panel.addView(psBtn)
        val atBtn = button("") {}
        fun atText() = "Звуки видео, пока никто не говорит: " + (if (Cfg.atmosphere(ctx)) "вкл" else "выкл")
        atBtn.text = atText()
        atBtn.setOnClickListener { p.edit().putBoolean("atmosphere", !Cfg.atmosphere(ctx)).apply(); atBtn.text = atText() }
        panel.addView(atBtn)
        panel.addView(button("Не успевает озвучивать?") {
            SubtitleOverlay.show(ctx, "Не успевает озвучивать: ускорьте озвучку ползунком «Скорость озвучки» или включите «Видео ждёт, пока фраза договорит».")
        })
        slider("Скорость озвучки", 70, 150, "speed_pct", 100) { "$it %" }
        slider("Громкость перевода", 10, 200, "dub_vol", 40) { "$it %" }
        val chNames = listOf("Звук озвучки: медиа (оригинал слышно)", "Звук озвучки: будильник (оригинал заглушён)", "Звук озвучки: связь (оригинал заглушён)")
        val ch = button(chNames[Cfg.dubChannel(ctx).coerceIn(0, 2)]) {}
        ch.setOnClickListener { val n = (Cfg.dubChannel(ctx) + 1) % 3; p.edit().putInt("dub_ch", n).apply(); ch.text = chNames[n] }
        panel.addView(ch)
        fun pvText() = if (Cfg.pauseVideo(ctx)) "Пауза видео при переводе: вкл" else "Пауза видео при переводе: выкл (радио, эфиры)"
        val pv = button(pvText()) {}
        pv.setOnClickListener { p.edit().putBoolean("pause_video", !Cfg.pauseVideo(ctx)).apply(); pv.text = pvText() }
        panel.addView(pv)
        panel.addView(button("Полное закрытие программы") { FullClose.run(ctx) })
        panel.addView(button("Все настройки") {
            hide(ctx); ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        })

        val lp = WindowManager.LayoutParams(dp(300), WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
        panel.translationX = dp(300).toFloat()
        ctx.getSystemService(WindowManager::class.java).addView(panel, lp)
        panel.animate().translationX(0f).setDuration(200).start()           // slide out
        v = panel
    } }

    fun hide(c: Context) { h.post {
        val view = v ?: return@post
        v = null
        val wm = c.applicationContext.getSystemService(WindowManager::class.java)
        view.animate().translationX(view.width.toFloat()).setDuration(180)
            .withEndAction { runCatching { wm.removeView(view) } }.start()
    } }
}
