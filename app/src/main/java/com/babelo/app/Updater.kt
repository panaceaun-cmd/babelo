package com.babelo.app

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.FileProvider
import org.json.JSONArray
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Обновление приложения одной кнопкой: берёт самый новый APK из публичных релизов GitHub, скачивает и запускает установку поверх. */
object Updater {
    private const val REPO = "panaceaun-cmd/babelo"   // репозиторий должен быть публичным: из него приложение берёт релизы apk-N
    private class Info(val build: Long, val url: String)

    fun current(a: Activity): Long = try { a.packageManager.getPackageInfo(a.packageName, 0).longVersionCode } catch (e: Exception) { 0L }

    private fun open(url: String): HttpURLConnection = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 20000; readTimeout = 30000; instanceFollowRedirects = true
        setRequestProperty("User-Agent", "Babelo-Android"); setRequestProperty("Accept", "application/vnd.github+json")
    }

    private fun latest(): Info? {
        val c = open("https://api.github.com/repos/$REPO/releases?per_page=30")
        if (c.responseCode != 200) throw RuntimeException("GitHub ответил: ${c.responseCode}")
        val arr = JSONArray(c.inputStream.bufferedReader().readText())
        var best: Info? = null
        for (i in 0 until arr.length()) {
            val r = arr.getJSONObject(i)
            val m = Regex("^apk-(\\d+)$").find(r.optString("tag_name")) ?: continue
            val n = m.groupValues[1].toLong()
            val assets = r.optJSONArray("assets") ?: continue
            for (j in 0 until assets.length()) {
                val s = assets.getJSONObject(j)
                if (s.optString("name").endsWith(".apk") && (best == null || n > best.build)) best = Info(n, s.getString("browser_download_url"))
            }
        }
        return best
    }

    /** Тихая проверка при открытии приложения: если вышла новая сборка, спрашивает «Установить сейчас?». */
    fun autoCheck(a: Activity) {
        Thread {
            try {
                val info = latest() ?: return@Thread
                val cur = current(a)
                if (info.build > cur) a.runOnUiThread {
                    if (a.isFinishing || a.isDestroyed) return@runOnUiThread
                    android.app.AlertDialog.Builder(a)
                        .setTitle("Вышла новая версия")
                        .setMessage("Сборка ${info.build} (у вас $cur). Установить сейчас? Настройки и модели сохранятся.")
                        .setPositiveButton("Установить") { _, _ -> run(a) { t -> a.runOnUiThread { Toast.makeText(a, t, Toast.LENGTH_SHORT).show() } } }
                        .setNegativeButton("Позже", null).show()
                }
            } catch (_: Exception) { /* нет сети — молча */ }
        }.start()
    }

    /** Проверить, скачать, установить. say(текст) вызывается в главном потоке. */
    fun run(a: Activity, say: (String) -> Unit) {
        fun ui(t: String) = a.runOnUiThread { say(t) }
        Thread {
            try {
                val cur = current(a)
                ui("Проверяю обновления… (сейчас сборка $cur)")
                val info = latest()
                if (info == null) { ui("Обновлений не найдено."); return@Thread }
                if (info.build <= cur) { ui("Установлена последняя версия (сборка $cur)."); return@Thread }
                val dir = File(a.cacheDir, "updates").apply { mkdirs() }
                val f = File(dir, "babelo-update.apk")
                val c = open(info.url)
                val total = c.contentLengthLong
                var done = 0L; var last = -1
                c.inputStream.use { inp -> f.outputStream().use { out ->
                    val buf = ByteArray(65536)
                    while (true) {
                        val n = inp.read(buf); if (n < 0) break
                        out.write(buf, 0, n); done += n
                        val pc = if (total > 0) (done * 100 / total).toInt() else -1
                        if (pc != last) { last = pc; ui(if (pc >= 0) "Скачиваю сборку ${info.build}: $pc %" else "Скачиваю сборку ${info.build}…") }
                    }
                } }
                a.runOnUiThread {
                    if (!a.packageManager.canRequestPackageInstalls()) {
                        say("Разрешите Super Translation Panacea устанавливать приложения и нажмите кнопку обновления ещё раз.")
                        a.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + a.packageName)))
                    } else {
                        say("Скачано. Подтвердите установку в окне Android.")
                        val uri = FileProvider.getUriForFile(a, a.packageName + ".updates", f)
                        a.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                }
            } catch (e: Exception) { ui("Не удалось обновить: ${e.message}") }
        }.start()
    }
}
