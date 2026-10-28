package com.babelo.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.TouchInteractionController
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.MotionEvent
import android.view.accessibility.AccessibilityEvent
import kotlin.math.hypot

/**
 * By default this service does NOT touch your screen input at all (normal touches, no TalkBack-like behaviour).
 * Only if the "3-finger gesture" switch is ON in the app does it ask Android for touch interception;
 * even then every 1- or 2-finger touch is handed straight back to the app after ~90 ms.
 */
class GestureService : AccessibilityService() {
    private var ctl: TouchInteractionController? = null
    private val h = Handler(Looper.getMainLooper())
    private lateinit var prefs: SharedPreferences
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, k -> if (k == "gesture") apply() }
    private var armed = false

    override fun onServiceConnected() {
        prefs = getSharedPreferences("b", MODE_PRIVATE)
        prefs.registerOnSharedPreferenceChangeListener(listener)
        apply()
    }

    private fun setTouchMode(on: Boolean) {
        val info = serviceInfo ?: return
        info.flags = if (on) info.flags or AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE
                     else info.flags and AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE.inv()
        serviceInfo = info
    }

    private var failMsg: String? = null
    private fun status(t: String) = prefs.edit().putString("gesture_status", t).apply()

    private fun apply() {
        h.removeCallbacksAndMessages(null)
        if (!prefs.getBoolean("gesture", false)) {
            runCatching { ctl?.unregisterAllCallbacks() }; ctl = null
            setTouchMode(false)                    // back to 100% standard touches
            status(failMsg ?: "выключен"); failMsg = null
            return
        }
        setTouchMode(true)
        status("включаю…")
        h.postDelayed({ tryRegister(1) }, 500)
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
            status("активен")
        } catch (e: Exception) {
            if (n < 6) h.postDelayed({ tryRegister(n + 1) }, 700)   // system needs a moment to apply the flag
            else {                                                   // not supported -> keep touches normal
                failMsg = "не поддерживается телефоном (${e.javaClass.simpleName})"
                prefs.edit().putBoolean("gesture", false).apply()
            }
        }
    }

    private var cx0 = 0f; private var cy0 = 0f

    private fun centroid(e: MotionEvent): Pair<Float, Float> {
        var x = 0f; var y = 0f
        for (i in 0 until e.pointerCount) { x += e.getX(i); y += e.getY(i) }
        return x / e.pointerCount to y / e.pointerCount
    }

    private fun buzz() {
        val v = getSystemService(android.os.Vibrator::class.java)
        v?.vibrate(android.os.VibrationEffect.createOneShot(70, android.os.VibrationEffect.DEFAULT_AMPLITUDE))
    }

    /**
     * Gesture: put THREE fingers on the screen together and HOLD still for ~0.6 s (phone buzzes).
     * Not a swipe, pinch, tap or long-press of one finger -> not used by YouTube or the phone UI.
     * Same gesture again switches translation off.
     */
    private fun handle(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                armed = false; h.removeCallbacksAndMessages(null)
                h.postDelayed({ if (!armed) ctl?.requestDelegating() }, 120)   // 1-2 fingers = normal touch
            }
            MotionEvent.ACTION_POINTER_DOWN ->
                if (e.pointerCount == 3 && !armed) {
                    armed = true; h.removeCallbacksAndMessages(null)
                    val (x, y) = centroid(e); cx0 = x; cy0 = y
                    h.postDelayed({ if (armed) { armed = false; buzz(); Toggle.fire(this) } }, 600)
                } else if (e.pointerCount > 3 && armed) {            // 4+ fingers: not our gesture
                    armed = false; h.removeCallbacksAndMessages(null); ctl?.requestDelegating()
                }
            MotionEvent.ACTION_MOVE ->
                if (armed) {
                    val (x, y) = centroid(e)
                    if (hypot(x - cx0, y - cy0) > 60f) {             // fingers moved = a swipe, give it back
                        armed = false; h.removeCallbacksAndMessages(null); ctl?.requestDelegating()
                    }
                }
            MotionEvent.ACTION_POINTER_UP ->
                if (armed) { armed = false; h.removeCallbacksAndMessages(null) }  // released early: cancel
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { armed = false; h.removeCallbacksAndMessages(null) }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}
    override fun onDestroy() { if (::prefs.isInitialized) prefs.unregisterOnSharedPreferenceChangeListener(listener) }
}
