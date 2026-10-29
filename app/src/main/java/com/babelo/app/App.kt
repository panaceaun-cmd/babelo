package com.babelo.app

import android.app.Application

/** Writes any Java crash to settings so it can be read on the main screen after the restart. */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Cfg.p(this).let { p ->
            if (!p.getBoolean("mig8", false)) {
                val e = p.edit(); p.all.keys.filter { it.startsWith("voice_") }.forEach { e.remove(it) }
                e.putBoolean("mig8", true).apply()
            }
        }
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
