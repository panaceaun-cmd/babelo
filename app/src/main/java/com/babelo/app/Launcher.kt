package com.babelo.app

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.widget.*

/** Tap on the 🌐 button / gesture: panel with the 4 directions (same cards as on the home screen). */
object Launcher {
    private val h = Handler(Looper.getMainLooper())
    private var v: android.view.View? = null
    val isShown get() = v != null

    fun show(c: Context) { h.post {
        if (v != null) return@post
        val ctx = c.applicationContext
        val d = ctx.resources.displayMetrics.density
        fun dp(x: Int) = (x * d).toInt()
        val panel = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(8), dp(2), dp(8), dp(10))
            setBackgroundColor(Color.rgb(18, 18, 24))
            setOnApplyWindowInsetsListener { v, ins -> v.setPadding(dp(8), maxOf(dp(2), ins.systemWindowInsetTop), dp(8), maxOf(dp(10), ins.systemWindowInsetBottom)); ins }
        }
        val header = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, 0, 0, dp(2)) }
        header.addView(ImageView(ctx).apply { setImageResource(R.drawable.babelo_banner); adjustViewBounds = true; scaleType = ImageView.ScaleType.FIT_CENTER },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(TextView(ctx).apply {
            text = "✕"; textSize = 22f; setTextColor(Color.WHITE); setPadding(dp(14), dp(4), dp(4), dp(4)); setOnClickListener { hide(ctx) }
        })
        panel.addView(header)
        val nm = AppNames.of(com.babelo.app.sv.uiCode(ctx))                // названия — на языке меню пользователя
        fun cell(res: Int, name: String, soon: Boolean, a: () -> Unit) = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(3), dp(3), dp(3), dp(5))
            background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(Color.rgb(40, 40, 50)); setStroke(dp(1), Color.rgb(90, 90, 110)) }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) }
            addView(ImageView(ctx).apply { setImageResource(res); adjustViewBounds = true; scaleType = ImageView.ScaleType.FIT_CENTER },
                LinearLayout.LayoutParams(-1, 0, 1f))
            addView(TextView(ctx).apply {
                text = if (soon) "$name · ${nm[4]}" else name; textSize = 12f; gravity = Gravity.CENTER; typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (soon) Color.GRAY else Color.WHITE); setPadding(0, dp(3), 0, 0)
            })
            setOnClickListener { a() }
        }
        val soon = { Toast.makeText(ctx, "Это направление появится в следующих версиях", Toast.LENGTH_SHORT).show() }
        val running = TranslateService.running
        val vtAction = { hide(ctx)
            // the video app is still in front: take the link of its video now, then open the page of Video Translation
            if (!TranslateService.running && Cfg.mode(ctx) == "continuous") AutoLink.prefetch(ctx) { MainActivity.openVt(ctx) } else MainActivity.openVt(ctx) }
        val vtName = if (running) "${nm[1]} · ${nm[5]}" else nm[1]
        panel.addView(LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
            addView(cell(R.drawable.card_tt, nm[0], false) { hide(ctx); ctx.startActivity(Intent(ctx, com.babelo.app.tt.TtActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) })
            addView(cell(R.drawable.card_vt, vtName, false, vtAction)) })
        panel.addView(LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
            addView(cell(R.drawable.card_sv, nm[2], false) {
                hide(ctx); ctx.startActivity(Intent(ctx, com.babelo.app.sv.SvActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) })
            addView(cell(R.drawable.card_st, nm[3], true, soon)) })
        panel.addView(TextView(ctx).apply {
            text = "⚙ Все настройки"; textSize = 14f; gravity = Gravity.CENTER; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(10), 0, dp(4))
            setOnClickListener { hide(ctx); ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        })
        fun wide(t: String, col: Int, f: () -> Unit) = TextView(ctx).apply {
            text = t; textSize = 14f; gravity = Gravity.CENTER; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(11), 0, dp(11))
            background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(col) }
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(4), dp(6), dp(4), 0) }
            setOnClickListener { f() }
        }
        panel.addView(wide("⟳ Обновить программу", Color.rgb(25, 110, 70)) { hide(ctx)
            ctx.startActivity(Intent(ctx, MainActivity::class.java).putExtra("do_update", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) })
        panel.addView(wide("Перезапустить программу", Color.rgb(140, 100, 20)) { hide(ctx); restart(ctx) })
        panel.addView(wide("Полное закрытие программы", Color.rgb(140, 35, 35)) { hide(ctx); FullClose.run(ctx) })
        val lp = WindowManager.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP
            if (android.os.Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        panel.translationX = ctx.resources.displayMetrics.widthPixels.toFloat()
        try { ctx.getSystemService(WindowManager::class.java).addView(panel, lp) } catch (e: Exception) { return@post }
        panel.animate().translationX(0f).setDuration(200).start()
        v = panel
    } }

    fun hide(c: Context) { h.post {
        val view = v ?: return@post
        v = null
        val wm = c.applicationContext.getSystemService(WindowManager::class.java)
        view.animate().translationX(c.applicationContext.resources.displayMetrics.widthPixels.toFloat()).setDuration(180).withEndAction { runCatching { wm.removeView(view) } }.start()
    } }

    /** Stops everything, restores the sound levels and starts the program again (new process). */
    fun restart(c: Context) {
        val ctx = c.applicationContext
        Toggle.quit(ctx); MenuOverlay.hide(ctx); FloatingButton.hide(ctx)
        runCatching { ctx.startService(Intent(ctx, TranslateService::class.java).setAction(TranslateService.ACTION_QUIT)) }
        val again = PendingIntent.getActivity(ctx, 77, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT)
        runCatching { ctx.getSystemService(AlarmManager::class.java).set(AlarmManager.RTC, System.currentTimeMillis() + 1500, again) }
        h.postDelayed({
            Duck.restore(ctx); Engines.release()
            android.os.Process.killProcess(android.os.Process.myPid())
        }, 700)
    }
}
