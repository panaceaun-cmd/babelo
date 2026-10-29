package com.babelo.app

import android.app.Application

/** Writes any Java crash to settings so it can be read on the main screen after the restart. */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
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
