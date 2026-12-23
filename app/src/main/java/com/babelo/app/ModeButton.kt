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

    private fun title(c: Context) = "Режим перевода: " + (if (Cfg.mode(c) == "interrupted") "Прерывистый" else if (Cfg.muteOrig(c)) "Непрерывный, без оригинала" else "Непрерывный") + "  ⇄"

    fun show(c: Context) = h.post {
        if (v != null) return@post
        val ctx = c.applicationContext
        val b = TextView(ctx).apply {
            text = title(ctx); textSize = 14f; setTextColor(Color.WHITE); typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER; setPadding(36, 18, 36, 18)
            background = GradientDrawable().apply { setColor(Color.argb(225, 31, 107, 58)); cornerRadius = 60f; setStroke(3, Color.WHITE) }
            setOnClickListener {
                // по кругу: непрерывный → непрерывный без оригинала → прерывистый → непрерывный
                val sp = Cfg.p(ctx)
                val cur = if (Cfg.mode(ctx) == "interrupted") 2 else if (Cfg.muteOrig(ctx)) 1 else 0
                val next = (cur + 1) % 3
                sp.edit().putString("mode", if (next == 2) "interrupted" else "continuous").putBoolean("mute_orig", next == 1).commit()
                if (next == 1) Duck.apply(ctx) else Duck.restore(ctx)
                text = title(ctx)
                Toast.makeText(ctx, when (next) {
                    1 -> "Непрерывный без оригинала: звук оригинала выключен, слышен только перевод"
                    2 -> "Прерывистый: оригинал, потом отрывок с переводом"
                    else -> "Непрерывный: подгрузка, потом только перевод (оригинал приглушается)" }, Toast.LENGTH_SHORT).show()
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
