package com.babelo.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.TouchInteractionController
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.MotionEvent
import android.view.accessibility.AccessibilityEvent
import kotlin.math.hypot

/** Detects "3 fingers converge to center" system-wide; all other touches are passed through to apps. */
class GestureService : AccessibilityService() {
    private var ctl: TouchInteractionController? = null
    private val h = Handler(Looper.getMainLooper())
    private var startSpread = 0f
    private var armed = false

    override fun onServiceConnected() {
        ctl = getTouchInteractionController(Display.DEFAULT_DISPLAY).also {
            it.registerCallback(mainExecutor, object : TouchInteractionController.Callback {
                override fun onMotionEvent(e: MotionEvent) = handle(e)
                override fun onStateChanged(state: Int) {
                    if (state == TouchInteractionController.STATE_CLEAR) armed = false
                }
            })
        }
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
                armed = false
                // not a 3-finger touch within 120 ms -> hand touches back to the app under the finger
                h.postDelayed({ if (!armed) ctl?.requestDelegating() }, 120)
            }
            MotionEvent.ACTION_POINTER_DOWN ->
                if (e.pointerCount == 3) { armed = true; startSpread = spread(e) }
            MotionEvent.ACTION_MOVE ->
                if (armed && e.pointerCount == 3 && startSpread > 150f && spread(e) < startSpread * 0.6f) {
                    armed = false
                    Toggle.fire(this)
                }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}
}
