package com.babelo.app

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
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

    fun consentIntent(c: Context) = Intent(c, ConsentActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)

    fun fire(c: Context, windowMs: Long = 450) {
        val ctx = c.applicationContext
        if (Cfg.closed(ctx)) {                                       // started again after a full close
            Cfg.p(ctx).edit().putBoolean("closed", false).apply()
            if (Cfg.p(ctx).getBoolean("bubble", true)) FloatingButton.show(ctx)
        }
        val now = SystemClock.uptimeMillis()
        val quick = now - lastFire < windowMs
        lastFire = now
        if (quick && TranslateService.running) { stopNow(ctx); return }   // double press / double gesture = off
        if (TranslateService.running) {                                    // a direction is working: its own menu
            Launcher.hide(ctx)
            MenuOverlay.hide(ctx); MainActivity.openVt(ctx)
        } else if (com.babelo.app.tt.TtActivity.working()) {                 // Talking translator (лекция) works: its own window
            Launcher.hide(ctx); MenuOverlay.hide(ctx)
            ctx.startActivity(Intent(ctx, com.babelo.app.tt.TtActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        } else if (com.babelo.app.sv.SubtitleService.active || com.babelo.app.sv.OverlayOcrService.active) {   // Subtitle Voice works: its own menu
            Launcher.hide(ctx); MenuOverlay.hide(ctx)
            ctx.startActivity(Intent(ctx, com.babelo.app.sv.SvActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } else {                                                           // nothing is happening: the menu of the 4 directions
            MenuOverlay.hide(ctx)
            if (Launcher.isShown) Launcher.hide(ctx) else Launcher.show(ctx)
        }
    }

    /** Start Video Translation (called from the launcher card). */
    /** Continuous mode needs a player we can pause / seek: if there is none, the video opens in our own window (like the built-in browser on Windows). */
    fun needsOwnPlayer(ctx: Context): Boolean = Cfg.mode(ctx) == "continuous" && !OwnPlayerActivity.isActive()   // like on Windows: continuous translation always plays in our own window
    fun begin(c: Context, direct: Boolean = false) {
        val ctx = c.applicationContext
        if (!TranslateService.running) Cfg.liveSession = false
        if (!direct && needsOwnPlayer(ctx)) { if (AutoLink.fresh()) OwnPlayerActivity.open(ctx, null, true) else AutoLink.start(ctx); return }
        start(ctx)
    }

    /** Видео из приложения, у которого нет ссылки (TikTok, Instagram и т. п.): переводим «вживую» по звуку приложения — любое видео. */
    fun startLive(c: Context) {
        val ctx = c.applicationContext
        Cfg.liveSession = true
        android.widget.Toast.makeText(ctx, "У этого видео нет ссылки — перевожу «вживую» по звуку приложения", android.widget.Toast.LENGTH_LONG).show()
        start(ctx)
    }

    private fun start(c: Context) {
        AutoLink.info(c, "запуск: служба активна=${TranslateService.armed}, разрешение на захват звука=${TranslateService.projectionData != null}")
        val i = Intent(c, TranslateService::class.java).setAction(TranslateService.ACTION_START)
        when {
            TranslateService.armed -> c.startService(i)                      // already foreground: instant, no dialog
            TranslateService.projectionData != null -> c.startForegroundService(i)
            else -> c.startActivity(consentIntent(c))                        // asked only the very first time
        }
    }

    fun stopNow(c: Context) {
        MenuOverlay.hide(c); Launcher.hide(c)
        c.startService(Intent(c, TranslateService::class.java).setAction(TranslateService.ACTION_STOP))
    }

    fun quit(c: Context) {
        MenuOverlay.hide(c)
        c.startService(Intent(c, TranslateService::class.java).setAction(TranslateService.ACTION_QUIT))
    }
}

/** "Полное закрытие программы": every icon/overlay/notification is removed and all work stops. */
object FullClose {
    fun run(c: Context) {
        val ctx = c.applicationContext
        Cfg.p(ctx).edit().putBoolean("closed", true).commit()          // gesture and the 🌐 button stay off until Super Translation Panacea is opened again
        MenuOverlay.hide(ctx); Launcher.hide(ctx)
        FloatingButton.hide(ctx)
        SubtitleOverlay.enabled = false; SubtitleOverlay.hide(ctx); ModeButton.hide(ctx)
        if (TranslateService.running || TranslateService.armed)          // stops translation, capture permission, notification
            runCatching { ctx.startService(Intent(ctx, TranslateService::class.java).setAction(TranslateService.ACTION_QUIT)) }
        Handler(Looper.getMainLooper()).postDelayed({                    // then the whole process ends (memory freed)
            Duck.restore(ctx); Engines.release()
            android.os.Process.killProcess(android.os.Process.myPid())
        }, 700)
    }
}
