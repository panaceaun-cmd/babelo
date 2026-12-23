package com.babelo.app

import android.app.Application

/** Writes any Java crash to settings so it can be read on the main screen after the restart. */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        if (android.app.Application.getProcessName() != packageName) return        // :asr process (Talking translator recognizer): nothing to do
        Cfg.p(this).let { p ->
            if (!p.getBoolean("mig8", false)) {
                val e = p.edit(); p.all.keys.filter { it.startsWith("voice_") }.forEach { e.remove(it) }
                e.putBoolean("mig8", true).apply()
            }
        }
        Cfg.p(this).let { p ->
            if (!p.getBoolean("mig9", false)) { p.edit().remove("dub_ch").putBoolean("mig9", true).apply() }   // new default: original silenced
        }
        Cfg.p(this).let { p ->
            if (!p.getBoolean("mig10", false)) { p.edit().putInt("dub_ch", 1).remove("dub_ch_auto").putBoolean("mig10", true).apply() }   // канал «медиа» был выставлен аварийно — возвращаем отдельный канал с выключенным оригиналом
        }
        Cfg.p(this).let { p ->                              // голос, при первом использовании которого процесс упал: возвращаем голос телефона, чтобы программа не закрывалась снова и снова
            val t = p.getString("voice_trial", null)
            if (t != null) {
                val parts = t.split("|"); val l = parts.getOrNull(0) ?: ""; val id = parts.getOrNull(1) ?: ""
                val e = p.edit().remove("voice_trial")
                if (l.isNotEmpty() && p.getString("voice_$l", "sys") == id && id != "sys") {
                    e.putString("voice_$l", "sys").putString("voice_crashed", "$id ($l)")
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        android.widget.Toast.makeText(this, "Голос «$id» вызвал сбой программы — возвращён голос телефона", android.widget.Toast.LENGTH_LONG).show()
                    }
                }
                e.commit()
            }
        }
        Duck.restore(this)                                 // levels left over from an interrupted translation
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching {
                val time = java.text.SimpleDateFormat("dd.MM HH:mm:ss").format(java.util.Date())
                Cfg.p(this).edit().putString("last_crash",
                    "$time ${e.javaClass.name}: ${e.message}\n" + e.stackTrace.take(6).joinToString("\n")).commit()
            }
            prev?.uncaughtException(t, e)
        }
    }
}
