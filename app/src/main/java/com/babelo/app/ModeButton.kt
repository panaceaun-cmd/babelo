package com.babelo.app

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Toast

/** Окошко-панель с кнопками поверх любого приложения: «▶ Начать перевод», «■ Стоп», «✕» и под ними «Режим перевода».
 *  Панель можно перетащить пальцем в любое место экрана; место запоминается. Крестик прячет её до следующего включения перевода. */
object ModeButton {
    private val h = Handler(Looper.getMainLooper())
    private var v: DragPanel? = null
    private var lp: WindowManager.LayoutParams? = null
    private var mode: Button? = null
    @Volatile private var dismissed = false

    private fun title(c: Context) = "Режим: " + (if (Cfg.mode(c) == "interrupted") "Прерывистый" else if (Cfg.muteOrig(c)) "без оригинала" else "Непрерывный") + "  ⇄"

    /** LinearLayout, который сам забирает движение пальца (после небольшого порога) и двигает окно, а короткие нажатия отдаёт кнопкам. */
    private class DragPanel(c: Context, val onDrag: (Int, Int) -> Unit, val onDrop: () -> Unit) : LinearLayout(c) {
        private var dx = 0f; private var dy = 0f; private var moving = false
        private val slop = ViewConfiguration.get(c).scaledTouchSlop
        override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { dx = e.rawX; dy = e.rawY; moving = false }
                MotionEvent.ACTION_MOVE -> if (!moving && (Math.abs(e.rawX - dx) > slop || Math.abs(e.rawY - dy) > slop)) { moving = true; dx = e.rawX; dy = e.rawY; return true }
            }
            return false
        }
        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { dx = e.rawX; dy = e.rawY; return true }
                MotionEvent.ACTION_MOVE -> { onDrag((e.rawX - dx).toInt(), (e.rawY - dy).toInt()); dx = e.rawX; dy = e.rawY; return true }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { if (moving) onDrop(); moving = false; return true }
            }
            return true
        }
    }

    fun show(c: Context) = h.post {
        dismissed = false
        if (v != null) { mode?.text = title(c.applicationContext); return@post }
        val ctx = c.applicationContext
        val d = ctx.resources.displayMetrics.density
        fun dp(x: Int) = (x * d).toInt()
        val wm = ctx.getSystemService(WindowManager::class.java)
        val dm0 = ctx.resources.displayMetrics
        val panelW = minOf((dm0.widthPixels * 0.84f).toInt(), dp(340))               // панель не шире экрана: все кнопки, включая ✕, на виду
        val p = WindowManager.LayoutParams(panelW, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START
            alpha = 0.92f
            x = Cfg.p(ctx).getInt("ctl_x", dp(8)); y = Cfg.p(ctx).getInt("ctl_y", dp(30))      // по умолчанию — левый верхний угол
        }
        val panel = DragPanel(ctx, { mx, my ->
            val dm = ctx.resources.displayMetrics
            p.x = (p.x + mx).coerceIn(0, (dm.widthPixels - (v?.width ?: 0)).coerceAtLeast(0))
            p.y = (p.y + my).coerceIn(0, (dm.heightPixels - (v?.height ?: 0)).coerceAtLeast(0))
            v?.let { runCatching { wm.updateViewLayout(it, p) } }
        }, { Cfg.p(ctx).edit().putInt("ctl_x", p.x).putInt("ctl_y", p.y).apply() }).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.argb(140, 0, 0, 0)); setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        // компактные «таблетки» без крупных значков: панель маленькая и не закрывает видео
        fun pill(t: String, style: Int, w: Int, wt: Float, f: () -> Unit) = Button(ctx).apply {
            text = t; isAllCaps = false; textSize = 11f; maxLines = 2; setOnClickListener { f() }; Pill.style(this, style)
            textSize = 11f; minHeight = dp(34); minimumHeight = dp(34); minWidth = 0; minimumWidth = 0
            setPadding(dp(6), dp(2), dp(6), dp(2)); compoundDrawablePadding = dp(3)
            layoutParams = LinearLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT, wt).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) }
        }
        val row1 = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        row1.addView(pill("⠿", 2, dp(40), 0f) {})                         // ручка (тянуть можно и за любую кнопку)
        row1.addView(pill("▶ Начать перевод", 1, 0, 1.7f) {
            // как «Начать перевод» в меню; если перевод уже идёт — заново для того видео, что открыто сейчас
            if (TranslateService.running) { Toggle.stopNow(ctx); h.postDelayed({ Toggle.begin(ctx) }, 1500) } else Toggle.begin(ctx)
        })
        row1.addView(pill("■ Стоп", 4, 0, 1f) { Toggle.stopNow(ctx) })
        row1.addView(pill("✕", Pill.NAVY, dp(40), 0f) { dismissed = true; hide(ctx) })
        panel.addView(row1)
        val mb = pill(title(ctx), 0, ViewGroup.LayoutParams.MATCH_PARENT, 0f) {
            // по кругу: непрерывный → непрерывный без оригинала → прерывистый → непрерывный
            val sp = Cfg.p(ctx)
            val cur = if (Cfg.mode(ctx) == "interrupted") 2 else if (Cfg.muteOrig(ctx)) 1 else 0
            val next = (cur + 1) % 3
            sp.edit().putString("mode", if (next == 2) "interrupted" else "continuous").putBoolean("mute_orig", next == 1).commit()
            if (next == 1) Duck.apply(ctx) else Duck.restore(ctx)
            mode?.text = title(ctx)
            Toast.makeText(ctx, when (next) {
                1 -> "Непрерывный без оригинала: звук оригинала выключен, слышен только перевод"
                2 -> "Прерывистый: оригинал, потом отрывок с переводом"
                else -> "Непрерывный: подгрузка, потом только перевод (оригинал приглушается)" }, Toast.LENGTH_SHORT).show()
        }
        mode = mb
        panel.addView(mb)
        try { wm.addView(panel, p); v = panel; lp = p } catch (e: Exception) { }
    }

    /** Перевод остановлен: панель остаётся (чтобы можно было сразу нажать «Начать перевод»), обновляем только подпись режима. */
    fun refresh(c: Context) = h.post { mode?.text = title(c.applicationContext) }

    fun hide(c: Context) = h.post {
        v?.let { runCatching { c.applicationContext.getSystemService(WindowManager::class.java).removeView(it) } }
        v = null; lp = null; mode = null
    }
}
