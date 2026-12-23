package com.babelo.app

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.widget.Button

/** Стиль кнопок как у Super Planner Calendar: скруглённые «таблетки» с градиентом, яркие цвета, белый жирный текст. */
object Pill {
    // верх, низ, контур
    private val palette = listOf(
        intArrayOf(0xFF468CFF.toInt(), 0xFF0A46BE.toInt(), 0xFF082D82.toInt()),   // синий
        intArrayOf(0xFF5AD746.toInt(), 0xFF198719.toInt(), 0xFF0F5F0F.toInt()),   // зелёный
        intArrayOf(0xFFFFBE3C.toInt(), 0xFFE66400.toInt(), 0xFFA04600.toInt()),   // оранжевый
        intArrayOf(0xFFAF6EFF.toInt(), 0xFF5F28BE.toInt(), 0xFF411982.toInt()),   // фиолетовый
        intArrayOf(0xFFFF6460.toInt(), 0xFFBE141E.toInt(), 0xFF7D0A14.toInt()),   // красный
        intArrayOf(0xFF465FC8.toInt(), 0xFF12206E.toInt(), 0xFF0A144B.toInt()),   // тёмно-синий
    )
    const val NAVY = 5

    private fun shape(c: IntArray, d: Float, dark: Boolean): GradientDrawable {
        val top = if (dark) c[1] else c[0]
        val bot = if (dark) Color.rgb(Color.red(c[1]) * 3 / 4, Color.green(c[1]) * 3 / 4, Color.blue(c[1]) * 3 / 4) else c[1]
        return GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(top, bot)).apply {
            cornerRadius = 100f * d
            setStroke((1.5f * d).toInt().coerceAtLeast(1), c[2])
        }
    }

    /** Фон-«таблетка» (с нажатием) для любых видов: кнопки, закладки. */
    fun drawable(d: Float, idx: Int): StateListDrawable {
        val c = palette[idx % palette.size]
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), shape(c, d, true))
            addState(intArrayOf(), shape(c, d, false))
        }
    }

    fun style(b: Button, idx: Int) {
        val d = b.resources.displayMetrics.density
        val c = palette[idx % palette.size]
        b.background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), shape(c, d, true))
            addState(intArrayOf(), shape(c, d, false))
        }
        b.setTextColor(Color.WHITE)
        b.isAllCaps = false
        b.typeface = Typeface.DEFAULT_BOLD
        b.textSize = 15f
        b.stateListAnimator = null
        b.minHeight = (48 * d).toInt()
        b.setPadding((18 * d).toInt(), (8 * d).toInt(), (18 * d).toInt(), (8 * d).toInt())
        Icons.attach(b)                                   // значки из набора вместо эмодзи
    }
}
