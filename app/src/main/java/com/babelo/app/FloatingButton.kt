package com.babelo.app

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView

/** Small tappable 🌐 over all apps: same as the 3-finger gesture (backup for testing). */
object FloatingButton {
    private var v: TextView? = null
    fun hide(c: Context) {
        v?.let { runCatching { c.applicationContext.getSystemService(WindowManager::class.java).removeView(it) } }
        v = null
    }
    fun show(c: Context) {
        if (v != null) return
        val ctx = c.applicationContext
        val b = TextView(ctx).apply {
            text = "🌐"; textSize = 26f; gravity = Gravity.CENTER; setTextColor(Color.WHITE)
            setBackgroundColor(Color.argb(150, 30, 30, 30)); setPadding(24, 16, 24, 16)
            setOnClickListener { Toggle.fire(ctx) }
        }
        val lp = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
        try { ctx.getSystemService(WindowManager::class.java).addView(b, lp); v = b } catch (e: Exception) { }
    }
}
