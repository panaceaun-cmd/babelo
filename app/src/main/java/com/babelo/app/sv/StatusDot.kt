package com.babelo.app.sv

import com.babelo.app.R

import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.os.Handler
import android.view.Gravity
import android.view.View
import android.view.WindowManager

val DOT_GREEN = Color.rgb(46, 204, 113)    // работает
val DOT_ORANGE = Color.rgb(255, 152, 0)    // пауза
val DOT_BLUE = Color.rgb(41, 128, 255)     // только что распознан и озвучен текст

class DotView(ctx: Context) : View(ctx) {
    var dotColor = DOT_GREEN
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3f; color = Color.WHITE }

    override fun onDraw(c: Canvas) {
        val r = width / 2f
        fill.color = dotColor
        c.drawCircle(r, r, r - 3f, fill)
        c.drawCircle(r, r, r - 3f, ring)
    }
}

/** Маленький кружок в левом верхнем углу экрана: показывает, что программа работает. Нажатие открывает главное меню с настройками. */
class StatusDot(private val ctx: Context, private val wm: WindowManager, private val main: Handler) {
    private var view: DotView? = null
    private var base = DOT_GREEN

    fun show() {
        val size = (26 * ctx.resources.displayMetrics.density).toInt()
        val v = DotView(ctx)
        v.alpha = 0.9f
        v.setOnClickListener {
            ctx.startActivity(Intent(ctx, SvActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        }
        val lp = WindowManager.LayoutParams(size, size, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT)
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = 4; lp.y = 4
        wm.addView(v, lp)
        view = v
    }

    fun setBase(c: Int) = main.post { base = c; view?.dotColor = c; view?.invalidate() }

    fun flash(c: Int = DOT_BLUE, ms: Long = 600) = main.post {
        view?.dotColor = c; view?.invalidate()
        main.postDelayed({ view?.dotColor = base; view?.invalidate() }, ms)
    }

    fun remove() {
        try { view?.let { wm.removeView(it) } } catch (_: Exception) {}
        view = null
    }
}
