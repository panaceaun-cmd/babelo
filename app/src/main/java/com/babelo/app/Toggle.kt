package com.babelo.app

import android.content.Context
import android.content.Intent
import android.os.SystemClock

/**
 * One entry point for gesture / on-screen button / tile.
 *  off -> press : start translating at once (video starts too)
 *  on  -> press : menu slides out (press again later: menu closes)
 *  on  -> two presses within windowMs : stop translating
 */
object Toggle {
    private var lastFire = 0L

    fun needsConsent() = !TranslateService.armed && TranslateService.projectionData == null

    fun consentIntent(c: Context) = Intent(c, MainActivity::class.java).putExtra("consent", true)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)

    fun fire(c: Context, windowMs: Long = 450) {
        val ctx = c.applicationContext
        val now = SystemClock.uptimeMillis()
        val quick = now - lastFire < windowMs
        lastFire = now
        if (!TranslateService.running) { start(ctx); return }
        if (quick) { stopNow(ctx); return }                         // double press / double gesture = off
        if (MenuOverlay.isShown) MenuOverlay.hide(ctx) else MenuOverlay.show(ctx)
    }

    private fun start(c: Context) {
        val i = Intent(c, TranslateService::class.java).setAction(TranslateService.ACTION_START)
        when {
            TranslateService.armed -> c.startService(i)                      // already foreground: instant, no dialog
            TranslateService.projectionData != null -> c.startForegroundService(i)
            else -> c.startActivity(consentIntent(c))                        // asked only the very first time
        }
    }

    fun stopNow(c: Context) {
        MenuOverlay.hide(c)
        c.startService(Intent(c, TranslateService::class.java).setAction(TranslateService.ACTION_STOP))
    }

    fun quit(c: Context) {
        MenuOverlay.hide(c)
        c.startService(Intent(c, TranslateService::class.java).setAction(TranslateService.ACTION_QUIT))
    }
}
