package com.babelo.app

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** If a screen fails to start, show the error text (and a copy button) instead of a silent white flash. */
object ErrorScreen {
    fun show(a: Activity, where: String, e: Throwable) {
        val text = where + ": " + e.javaClass.name + ": " + e.message + "\n" + e.stackTrace.take(12).joinToString("\n") +
            (e.cause?.let { "\nПричина: " + it.javaClass.name + ": " + it.message + "\n" + it.stackTrace.take(6).joinToString("\n") } ?: "")
        runCatching { Cfg.p(a).edit().putString("last_crash", text.take(3000)).commit() }
        val d = a.resources.displayMetrics.density
        val root = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding((14 * d).toInt(), (40 * d).toInt(), (14 * d).toInt(), (14 * d).toInt()); setBackgroundColor(Color.rgb(12, 20, 44)) }
        root.addView(TextView(a).apply { this.text = "Ошибка запуска ($where). Нажмите «Скопировать» и пришлите текст:"; setTextColor(Color.WHITE); textSize = 16f })
        root.addView(TextView(a).apply { this.text = text; setTextColor(Color.rgb(255, 200, 120)); textSize = 11f; setTextIsSelectable(true) })
        root.addView(Button(a).apply { this.text = "📋 Скопировать"; isAllCaps = false; setOnClickListener {
            (a.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("err", text))
            Toast.makeText(a, "Скопировано", Toast.LENGTH_SHORT).show() } })
        root.addView(Button(a).apply { this.text = "Закрыть"; isAllCaps = false; setOnClickListener { a.finish() } })
        a.setContentView(ScrollView(a).apply { addView(root, ViewGroup.LayoutParams(-1, -2)) })
    }
}
