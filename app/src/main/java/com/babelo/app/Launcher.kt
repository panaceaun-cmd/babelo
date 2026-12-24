package com.babelo.app

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.widget.*

/** Tap on the 🌐 button / gesture: opens the main menu of the app (MainActivity, page "home"). */
object Launcher {
    private val h = Handler(Looper.getMainLooper())
    private var v: android.view.View? = null
    val isShown get() = v != null

    /** Одно меню на всё приложение: открывается главный экран (4 направления, «Настройки», режим Онлайн/Офлайн, «Обновить», «Полное закрытие»).
     *  Прежняя отдельная панель поверх экрана удалена — она дублировала это меню. */
    fun show(c: Context) { h.post {
        val ctx = c.applicationContext
        MainActivity.wantPage = "home"
        try { ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) { }
    } }

    fun hide(c: Context) { h.post {
        val view = v ?: return@post
        v = null
        val wm = c.applicationContext.getSystemService(WindowManager::class.java)
        view.animate().translationX(c.applicationContext.resources.displayMetrics.widthPixels.toFloat()).setDuration(180).withEndAction { runCatching { wm.removeView(view) } }.start()
    } }

    /** Stops everything, restores the sound levels and starts the program again (new process). */
    fun restart(c: Context) {
        val ctx = c.applicationContext
        Toggle.quit(ctx); MenuOverlay.hide(ctx); FloatingButton.hide(ctx)
        runCatching { ctx.startService(Intent(ctx, TranslateService::class.java).setAction(TranslateService.ACTION_QUIT)) }
        val again = PendingIntent.getActivity(ctx, 77, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT)
        runCatching { ctx.getSystemService(AlarmManager::class.java).set(AlarmManager.RTC, System.currentTimeMillis() + 1500, again) }
        h.postDelayed({
            Duck.restore(ctx); Engines.release()
            android.os.Process.killProcess(android.os.Process.myPid())
        }, 700)
    }
}
