package com.babelo.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.TouchInteractionController
import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.MotionEvent
import android.view.accessibility.AccessibilityEvent
import kotlin.math.hypot

/**
 * Touch interception (needed to see a 3-finger hold) is switched ON ONLY while a video/audio is playing
 * or translation is running. Otherwise the phone's touch handling is completely untouched (zero lag).
 */
class GestureService : AccessibilityService() {
    companion object { @Volatile var instance: GestureService? = null }

    private var ctl: TouchInteractionController? = null
    private val h = Handler(Looper.getMainLooper())
    private lateinit var prefs: SharedPreferences
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, k -> if (k == "gesture" || k == "closed") refresh() }
    private val audioCb = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) { refresh() }
    }
    private var armed = false
    private var active = false
    private var failMsg: String? = null
    private var cx0 = 0f; private var cy0 = 0f

    override fun onServiceConnected() {
        instance = this
        prefs = getSharedPreferences("b", MODE_PRIVATE)
        prefs.registerOnSharedPreferenceChangeListener(listener)
        if (prefs.getBoolean("bubble", false) && !Cfg.closed(this)) FloatingButton.show(this)     // comes back by itself after any restart
        getSystemService(AudioManager::class.java).registerAudioPlaybackCallback(audioCb, h)
        refresh()
    }

    private fun mediaPlaying() = getSystemService(AudioManager::class.java).activePlaybackConfigurations.any {
        val u = it.audioAttributes.usage
        u == AudioAttributes.USAGE_MEDIA || u == AudioAttributes.USAGE_GAME || u == AudioAttributes.USAGE_UNKNOWN
    }

    private fun status(t: String) = prefs.edit().putString("gesture_status", t).apply()

    private fun setTouchMode(on: Boolean) {
        val info = serviceInfo ?: return
        info.flags = if (on) info.flags or AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE
                     else info.flags and AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE.inv()
        serviceInfo = info
    }

    fun refresh() {
        h.post {
            if (!::prefs.isInitialized) return@post
            val enabled = prefs.getBoolean("gesture", false) && !Cfg.closed(this)
            if (enabled) failMsg = null
            val want = enabled && (TranslateService.running || mediaPlaying())
            if (want != active) {
                active = want; h.removeCallbacksAndMessages(null); armed = false
                if (want) { setTouchMode(true); status("включаю…"); h.postDelayed({ tryRegister(1) }, 500) }
                else { runCatching { ctl?.unregisterAllCallbacks() }; ctl = null; setTouchMode(false) }
            }
            if (!want) status(if (enabled) "ждёт воспроизведения — касания пока обычные" else failMsg ?: "выключен")
        }
    }

    private fun tryRegister(n: Int) {
        try {
            runCatching { ctl?.unregisterAllCallbacks() }
            ctl = getTouchInteractionController(Display.DEFAULT_DISPLAY).also {
                it.registerCallback(mainExecutor, object : TouchInteractionController.Callback {
                    override fun onMotionEvent(e: MotionEvent) = handle(e)
                    override fun onStateChanged(state: Int) {}
                })
            }
            status("активен (идёт воспроизведение)")
        } catch (e: Exception) {
            if (n < 6) h.postDelayed({ tryRegister(n + 1) }, 700)
            else { failMsg = "не поддерживается телефоном (${e.javaClass.simpleName})"; prefs.edit().putBoolean("gesture", false).apply() }
        }
    }

    private fun centroid(e: MotionEvent): Pair<Float, Float> {
        var x = 0f; var y = 0f
        for (i in 0 until e.pointerCount) { x += e.getX(i); y += e.getY(i) }
        return x / e.pointerCount to y / e.pointerCount
    }

    private fun buzz() {
        val v = getSystemService(android.os.Vibrator::class.java)
        v?.vibrate(android.os.VibrationEffect.createOneShot(70, android.os.VibrationEffect.DEFAULT_AMPLITUDE))
    }

    /** Gesture: 3 fingers down together and held still ~0.6 s (phone buzzes). Same gesture again = off. */
    private fun handle(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                armed = false; h.removeCallbacksAndMessages(null)
                h.postDelayed({ if (!armed) ctl?.requestDelegating() }, Cfg.gestureWindowMs(this).toLong())
            }
            MotionEvent.ACTION_POINTER_DOWN ->
                if (e.pointerCount == 3 && !armed) {
                    armed = true; h.removeCallbacksAndMessages(null)
                    val (x, y) = centroid(e); cx0 = x; cy0 = y
                    h.postDelayed({ if (armed) { armed = false; buzz(); Toggle.fire(this, 1800) } }, 600)
                } else if (e.pointerCount > 3 && armed) {
                    armed = false; h.removeCallbacksAndMessages(null); ctl?.requestDelegating()
                }
            MotionEvent.ACTION_MOVE ->
                if (armed) {
                    val (x, y) = centroid(e)
                    if (hypot(x - cx0, y - cy0) > 60f) { armed = false; h.removeCallbacksAndMessages(null); ctl?.requestDelegating() }
                }
            MotionEvent.ACTION_POINTER_UP -> if (armed) { armed = false; h.removeCallbacksAndMessages(null) }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { armed = false; h.removeCallbacksAndMessages(null) }
        }
    }

    private var lastKey = 0L
    /** Side volume buttons control the translation volume while translating (otherwise they work as usual). */
    override fun onKeyEvent(event: android.view.KeyEvent): Boolean {
        val k = event.keyCode
        if ((k != android.view.KeyEvent.KEYCODE_VOLUME_UP && k != android.view.KeyEvent.KEYCODE_VOLUME_DOWN) || !TranslateService.running) return false
        if (event.action == android.view.KeyEvent.ACTION_DOWN) {
            val n = Duck.step(this, k == android.view.KeyEvent.KEYCODE_VOLUME_UP)
            h.post {
                android.widget.Toast.makeText(this, "Громкость перевода: " + (if (n == 0) "выкл" else "$n %"), android.widget.Toast.LENGTH_SHORT).show()
            }
        }
        return true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}
    override fun onDestroy() {
        instance = null
        runCatching { getSystemService(AudioManager::class.java).unregisterAudioPlaybackCallback(audioCb) }
        if (::prefs.isInitialized) prefs.unregisterOnSharedPreferenceChangeListener(listener)
    }
}
