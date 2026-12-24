package com.babelo.app

import android.text.Editable
import android.text.TextWatcher
import android.widget.Button

/** Объёмные значки (набор пользователя) вместо символов-эмодзи в начале текста кнопок. Подключается из Pill.style. */
object Icons {
    private var busy = false                                   // true, пока сами меняем текст кнопки (главный поток один)
    private val glyphs = mapOf(
        "⚙" to "gear", "⟳" to "refresh", "↺" to "refresh", "🔄" to "refresh", "📖" to "doc", "📄" to "doc", "📜" to "doc", "📋" to "doc", "📝" to "doc", "📚" to "doc",
        "🕘" to "history", "⚡" to "star", "🩺" to "info", "ℹ" to "info", "✖" to "close", "✕" to "close", "✗" to "close", "✔" to "check", "✓" to "check", "✅" to "check",
        "▶" to "play", "⏯" to "play", "⏸" to "pause", "■" to "stop", "⏹" to "stop", "●" to "record", "➕" to "docadd", "💾" to "doc", "🆕" to "docadd",
        "🗑" to "broom", "🧹" to "broom", "📂" to "folder", "📁" to "folder", "⛶" to "expand", "🎯" to "expand", "📸" to "expand",
        "🔊" to "volume", "🔇" to "volume", "🗣" to "volume", "🎙" to "mic", "🎤" to "mic", "🎧" to "speaker", "🌐" to "globe", "❓" to "help", "🎓" to "cap", "✎" to "pencil", "✏" to "pencil")

    /** ("⚙ Настройки") -> ("gear", "Настройки"); без значка -> null. */
    fun split(t: String): Pair<String, String>? {
        val s = t.trimStart()
        for (n in intArrayOf(3, 2, 1)) {
            if (s.length < n) continue
            val g = s.substring(0, n).replace("\uFE0F", "")
            glyphs[g]?.let { return it to s.substring(n).trimStart() }
        }
        return null
    }

    fun attach(b: Button) {
        if (b.getTag(R.id.icon_attached) == true) { apply(b); return }
        b.setTag(R.id.icon_attached, true)
        b.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b4: Int, c: Int) {}
            override fun afterTextChanged(e: Editable?) { if (!busy) apply(b) }
        })
        apply(b)
    }

    private fun apply(b: Button) {
        val sp = split(b.text.toString())
        if (sp == null) {
            if (b.getTag(R.id.icon_shown) == true) { b.setCompoundDrawables(null, null, null, null); b.setTag(R.id.icon_shown, false) }
            return
        }
        val id = b.resources.getIdentifier("ic_" + sp.first, "drawable", b.context.packageName)
        val d = if (id != 0) b.resources.getDrawable(id, null) else null
        if (d == null) return
        val dens = b.resources.displayMetrics.density
        val h = (26 * dens).toInt(); val w = (d.intrinsicWidth * h / d.intrinsicHeight.coerceAtLeast(1))
        d.setBounds(0, 0, w, h)
        b.setCompoundDrawables(d, null, null, null)
        b.compoundDrawablePadding = (8 * dens).toInt()
        b.setTag(R.id.icon_shown, true)
        busy = true; try { b.text = sp.second } finally { busy = false }
    }
}
