package com.cheese.roomtrace.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import com.cheese.roomtrace.data.NUM_SECTORS
import com.cheese.roomtrace.data.RoomScanSession
import com.cheese.roomtrace.data.RoomSnapshot
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Translucent top-down 2D room radar shown during scanning and first-person exploration.
 */
class MiniRadarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var session: RoomScanSession? = null
    var snapshot: RoomSnapshot? = null
    var playerX: Float = 0f
    var playerZ: Float = 0f
    var playerYawDeg: Float = 0f
    var showPredicted: Boolean = true

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(165, 10, 16, 28)
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(180, 0, 229, 255)
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(55, 0, 200, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1.4f
    }
    private val wallFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(45, 0, 229, 255)
        style = Paint.Style.FILL
    }
    private val scannedWallPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(240, 0, 229, 255)
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }
    private val predictedWallPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(210, 179, 136, 255)
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val unscannedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(75, 160, 190, 220)
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }
    private val exitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(255, 255, 45, 85)
        style = Paint.Style.STROKE
        strokeWidth = 6f
        strokeCap = Paint.Cap.ROUND
    }
    private val itemPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(180, 0, 180, 255)
        style = Paint.Style.FILL
    }
    private val aiItemPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(150, 179, 136, 255)
        style = Paint.Style.FILL
    }
    private val conePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(75, 255, 255, 255)
        style = Paint.Style.FILL
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val polyPath = Path()
    private val conePath = Path()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width * 0.5f
        val cy = height * 0.5f
        val r = min(cx, cy) - 6f
        if (r <= 8f) return

        canvas.drawCircle(cx, cy, r, bgPaint)
        canvas.drawCircle(cx, cy, r * 0.66f, ringPaint)
        canvas.drawCircle(cx, cy, r * 0.33f, ringPaint)
        canvas.drawCircle(cx, cy, r, borderPaint)

        val sectors = snapshot?.sectors ?: session?.sectors?.toList() ?: return
        val maxDist = sectors.maxOfOrNull { it.distanceMeters }?.coerceAtLeast(3.2f) ?: 3.5f
        val scale = (r * 0.82f) / maxDist

        polyPath.reset()
        for (i in 0 until NUM_SECTORS) {
            val (wx, wz) = sectors[i].wallPoint()
            val sx = cx + wx * scale
            val sy = cy + wz * scale
            if (i == 0) polyPath.moveTo(sx, sy) else polyPath.lineTo(sx, sy)
        }
        polyPath.close()
        canvas.drawPath(polyPath, wallFillPaint)

        // Sector walls
        for (i in 0 until NUM_SECTORS) {
            val s1 = sectors[i]
            val s2 = sectors[(i + 1) % NUM_SECTORS]
            val (x1, z1) = s1.wallPoint()
            val (x2, z2) = s2.wallPoint()
            val paint = when {
                s1.isPredicted && showPredicted -> predictedWallPaint
                s1.wallCoverage >= 0.35f -> scannedWallPaint
                else -> unscannedPaint
            }
            canvas.drawLine(cx + x1 * scale, cy + z1 * scale, cx + x2 * scale, cy + z2 * scale, paint)
        }

        // Items (only in snapshot mode)
        snapshot?.let { snap ->
            for (it in snap.scannedItems) {
                canvas.drawCircle(cx + it.x * scale, cy + it.z * scale, 5.5f, itemPaint)
            }
            if (showPredicted) {
                for (it in snap.predictedItems) {
                    canvas.drawCircle(cx + it.x * scale, cy + it.z * scale, 4.5f, aiItemPaint)
                }
            }
        }

        // Red exits
        val exits = snapshot?.exits ?: session?.exits.orEmpty()
        for (ex in exits) {
            canvas.drawLine(
                cx + ex.startX * scale, cy + ex.startZ * scale,
                cx + ex.endX * scale, cy + ex.endZ * scale,
                exitPaint
            )
        }

        // Player position + FOV cone
        val px = cx + playerX * scale
        val py = cy + playerZ * scale
        val yawRad = Math.toRadians(playerYawDeg.toDouble())
        val fov = Math.toRadians(28.0)
        val cl = r * 0.44f
        conePath.reset()
        conePath.moveTo(px, py)
        conePath.lineTo(px + (sin(yawRad - fov) * cl).toFloat(), py + (-cos(yawRad - fov) * cl).toFloat())
        conePath.lineTo(px + (sin(yawRad + fov) * cl).toFloat(), py + (-cos(yawRad + fov) * cl).toFloat())
        conePath.close()
        canvas.drawPath(conePath, conePaint)
        canvas.drawCircle(px, py, 6f, dotPaint)
    }
}
