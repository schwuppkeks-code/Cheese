package com.cheese.roomtrace.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.cheese.roomtrace.data.ExitGate
import com.cheese.roomtrace.data.LineKind
import com.cheese.roomtrace.data.LiveVisionFrame
import com.cheese.roomtrace.data.NUM_SECTORS
import com.cheese.roomtrace.data.RoomScanSession
import com.cheese.roomtrace.data.Vec3
import com.cheese.roomtrace.sensors.SensorTracker
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Live AR overlay drawn over CameraX PreviewView.
 * Renders:
 * - Projected VR Guardian blue safety grid & scanned floor boundary
 * - Live electric blue edge-tracing lines for walls, baseboards, ceiling, and items
 * - World-anchored crimson red exit barrier gates across marked doorways
 * - Drag-to-place red exit line interaction during the initial exit-marking step
 */
class GuardianOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var sensorTracker: SensorTracker? = null
    var scanSession: RoomScanSession? = null
    var visionFrame: LiveVisionFrame? = null
    var allowExitDrawing: Boolean = true
    var isScanning: Boolean = false
    var onExitCreated: ((ExitGate) -> Unit)? = null

    private var dragStart: PointF? = null
    private var dragCurrent: PointF? = null
    private var pendingTapPoint: PointF? = null
    private var pulsePhase = 0f

    private val blueGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.argb(85, 0, 176, 255)
        strokeWidth = 9f
    }

    private val blueLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.argb(235, 0, 229, 255)
        strokeWidth = 3.2f
    }

    private val floorSeamPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.argb(250, 41, 121, 255)
        strokeWidth = 5.5f
    }

    private val ceilingSeamPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.argb(180, 128, 216, 255)
        strokeWidth = 2.6f
    }

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.0f
        color = Color.argb(95, 0, 184, 255)
    }

    private val perimeterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 6f
        color = Color.argb(230, 0, 229, 255)
        pathEffect = DashPathEffect(floatArrayOf(22f, 10f), 0f)
    }

    private val itemBracketPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
        color = Color.argb(225, 0, 210, 255)
    }

    private val itemFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(32, 0, 190, 255)
    }

    private val exitGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 14f
        strokeCap = Paint.Cap.ROUND
        color = Color.argb(115, 255, 45, 85)
    }

    private val exitLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 5.5f
        strokeCap = Paint.Cap.ROUND
        color = Color.argb(255, 255, 45, 85)
    }

    private val exitFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val exitStripePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f
        color = Color.argb(150, 255, 110, 130)
    }

    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 30f
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
        setShadowLayer(6f, 0f, 2f, Color.BLACK)
    }

    private val reticlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.4f
        color = Color.argb(155, 255, 255, 255)
    }

    private val tempPath = Path()
    private val tempRect = RectF()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 1f || h <= 1f) return

        pulsePhase += 0.055f
        val pulse = 0.72f + 0.28f * sin(pulsePhase)

        val tracker = sensorTracker
        val pose = tracker?.getPose()
        val session = scanSession

        // 1. Projected VR Guardian safety grid on the floor plane
        if (tracker != null && pose != null) {
            drawFloorSafetyGrid(canvas, w, h, tracker, pose.deviceToWorld, session, pulse)
        }

        // 2. Live blue edge-tracing wireframe lines & item brackets from CameraX vision
        visionFrame?.let { frame ->
            drawLiveVisionLines(canvas, w, h, frame, pulse)
        }

        // 3. World-anchored RED exit barrier laser gates
        if (tracker != null && pose != null && session != null) {
            drawAnchoredExits(canvas, w, h, tracker, pose.deviceToWorld, session.exits, pulse)
        }

        // 4. Active exit drawing preview line (either drag or 2-tap)
        if (allowExitDrawing) {
            val s = dragStart ?: pendingTapPoint
            val e = dragCurrent
            if (s != null && e != null) {
                exitGlowPaint.alpha = (140 * pulse).toInt()
                canvas.drawLine(s.x, s.y, e.x, e.y, exitGlowPaint)
                canvas.drawLine(s.x, s.y, e.x, e.y, exitLinePaint)
                canvas.drawCircle(s.x, s.y, 14f, exitLinePaint)
                canvas.drawCircle(e.x, e.y, 14f, exitLinePaint)
                canvas.drawText("EXIT LINE", (s.x + e.x) * 0.5f, (s.y + e.y) * 0.5f - 22f, labelPaint)
            } else if (pendingTapPoint != null) {
                canvas.drawCircle(pendingTapPoint!!.x, pendingTapPoint!!.y, 16f + 6f * pulse, exitLinePaint)
                canvas.drawText("Tap second side of exit", w * 0.5f, h * 0.42f, labelPaint)
            }
        }

        // 5. Subtle spatial crosshair reticle during scan
        if (isScanning) {
            val cx = w * 0.5f
            val cy = h * 0.5f
            canvas.drawCircle(cx, cy, 18f, reticlePaint)
            canvas.drawLine(cx - 30f, cy, cx - 12f, cy, reticlePaint)
            canvas.drawLine(cx + 12f, cy, cx + 30f, cy, reticlePaint)
            canvas.drawLine(cx, cy - 30f, cx, cy - 12f, reticlePaint)
            canvas.drawLine(cx, cy + 12f, cx, cy + 30f, reticlePaint)
        }

        postInvalidateOnAnimation()
    }

    private fun drawFloorSafetyGrid(
        canvas: Canvas,
        w: Float,
        h: Float,
        tracker: SensorTracker,
        d2w: FloatArray,
        session: RoomScanSession?,
        pulse: Float
    ) {
        val alphaBase = if (isScanning) 130f else 82f
        gridPaint.alpha = (alphaBase * pulse).toInt().coerceIn(30, 220)

        // Concentric distance safety rings on the floor (y = 0)
        val radii = floatArrayOf(1.2f, 2.2f, 3.2f)
        for (r in radii) {
            var prev: Pair<Float, Float>? = null
            for (deg in 0..360 step 15) {
                val rad = Math.toRadians(deg.toDouble())
                val pt = tracker.roomPointToScreen(
                    Vec3((sin(rad) * r).toFloat(), 0f, (-cos(rad) * r).toFloat()),
                    d2w
                )
                if (pt != null && prev != null &&
                    isNearScreen(pt.first, pt.second) && isNearScreen(prev.first, prev.second)
                ) {
                    canvas.drawLine(prev.first * w, prev.second * h, pt.first * w, pt.second * h, gridPaint)
                }
                prev = pt
            }
        }

        // Radial floor rays
        for (deg in 0 until 360 step 30) {
            val rad = Math.toRadians(deg.toDouble())
            val p1 = tracker.roomPointToScreen(Vec3((sin(rad) * 1.0f).toFloat(), 0f, (-cos(rad) * 1.0f).toFloat()), d2w)
            val p2 = tracker.roomPointToScreen(Vec3((sin(rad) * 3.8f).toFloat(), 0f, (-cos(rad) * 3.8f).toFloat()), d2w)
            if (p1 != null && p2 != null && isNearScreen(p1.first, p1.second) && isNearScreen(p2.first, p2.second)) {
                canvas.drawLine(p1.first * w, p1.second * h, p2.first * w, p2.second * h, gridPaint)
            }
        }

        // Glowing blue VR Guardian boundary perimeter line along scanned floor-wall seam
        if (session != null) {
            perimeterPaint.alpha = ((if (isScanning) 235 else 135) * pulse).toInt().coerceIn(50, 255)
            perimeterPaint.pathEffect = DashPathEffect(floatArrayOf(20f, 10f), -pulsePhase * 40f)
            for (i in 0 until NUM_SECTORS) {
                val s1 = session.sectors[i]
                val s2 = session.sectors[(i + 1) % NUM_SECTORS]
                if (!isScanning && s1.distanceSamples < 1 && s2.distanceSamples < 1) continue
                val (x1, z1) = s1.wallPoint()
                val (x2, z2) = s2.wallPoint()
                val p1 = tracker.roomPointToScreen(Vec3(x1, 0f, z1), d2w)
                val p2 = tracker.roomPointToScreen(Vec3(x2, 0f, z2), d2w)
                if (p1 != null && p2 != null && isNearScreen(p1.first, p1.second) && isNearScreen(p2.first, p2.second)) {
                    val paint = if (s1.hasExit || s2.hasExit) exitLinePaint else perimeterPaint
                    canvas.drawLine(p1.first * w, p1.second * h, p2.first * w, p2.second * h, paint)
                    // Vertical glowing rib on scanned wall boundaries
                    if (isScanning && s1.wallCoverage > 0.35f && i % 2 == 0) {
                        val topP = tracker.roomPointToScreen(Vec3(x1, 2.3f, z1), d2w)
                        if (topP != null && isNearScreen(topP.first, topP.second)) {
                            blueGlowPaint.alpha = 52
                            canvas.drawLine(p1.first * w, p1.second * h, topP.first * w, topP.second * h, blueGlowPaint)
                        }
                    }
                }
            }
        }
    }

    private fun drawLiveVisionLines(
        canvas: Canvas,
        w: Float,
        h: Float,
        frame: LiveVisionFrame,
        pulse: Float
    ) {
        val intensity = if (isScanning) 1.0f else 0.58f
        for (line in frame.lines) {
            val sx1 = line.x1 * w
            val sy1 = line.y1 * h
            val sx2 = line.x2 * w
            val sy2 = line.y2 * h
            val alpha = (line.strength * 235f * intensity * pulse).toInt().coerceIn(45, 255)
            when (line.kind) {
                LineKind.FLOOR_SEAM -> {
                    blueGlowPaint.alpha = (alpha * 0.55f).toInt()
                    canvas.drawLine(sx1, sy1, sx2, sy2, blueGlowPaint)
                    floorSeamPaint.alpha = alpha
                    canvas.drawLine(sx1, sy1, sx2, sy2, floorSeamPaint)
                }
                LineKind.CEILING_SEAM -> {
                    ceilingSeamPaint.alpha = (alpha * 0.8f).toInt()
                    canvas.drawLine(sx1, sy1, sx2, sy2, ceilingSeamPaint)
                }
                LineKind.WALL_VERTICAL, LineKind.ITEM_EDGE -> {
                    blueGlowPaint.alpha = (alpha * 0.38f).toInt()
                    canvas.drawLine(sx1, sy1, sx2, sy2, blueGlowPaint)
                    blueLinePaint.alpha = alpha
                    canvas.drawLine(sx1, sy1, sx2, sy2, blueLinePaint)
                }
            }
        }

        // Draw crisp VR corner brackets around detected furniture / items
        for (box in frame.items) {
            tempRect.set(box.left * w, box.top * h, box.right * w, box.bottom * h)
            val corner = minOf(tempRect.width(), tempRect.height()) * 0.24f
            itemFillPaint.alpha = (28f * intensity).toInt()
            canvas.drawRect(tempRect, itemFillPaint)

            itemBracketPaint.alpha = (210f * box.strength * intensity).toInt().coerceIn(60, 240)
            // Top-left
            canvas.drawLine(tempRect.left, tempRect.top, tempRect.left + corner, tempRect.top, itemBracketPaint)
            canvas.drawLine(tempRect.left, tempRect.top, tempRect.left, tempRect.top + corner, itemBracketPaint)
            // Top-right
            canvas.drawLine(tempRect.right, tempRect.top, tempRect.right - corner, tempRect.top, itemBracketPaint)
            canvas.drawLine(tempRect.right, tempRect.top, tempRect.right, tempRect.top + corner, itemBracketPaint)
            // Bottom-left
            canvas.drawLine(tempRect.left, tempRect.bottom, tempRect.left + corner, tempRect.bottom, itemBracketPaint)
            canvas.drawLine(tempRect.left, tempRect.bottom, tempRect.left, tempRect.bottom - corner, itemBracketPaint)
            // Bottom-right
            canvas.drawLine(tempRect.right, tempRect.bottom, tempRect.right - corner, tempRect.bottom, itemBracketPaint)
            canvas.drawLine(tempRect.right, tempRect.bottom, tempRect.right, tempRect.bottom - corner, itemBracketPaint)
        }
    }

    private fun drawAnchoredExits(
        canvas: Canvas,
        w: Float,
        h: Float,
        tracker: SensorTracker,
        d2w: FloatArray,
        exits: List<ExitGate>,
        pulse: Float
    ) {
        for (exit in exits) {
            val bl = tracker.roomPointToScreen(Vec3(exit.startX, 0f, exit.startZ), d2w)
            val br = tracker.roomPointToScreen(Vec3(exit.endX, 0f, exit.endZ), d2w)
            val tl = tracker.roomPointToScreen(Vec3(exit.startX, exit.heightMeters, exit.startZ), d2w)
            val tr = tracker.roomPointToScreen(Vec3(exit.endX, exit.heightMeters, exit.endZ), d2w)
            if (bl == null || br == null || tl == null || tr == null) continue
            if (!isNearScreen(bl.first, bl.second) && !isNearScreen(br.first, br.second)) continue

            val blx = bl.first * w; val bly = bl.second * h
            val brx = br.first * w; val bry = br.second * h
            val tlx = tl.first * w; val tly = tl.second * h
            val trx = tr.first * w; val tryY = tr.second * h

            tempPath.reset()
            tempPath.moveTo(blx, bly)
            tempPath.lineTo(brx, bry)
            tempPath.lineTo(trx, tryY)
            tempPath.lineTo(tlx, tly)
            tempPath.close()

            exitFillPaint.shader = LinearGradient(
                blx, bly, tlx, tly,
                Color.argb((115 * pulse).toInt(), 255, 45, 85),
                Color.argb(26, 255, 45, 85),
                Shader.TileMode.CLAMP
            )
            canvas.drawPath(tempPath, exitFillPaint)

            // Horizontal red laser safety bars across doorway
            for (k in 1..4) {
                val f = k / 5f
                val lx1 = blx + (tlx - blx) * f
                val ly1 = bly + (tly - bly) * f
                val lx2 = brx + (trx - brx) * f
                val ly2 = bry + (tryY - bry) * f
                exitStripePaint.alpha = (165 * pulse).toInt()
                canvas.drawLine(lx1, ly1, lx2, ly2, exitStripePaint)
            }

            // Bold floor barrier + vertical posts
            exitGlowPaint.alpha = (135 * pulse).toInt()
            canvas.drawLine(blx, bly, brx, bry, exitGlowPaint)
            canvas.drawLine(blx, bly, tlx, tly, exitGlowPaint)
            canvas.drawLine(brx, bry, trx, tryY, exitGlowPaint)

            canvas.drawLine(blx, bly, brx, bry, exitLinePaint)
            canvas.drawLine(blx, bly, tlx, tly, exitLinePaint)
            canvas.drawLine(brx, bry, trx, tryY, exitLinePaint)
            canvas.drawLine(tlx, tly, trx, tryY, exitLinePaint)

            val labelX = (blx + brx) * 0.5f
            val labelY = (bly + bry) * 0.5f - 28f
            canvas.drawText("EXIT #${exit.id}", labelX, labelY, labelPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!allowExitDrawing || width <= 0 || height <= 0) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragStart = PointF(event.x, event.y)
                dragCurrent = PointF(event.x, event.y)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                dragCurrent?.set(event.x, event.y)
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP -> {
                val start = dragStart
                val end = PointF(event.x, event.y)
                dragStart = null
                dragCurrent = null

                if (start != null) {
                    val dist = hypot(end.x - start.x, end.y - start.y)
                    if (dist >= 55f) {
                        // Dragged across doorway -> immediately commit red exit gate
                        pendingTapPoint = null
                        commitExitScreenLine(start, end)
                    } else {
                        // Two-tap fallback: tap left edge of doorway, then right edge
                        val prev = pendingTapPoint
                        if (prev == null) {
                            pendingTapPoint = end
                        } else if (hypot(end.x - prev.x, end.y - prev.y) >= 40f) {
                            pendingTapPoint = null
                            commitExitScreenLine(prev, end)
                        } else {
                            pendingTapPoint = null
                        }
                    }
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                dragStart = null
                dragCurrent = null
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun commitExitScreenLine(p1: PointF, p2: PointF) {
        val tracker = sensorTracker ?: return
        val session = scanSession ?: return
        val pose = tracker.getPose()
        val estDist = visionFrame?.estimatedWallDistanceM ?: 3.0f
        val f1 = tracker.screenToFloorPoint(p1.x / width, p1.y / height, pose.deviceToWorld, estDist)
        val f2 = tracker.screenToFloorPoint(p2.x / width, p2.y / height, pose.deviceToWorld, estDist)
        val span = hypot(f2.first - f1.first, f2.second - f1.second)
        if (span < 0.35f) {
            // Ensure doorway spans a realistic visible width if user drew near horizon
            val cx = (f1.first + f2.first) * 0.5f
            val cz = (f1.second + f2.second) * 0.5f
            val len = hypot(cx, cz).coerceAtLeast(0.1f)
            val tx = -cz / len
            val tz = cx / len
            val gate = session.addExit(cx - tx * 0.52f, cz - tz * 0.52f, cx + tx * 0.52f, cz + tz * 0.52f)
            onExitCreated?.invoke(gate)
        } else {
            val gate = session.addExit(f1.first, f1.second, f2.first, f2.second)
            onExitCreated?.invoke(gate)
        }
    }

    fun clearPendingTap() {
        pendingTapPoint = null
        dragStart = null
        dragCurrent = null
        invalidate()
    }

    private fun isNearScreen(nx: Float, ny: Float): Boolean =
        nx in -0.6f..1.6f && ny in -0.6f..1.6f
}
