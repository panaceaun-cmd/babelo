package com.babelo.app.st

import android.content.Context

/** Short journal of ScreenTranslator (last 40 lines) — shown on its settings screen, so a problem can be seen and copied. */
object StLog {
    private val f = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
    @Synchronized fun add(ctx: Context, msg: String) {
        val p = ctx.applicationContext.getSharedPreferences("stlog", Context.MODE_PRIVATE)
        val lines = (p.getString("t", "") ?: "").split("\n").filter { it.isNotEmpty() }.toMutableList()
        lines.add(f.format(java.util.Date()) + " " + msg.take(400))
        while (lines.size > 40) lines.removeAt(0)
        p.edit().putString("t", lines.joinToString("\n")).apply()
    }
    fun text(ctx: Context): String = ctx.applicationContext.getSharedPreferences("stlog", Context.MODE_PRIVATE).getString("t", "") ?: ""
    fun clear(ctx: Context) { ctx.applicationContext.getSharedPreferences("stlog", Context.MODE_PRIVATE).edit().clear().apply() }
}
