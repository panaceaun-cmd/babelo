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
    private var startSpread = 0f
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

    private fun apply() {
        h.removeCallbacksAndMessages(null)
        if (!prefs.getBoolean("gesture", false)) {
            ctl?.unregisterAllCallbacks(); ctl = null
            setTouchMode(false)                    // back to 100% standard touches
            return
        }
        setTouchMode(true)
        h.postDelayed({
            try {
                ctl = getTouchInteractionController(Display.DEFAULT_DISPLAY).also {
                    it.registerCallback(mainExecutor, object : TouchInteractionController.Callback {
                        override fun onMotionEvent(e: MotionEvent) = handle(e)
                        override fun onStateChanged(state: Int) {}
                    })
                }
            } catch (e: Exception) {                // phone does not support it -> switch it off, keep touches normal
                prefs.edit().putBoolean("gesture", false).apply()
            }
        }, 400)
    }

    private fun spread(e: MotionEvent): Float {
        var cx = 0f; var cy = 0f
        for (i in 0 until e.pointerCount) { cx += e.getX(i); cy += e.getY(i) }
        cx /= e.pointerCount; cy /= e.pointerCount
        var s = 0f
        for (i in 0 until e.pointerCount) s += hypot(e.getX(i) - cx, e.getY(i) - cy)
        return s / e.pointerCount
    }

    private fun handle(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                armed = false; h.removeCallbacksAndMessages(null)
                h.postDelayed({ if (!armed) ctl?.requestDelegating() }, 90)   // 1-2 fingers = normal touch
            }
            MotionEvent.ACTION_POINTER_DOWN ->
                if (e.pointerCount >= 3 && !armed) {
                    armed = true; startSpread = spread(e); h.removeCallbacksAndMessages(null)
                    h.postDelayed({ if (armed) { armed = false; ctl?.requestDelegating() } }, 700) // not a pinch -> give back
                }
            MotionEvent.ACTION_MOVE ->
                if (armed && e.pointerCount >= 3 && startSpread > 150f && spread(e) < startSpread * 0.6f) {
                    armed = false; h.removeCallbacksAndMessages(null)
                    Toggle.fire(this)            // start, or stop if already running
                }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { armed = false; h.removeCallbacksAndMessages(null) }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}
    override fun onDestroy() { if (::prefs.isInitialized) prefs.unregisterOnSharedPreferenceChangeListener(listener) }
}
