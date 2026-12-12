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

    fun injectTouch(action: Int, normX: Float, normY: Float) {
        val dm = DisplayMetrics()
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)

        val px = (normX.coerceIn(0f, 1f) * dm.widthPixels)
        val py = (normY.coerceIn(0f, 1f) * dm.heightPixels)

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return

        try {
            when (action) {
                ACTION_DOWN -> {
                    lastX = px
                    lastY = py
                    val path = Path().apply { moveTo(px, py) }
                    val stroke = GestureDescription.StrokeDescription(path, 0L, 40L, true)
                    activeStroke = stroke
                    dispatchGesture(
                        GestureDescription.Builder().addStroke(stroke).build(),
                        null,
                        null
                    )
                }

                ACTION_MOVE -> {
                    val prev = activeStroke ?: return
                    val path = Path().apply {
                        moveTo(lastX, lastY)
                        lineTo(px, py)
                    }
                    lastX = px
                    lastY = py
                    val nextStroke = prev.continueStroke(path, 0L, 24L, true)
                    activeStroke = nextStroke
                    dispatchGesture(
                        GestureDescription.Builder().addStroke(nextStroke).build(),
                        null,
                        null
                    )
                }

                ACTION_UP -> {
                    val prev = activeStroke
                    activeStroke = null
                    if (prev != null) {
                        val path = Path().apply {
                            moveTo(lastX, lastY)
                            lineTo(px, py)
                        }
                        val endStroke = prev.continueStroke(path, 0L, 16L, false)
                        dispatchGesture(
                            GestureDescription.Builder().addStroke(endStroke).build(),
                            null,
                            null
                        )
                    } else {
                        val path = Path().apply { moveTo(px, py) }
                        val tap = GestureDescription.StrokeDescription(path, 0L, 30L, false)
                        dispatchGesture(
                            GestureDescription.Builder().addStroke(tap).build(),
                            null,
                            null
                        )
                    }
                }
            }
        } catch (_: Throwable) {
            activeStroke = null
        }
    }
}
