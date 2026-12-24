package com.babelo.app.tt

import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.drawable.GradientDrawable

/** Оформление «Говорящего переводчика»: цветовой стиль + тёмный режим (хранится в настройках "tt"). */
object TtTheme {
    class Style(val name: String, val main: Int, val light: Int, val deep: Int)

    val styles = listOf(
        Style("Зелёный неон (как на баннере)", 0xFF00C853.toInt(), 0xFF76FF03.toInt(), 0xFF00793A.toInt()),
        Style("Синий неон", 0xFF2979FF.toInt(), 0xFF40C4FF.toInt(), 0xFF1746B0.toInt()),
        Style("Фиолетовый", 0xFF7C4DFF.toInt(), 0xFFB388FF.toInt(), 0xFF4527A0.toInt()),
        Style("Оранжевый", 0xFFFF6D00.toInt(), 0xFFFFAB40.toInt(), 0xFFBF4300.toInt()),
        Style("Бирюзовый (классика)", 0xFF009688.toInt(), 0xFF4DB6AC.toInt(), 0xFF00796B.toInt()))

    const val DEF_STYLE = 0
    const val DEF_DARK = false

    var style = DEF_STYLE; private set
    var dark = DEF_DARK; private set

    fun load(p: SharedPreferences) {
        if (!p.getBoolean("look_v2", false)) p.edit().remove("th_style").remove("th_dark").putBoolean("look_v2", true).commit()   // новое умолчание: зелёный, светлый
        style = p.getInt("th_style", DEF_STYLE).coerceIn(0, styles.size - 1)
        dark = p.getBoolean("th_dark", DEF_DARK)
    }
    fun save(p: SharedPreferences, s: Int, d: Boolean) { p.edit().putInt("th_style", s).putBoolean("th_dark", d).commit(); load(p) }
    fun reset(p: SharedPreferences) { p.edit().remove("th_style").remove("th_dark").commit(); load(p) }

    private fun mix(a: Int, b: Int, t: Float): Int {
        fun c(x: Int, y: Int) = (x + (y - x) * t).toInt().coerceIn(0, 255)
        return Color.rgb(c(Color.red(a), Color.red(b)), c(Color.green(a), Color.green(b)), c(Color.blue(a), Color.blue(b)))
    }
    private val st get() = styles[style]

    val main get() = st.main
    val light get() = st.light
    val deep get() = st.deep
    /** основной фон экрана */
    val bg get() = if (dark) mix(0xFF050A07.toInt(), st.deep, 0.14f) else Color.WHITE
    val bg2 get() = if (dark) mix(0xFF050A07.toInt(), st.deep, 0.30f) else mix(Color.WHITE, st.main, 0.08f)
    /** карточки, окна, поля */
    val card get() = if (dark) mix(0xFF0B140F.toInt(), st.main, 0.12f) else mix(Color.WHITE, st.main, 0.07f)
    val surface get() = if (dark) mix(0xFF0B140F.toInt(), st.deep, 0.22f) else Color.WHITE
    val text get() = if (dark) 0xFFF1F7F3.toInt() else 0xFF101614.toInt()
    val sub get() = if (dark) 0xFF9FB0A6.toInt() else 0xFF5A6761.toInt()
    val neutral get() = if (dark) mix(0xFF1B2620.toInt(), st.main, 0.25f) else 0xFF455A64.toInt()
    val chip get() = if (dark) mix(0xFF0B140F.toInt(), st.main, 0.30f) else mix(Color.WHITE, st.main, 0.25f)
    val chip2 get() = if (dark) 0xFF26302B.toInt() else 0xFFCFD8D3.toInt()
    val ringTrack get() = (st.main and 0x00FFFFFF) or 0x33000000
    val ringGlow get() = (st.light and 0x00FFFFFF) or 0x66000000

    fun screen() = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(bg, bg2))

    /** верхняя половина (для собеседника): градиент в стиле баннера, скругление у линии раздела */
    fun panel(dp: (Int) -> Int) = GradientDrawable(GradientDrawable.Orientation.TL_BR,
        intArrayOf(if (dark) mix(st.deep, Color.BLACK, 0.35f) else st.deep, st.main)).apply {
        val r = dp(28).toFloat(); cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
    }

    /** кнопка-«таблетка» с градиентом и мягкой обводкой */
    fun pill(base: Int, dp: (Int) -> Int, radius: Int) = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
        intArrayOf(mix(base, Color.WHITE, 0.22f), base, mix(base, Color.BLACK, 0.18f))).apply {
        cornerRadius = dp(radius).toFloat(); setStroke(dp(1), mix(base, Color.WHITE, 0.45f))
    }

    fun circleBg(base: Int, dp: (Int) -> Int) = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(mix(base, Color.WHITE, 0.18f), base)).apply { shape = GradientDrawable.OVAL; setStroke(dp(2), st.main) }
}
