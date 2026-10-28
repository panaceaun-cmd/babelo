package com.babelo.app

import android.content.Context
import android.content.Intent

/** One entry point for gesture + floating button: start/stop translation, asking capture consent when needed. */
object Toggle {
    fun fire(c: Context) {
        val svc = Intent(c, TranslateService::class.java).setAction(TranslateService.ACTION_TOGGLE)
        when {
            TranslateService.running -> c.startService(svc)
            TranslateService.projectionData == null ->
                c.startActivity(Intent(c, MainActivity::class.java).putExtra("consent", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS))
            else -> c.startForegroundService(svc)
        }
    }
}
