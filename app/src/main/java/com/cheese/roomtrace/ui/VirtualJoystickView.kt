package com.cheese.roomtrace.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot

/**
 * Compact translucent virtual thumbstick for smooth first-person walking in normal or tiny mode.
 */
class VirtualJoystickView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    /** Normalized output in [-1..1]: x = strafe right, y = forward. */
    var onMove: ((x: Float, y: Float) -> Unit)? = null

    private var knobX = 0f
    private var knobY = 0f
    private var activePointerId = MotionEvent.INVALID_POINTER_ID

    private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(85, 10, 20, 36)
        style = Paint.Style.FILL
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(175, 0, 229, 255)
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(190, 0, 229, 255)
        style = Paint.Style.FILL
    }
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(120, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
        strokeCap = Paint.Cap.ROUND
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width * 0.5f
        val cy = height * 0.5f
        val r = minOf(cx, cy) - 8f
        val knobR = r * 0.36f

        canvas.drawCircle(cx, cy, r, basePaint)
        canvas.drawCircle(cx, cy, r, ringPaint)

        // Subtle directional ticks
        val d = r * 0.70f
        canvas.drawLine(cx, cy - d - 8f, cx, cy - d + 4f, arrowPaint)
        canvas.drawLine(cx, cy + d - 4f, cx, cy + d + 8f, arrowPaint)
        canvas.drawLine(cx - d - 8f, cy, cx - d + 4f, cy, arrowPaint)
        canvas.drawLine(cx + d - 4f, cy, cx + d + 8f, cy, arrowPaint)

        canvas.drawCircle(cx + knobX, cy + knobY, knobR, knobPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val cx = width * 0.5f
        val cy = height * 0.5f
        val maxR = (minOf(cx, cy) - 18f).coerceAtLeast(16f)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                if (activePointerId == MotionEvent.INVALID_POINTER_ID) {
                    val idx = event.actionIndex
                    activePointerId = event.getPointerId(idx)
                    updateKnob(event.getX(idx) - cx, event.getY(idx) - cy, maxR)
                    return true
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val idx = event.findPointerIndex(activePointerId)
                if (idx >= 0) {
                    updateKnob(event.getX(idx) - cx, event.getY(idx) - cy, maxR)
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                val idx = event.actionIndex
                if (event.getPointerId(idx) == activePointerId || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    knobX = 0f
                    knobY = 0f
                    onMove?.invoke(0f, 0f)
                    invalidate()
                    return true
                }
            }
        }
        return super.onTouchEvent(event)
    }

    private fun updateKnob(dx: Float, dy: Float, maxR: Float) {
        val dist = hypot(dx, dy)
        if (dist > maxR) {
            knobX = dx / dist * maxR
            knobY = dy / dist * maxR
        } else {
            knobX = dx
            knobY = dy
        }
        onMove?.invoke(knobX / maxR, -knobY / maxR)
        invalidate()
    }
}
