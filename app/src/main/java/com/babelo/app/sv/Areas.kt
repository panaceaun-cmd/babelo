package com.babelo.app.sv

import com.babelo.app.R

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/** Сохранённые области субтитров: у каждой своё положение на экране и свой режим озвучки. */
object Areas {
    val MODES = listOf("orig", "keep", "replace", "word", "phrase", "sent", "all")
    const val DEFAULT_MODE = "replace"

    fun modeRes(k: String) = when (k) {
        "orig" -> R.string.mode_orig
        "keep" -> R.string.mode_keep
        "replace" -> R.string.mode_replace
        "word" -> R.string.mode_word
        "phrase" -> R.string.mode_phrase
        "sent" -> R.string.mode_sent
        else -> R.string.mode_all
    }

    class Area(var name: String, var l: Int, var t: Int, var r: Int, var b: Int, var mode: String)

    fun load(p: SharedPreferences): MutableList<Area> {
        val out = mutableListOf<Area>()
        try {
            val arr = JSONArray(p.getString("areas", "[]") ?: "[]")
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val m = o.optString("m", DEFAULT_MODE)
                out.add(Area(o.optString("n", "?"), o.optInt("l", -1), o.optInt("t", -1), o.optInt("r", -1), o.optInt("b", -1),
                    if (m in MODES) m else DEFAULT_MODE))
            }
        } catch (_: Exception) {}
        return out
    }

    fun save(p: SharedPreferences, list: List<Area>) {
        val arr = JSONArray()
        for (a in list) arr.put(JSONObject().put("n", a.name).put("l", a.l).put("t", a.t).put("r", a.r).put("b", a.b).put("m", a.mode))
        p.edit().putString("areas", arr.toString()).apply()
    }

    fun nextName(ctx: Context, list: List<Area>): String {
        var n = list.size + 1
        while (list.any { it.name == ctx.getString(R.string.area_name_fmt, n) }) n++
        return ctx.getString(R.string.area_name_fmt, n)
    }

    /** Список областей; если ещё нет ни одной, создаём первую из текущих настроек. */
    fun ensure(ctx: Context, p: SharedPreferences): MutableList<Area> {
        val list = load(p)
        if (list.isEmpty()) {
            val m = p.getString("submode", DEFAULT_MODE) ?: DEFAULT_MODE
            list.add(Area(ctx.getString(R.string.area_name_fmt, 1), p.getInt("rl", -1), p.getInt("rt", -1), p.getInt("rr", -1), p.getInt("rb", -1),
                if (m in MODES) m else DEFAULT_MODE))
            save(p, list)
            p.edit().putInt("area_idx", 0).apply()
        }
        return list
    }

    fun index(p: SharedPreferences, size: Int) = p.getInt("area_idx", 0).coerceIn(0, (size - 1).coerceAtLeast(0))

    /** Делает область активной: переносит её рамку и режим в основные настройки. */
    fun apply(p: SharedPreferences, list: List<Area>, idx: Int) {
        if (list.isEmpty()) return
        val i = idx.coerceIn(0, list.size - 1)
        val a = list[i]
        p.edit().putInt("area_idx", i).putInt("rl", a.l).putInt("rt", a.t).putInt("rr", a.r).putInt("rb", a.b)
            .putString("submode", a.mode).apply()
    }

    fun setMode(ctx: Context, p: SharedPreferences, mode: String) {
        val list = ensure(ctx, p)
        val i = index(p, list.size)
        list[i].mode = mode
        save(p, list)
        p.edit().putString("submode", mode).apply()
    }

    fun setRect(ctx: Context, p: SharedPreferences, l: Int, t: Int, r: Int, b: Int) {
        val list = ensure(ctx, p)
        val i = index(p, list.size)
        list[i].l = l; list[i].t = t; list[i].r = r; list[i].b = b
        save(p, list)
        p.edit().putInt("rl", l).putInt("rt", t).putInt("rr", r).putInt("rb", b).apply()
    }
}
