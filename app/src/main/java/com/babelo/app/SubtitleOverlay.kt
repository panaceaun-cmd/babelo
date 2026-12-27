package com.babelo.app

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import android.os.Handler
import android.os.Looper

/** Bottom-of-screen subtitles drawn over any app; touches pass through. */
object SubtitleOverlay {
    private val h = Handler(Looper.getMainLooper())
    private var view: TextView? = null
    private var hideTask: Runnable? = null
    /** false = nothing may appear on screen (set while translation is off). */
    @Volatile var enabled = false
    private var tickTask: Runnable? = null

    fun show(ctx: Context, text: String, autoHideMs: Long = 0, force: Boolean = false) = h.post {
        if (!enabled && !force) return@post
        val wm = ctx.getSystemService(WindowManager::class.java)
        val v = view ?: TextView(ctx).apply {
            setTextColor(Color.WHITE); textSize = 20f; typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER; setPadding(40, 24, 40, 24)
            setBackgroundColor(Color.BLACK)
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT).apply { gravity = Gravity.BOTTOM; y = 140; alpha = 0.8f }   // Android 12+: непрозрачнее 0.8 — касания под окном блокируются (нельзя листать и открыть «во весь экран»)
            wm.addView(this, lp); view = this
        }
        v.text = text
        v.textSize = Cfg.p(ctx).getInt("sub_size", 20).toFloat()
        tickTask?.let { h.removeCallbacks(it) }; tickTask = null
        if (text.startsWith("⏳") || text.startsWith("🔄")) {                 // долгий этап: секундомер, чтобы было видно — программа работает, ждите
            val t0 = System.currentTimeMillis()
            val tk = object : Runnable { override fun run() {
                val el = ((System.currentTimeMillis() - t0) / 1000).toInt()
                if (el >= 3) view?.text = text + "\n(идёт $el с — программа работает, ничего не нажимайте)"
                h.postDelayed(this, 1000)
            } }
            tickTask = tk; h.postDelayed(tk, 1000)
        }
        hideTask?.let { h.removeCallbacks(it) }
        if (autoHideMs > 0) { hideTask = Runnable { hide(ctx) }; h.postDelayed(hideTask!!, autoHideMs) }
    }

    /** Субтитры по выбранному режиму: не показывать / перевод / оригинал / оба. kind "orig" — идёт повтор оригинала. */
    fun showSub(ctx: Context, orig: String, tr: String, kind: String = "tr") {
        val mode = Cfg.subs(ctx)
        val t = when {
            kind == "orig" -> if (mode == "original" || mode == "both") orig else null
            mode == "translated" -> tr
            mode == "original" -> orig
            mode == "both" -> orig + "\n" + tr
            else -> null
        }
        if (t == null) hide(ctx) else show(ctx, t)
    }

    fun hide(ctx: Context) = h.post {
        tickTask?.let { h.removeCallbacks(it) }; tickTask = null
        view?.let { ctx.getSystemService(WindowManager::class.java).removeView(it); view = null }
    }
}
