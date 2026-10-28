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

    fun show(ctx: Context, text: String, autoHideMs: Long = 0, force: Boolean = false) = h.post {
        if (!enabled && !force) return@post
        val wm = ctx.getSystemService(WindowManager::class.java)
        val v = view ?: TextView(ctx).apply {
            setTextColor(Color.WHITE); textSize = 18f; typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER; setPadding(32, 16, 32, 16)
            setBackgroundColor(Color.argb(170, 0, 0, 0))
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT).apply { gravity = Gravity.BOTTOM; y = 140 }
            wm.addView(this, lp); view = this
        }
        v.text = text
        hideTask?.let { h.removeCallbacks(it) }
        if (autoHideMs > 0) { hideTask = Runnable { hide(ctx) }; h.postDelayed(hideTask!!, autoHideMs) }
    }

    fun hide(ctx: Context) = h.post {
        view?.let { ctx.getSystemService(WindowManager::class.java).removeView(it); view = null }
    }
}
