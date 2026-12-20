package com.babelo.app

import android.content.Context
import android.graphics.Color

/** Цветовые стили и тёмный режим — те же, что в программе для Windows (Океан, Фиолетовый, Изумрудный, Красный, Закат, Графит). */
object Theme {
    class Colors(val dark: Boolean, val bg: Int, val panel: Int, val field: Int, val accent: Int, val fg: Int, val dim: Int, val warn: Int)

    // ключ -> (название, тёмный: фон, панель, поле, акцент; светлый: фон, панель, поле, акцент)
    private class T(val name: String, val d: List<String>, val l: List<String>)
    private val ALL = linkedMapOf(
        "ocean" to T("Океан (как баннер)", listOf("#0a1236", "#121c52", "#1c2a78", "#ffd400"), listOf("#e9efff", "#d6e1ff", "#ffffff", "#1f4fd8")),
        "violet" to T("Фиолетовый", listOf("#180c36", "#25134f", "#34207a", "#ffd400"), listOf("#f1eaff", "#e0d4ff", "#ffffff", "#6a2fd0")),
        "emerald" to T("Изумрудный", listOf("#07241a", "#0d3626", "#15513a", "#ffd400"), listOf("#e8f8ef", "#cfeedc", "#ffffff", "#117a46")),
        "crimson" to T("Красный (PANACEA)", listOf("#2a0a10", "#3c1018", "#5a1822", "#ffd400"), listOf("#fdeceb", "#f6d3d0", "#ffffff", "#b3121f")),
        "sunset" to T("Закат", listOf("#2b1707", "#3d2209", "#5a3510", "#ffd400"), listOf("#fff3e4", "#fbe0bb", "#ffffff", "#c25a00")),
        "graphite" to T("Графит", listOf("#16181d", "#21242b", "#2e323b", "#ffd400"), listOf("#f0f1f3", "#dfe1e5", "#ffffff", "#2b57c9")))

    val keys: List<String> get() = ALL.keys.toList()
    fun name(key: String) = ALL[key]?.name ?: key

    fun colors(c: Context): Colors {
        val p = Cfg.p(c)
        val dark = p.getBoolean("dark", true)
        val t = ALL[p.getString("theme", "ocean")] ?: ALL["ocean"]!!
        val v = (if (dark) t.d else t.l).map { Color.parseColor(it) }
        return Colors(dark, v[0], v[1], v[2], v[3], if (dark) Color.parseColor("#f4f7ff") else Color.parseColor("#101828"),
            if (dark) Color.parseColor("#b9c6ee") else Color.parseColor("#3a4660"),
            if (dark) Color.parseColor("#ffc83d") else Color.parseColor("#9a4a00"))
    }
}
