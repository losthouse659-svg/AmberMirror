package com.lokas.ambermirror.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent

class MirrorTouchService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: MirrorTouchService? = null
            private set

        const val ACTION_DOWN = 0
        const val ACTION_MOVE = 1
        const val ACTION_UP = 2
    }

    private var activeStroke: GestureDescription.StrokeDescription? = null
    private var lastX = 0f
    private var lastY = 0f

    @Volatile
    private var gestureInFlight = false
    @Volatile
    private var hasPendingMove = false
    @Volatile
    private var pendingX = 0f
    @Volatile
    private var pendingY = 0f
    @Volatile
    private var pendingUp = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    @Synchronized
    fun injectTouch(action: Int, normX: Float, normY: Float) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return

        val dm = DisplayMetrics()
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)

        val px = (normX.coerceIn(0f, 1f) * dm.widthPixels)
        val py = (normY.coerceIn(0f, 1f) * dm.heightPixels)

        when (action) {
            ACTION_DOWN -> {
                pendingUp = false
                hasPendingMove = false
                lastX = px
                lastY = py
                val path = Path().apply { moveTo(px, py) }
                val stroke = GestureDescription.StrokeDescription(path, 0L, 16L, true)
                activeStroke = stroke
                dispatchSegment(stroke)
            }

            ACTION_MOVE -> {
                if (activeStroke == null) return
                if (gestureInFlight) {
                    pendingX = px
                    pendingY = py
                    hasPendingMove = true
                } else {
                    dispatchMoveTo(px, py, end = false)
                }
            }

            ACTION_UP -> {
                if (gestureInFlight && activeStroke != null) {
                    pendingX = px
                    pendingY = py
                    pendingUp = true
                } else {
                    dispatchMoveTo(px, py, end = true)
                }
            }
        }
    }

    @Synchronized
    private fun dispatchMoveTo(px: Float, py: Float, end: Boolean) {
        val prev = activeStroke
        if (prev == null) {
            if (end) {
                val path = Path().apply { moveTo(px, py) }
                val tap = GestureDescription.StrokeDescription(path, 0L, 20L, false)
                dispatchSegment(tap)
            }
            return
        }
        val path = Path().apply {
            moveTo(lastX, lastY)
            lineTo(px, py)
        }
        lastX = px
        lastY = py
        val next = prev.continueStroke(path, 0L, 12L, !end)
        activeStroke = if (end) null else next
        dispatchSegment(next)
    }

    private fun dispatchSegment(stroke: GestureDescription.StrokeDescription) {
        gestureInFlight = true
        try {
            val ok = dispatchGesture(
                GestureDescription.Builder().addStroke(stroke).build(),
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        onSegmentDone()
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        synchronized(this@MirrorTouchService) {
                            gestureInFlight = false
                            activeStroke = null
                            hasPendingMove = false
                            pendingUp = false
                        }
                    }
                },
                null
            )
            if (!ok) {
                gestureInFlight = false
                activeStroke = null
            }
        } catch (_: Throwable) {
            gestureInFlight = false
            activeStroke = null
        }
    }

    @Synchronized
    private fun onSegmentDone() {
        gestureInFlight = false
        if (pendingUp) {
            pendingUp = false
            hasPendingMove = false
            dispatchMoveTo(pendingX, pendingY, end = true)
        } else if (hasPendingMove && activeStroke != null) {
            hasPendingMove = false
            dispatchMoveTo(pendingX, pendingY, end = false)
        }
    }
}
