package com.babelo.app

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast

/** Кнопка «Режим перевода» сверху экрана поверх любого приложения: нажатие меняет режим (непрерывный ⇄ прерывистый) прямо во время просмотра. */
object ModeButton {
    private val h = Handler(Looper.getMainLooper())
    private var v: TextView? = null

    private fun title(c: Context) = "Режим перевода: " + (if (Cfg.mode(c) == "interrupted") "Прерывистый" else "Непрерывный") + "  ⇄"

    fun show(c: Context) = h.post {
        if (v != null) return@post
        val ctx = c.applicationContext
        val b = TextView(ctx).apply {
            text = title(ctx); textSize = 14f; setTextColor(Color.WHITE); typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER; setPadding(36, 18, 36, 18)
            background = GradientDrawable().apply { setColor(Color.argb(225, 31, 107, 58)); cornerRadius = 60f; setStroke(3, Color.WHITE) }
            setOnClickListener {
                val next = if (Cfg.mode(ctx) == "interrupted") "continuous" else "interrupted"
                Cfg.p(ctx).edit().putString("mode", next).apply()
                text = title(ctx)
                Toast.makeText(ctx, "Режим перевода: " + (if (next == "interrupted") "прерывистый (оригинал, потом отрывок с переводом)" else "непрерывный (подгрузка, потом только перевод)"), Toast.LENGTH_SHORT).show()
            }
        }
        val lp = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; y = 96 }
        try { ctx.getSystemService(WindowManager::class.java).addView(b, lp); v = b } catch (e: Exception) { }
    }

    fun hide(c: Context) = h.post {
        v?.let { runCatching { c.applicationContext.getSystemService(WindowManager::class.java).removeView(it) } }
        v = null
    }
}
