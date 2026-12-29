package com.cheese.roomtrace.vision

import android.graphics.Bitmap
import android.graphics.Color
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.cheese.roomtrace.data.DEFAULT_CAMERA_HEIGHT
import com.cheese.roomtrace.data.LineKind
import com.cheese.roomtrace.data.LiveVisionFrame
import com.cheese.roomtrace.data.ScreenItemBox
import com.cheese.roomtrace.data.ScreenLine
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.tan

/**
 * High-speed pure-Kotlin edge, line, furniture-contour, and floor-seam depth analyzer.
 * Runs directly on CameraX YUV_420_888 planes with minimal allocations so it stays fast on 4GB RAM devices.
 */
class LiveEdgeAnalyzer(
    private val getPitchDeg: () -> Float,
    private val getVerticalFovDeg: () -> Float,
    private val getCameraHeightM: () -> Float,
    private val shouldCaptureKeyframe: () -> Boolean,
    private val onResult: (LiveVisionFrame, ByteArray?) -> Unit
) : ImageAnalysis.Analyzer {

    private var gridW = 120
    private var gridH = 160
    private var luma = IntArray(gridW * gridH)
    private var gxBuf = IntArray(gridW * gridH)
    private var gyBuf = IntArray(gridW * gridH)
    private var magBuf = IntArray(gridW * gridH)

    override fun analyze(imageProxy: ImageProxy) {
        try {
            val rotation = imageProxy.imageInfo.rotationDegrees
            val srcW = imageProxy.width
            val srcH = imageProxy.height
            val rotated = (rotation == 90 || rotation == 270)

            // Maintain upright portrait analysis resolution (~120x160)
            val targetW = if (rotated) 120 else 160
            val targetH = if (rotated) 160 else 120
            if (targetW != gridW || targetH != gridH) {
                gridW = targetW
                gridH = targetH
                luma = IntArray(gridW * gridH)
                gxBuf = IntArray(gridW * gridH)
                gyBuf = IntArray(gridW * gridH)
                magBuf = IntArray(gridW * gridH)
            }

            val yPlane = imageProxy.planes[0]
            val uPlane = imageProxy.planes[1]
            val vPlane = imageProxy.planes[2]
            val yBuf = yPlane.buffer
            val uBuf = uPlane.buffer
            val vBuf = vPlane.buffer
            val yRowStride = yPlane.rowStride
            val yPixStride = yPlane.pixelStride
            val uRowStride = uPlane.rowStride
            val uPixStride = uPlane.pixelStride
            val vRowStride = vPlane.rowStride
            val vPixStride = vPlane.pixelStride

            var sumY = 0L
            var floorR = 0L; var floorG = 0L; var floorB = 0L; var floorN = 0
            var lowR = 0L; var lowG = 0L; var lowB = 0L; var lowN = 0
            var wallR = 0L; var wallG = 0L; var wallB = 0L; var wallN = 0
            var ceilR = 0L; var ceilG = 0L; var ceilB = 0L; var ceilN = 0
            var warmSum = 0L
            var brightUpperCount = 0
            var upperCount = 0

            val captureKey = shouldCaptureKeyframe()
            val keyPixels = if (captureKey) IntArray(gridW * gridH) else null

            for (oy in 0 until gridH) {
                val fy = oy.toFloat() / (gridH - 1).coerceAtLeast(1)
                for (ox in 0 until gridW) {
                    val fx = ox.toFloat() / (gridW - 1).coerceAtLeast(1)
                    // Map upright output (fx, fy) back to raw camera sensor coords
                    val sx: Int
                    val sy: Int
                    when (rotation) {
                        90 -> {
                            sx = (fy * (srcW - 1)).toInt()
                            sy = ((1f - fx) * (srcH - 1)).toInt()
                        }
                        270 -> {
                            sx = ((1f - fy) * (srcW - 1)).toInt()
                            sy = (fx * (srcH - 1)).toInt()
                        }
                        180 -> {
                            sx = ((1f - fx) * (srcW - 1)).toInt()
                            sy = ((1f - fy) * (srcH - 1)).toInt()
                        }
                        else -> {
                            sx = (fx * (srcW - 1)).toInt()
                            sy = (fy * (srcH - 1)).toInt()
                        }
                    }

                    val yIdx = sy * yRowStride + sx * yPixStride
                    val yVal = if (yIdx >= 0 && yIdx < yBuf.limit()) (yBuf.get(yIdx).toInt() and 0xFF) else 128
                    val outIdx = oy * gridW + ox
                    luma[outIdx] = yVal
                    sumY += yVal

                    if (oy < gridH * 0.45f) {
                        upperCount++
                        if (yVal > 224) brightUpperCount++
                    }

                    // Sample RGB bands sparsely (or densely when saving keyframe)
                    val sampleColor = captureKey || (ox % 4 == 0 && oy % 4 == 0)
                    if (sampleColor) {
                        val uvX = (sx shr 1).coerceIn(0, (srcW shr 1) - 1)
                        val uvY = (sy shr 1).coerceIn(0, (srcH shr 1) - 1)
                        val uIdx = uvY * uRowStride + uvX * uPixStride
                        val vIdx = uvY * vRowStride + uvX * vPixStride
                        val uVal = if (uIdx >= 0 && uIdx < uBuf.limit()) (uBuf.get(uIdx).toInt() and 0xFF) - 128 else 0
                        val vVal = if (vIdx >= 0 && vIdx < vBuf.limit()) (vBuf.get(vIdx).toInt() and 0xFF) - 128 else 0

                        val r = (yVal + (1.370705f * vVal)).roundToInt().coerceIn(0, 255)
                        val g = (yVal - (0.337633f * uVal) - (0.698001f * vVal)).roundToInt().coerceIn(0, 255)
                        val b = (yVal + (1.732446f * uVal)).roundToInt().coerceIn(0, 255)

                        if (keyPixels != null) {
                            keyPixels[outIdx] = Color.rgb(r, g, b)
                        }

                        if (ox % 4 == 0 && oy % 4 == 0) {
                            warmSum += (r - b)
                            when {
                                fy < 0.20f -> { ceilR += r; ceilG += g; ceilB += b; ceilN++ }
                                fy < 0.56f -> { wallR += r; wallG += g; wallB += b; wallN++ }
                                fy < 0.80f -> { lowR += r; lowG += g; lowB += b; lowN++ }
                                else -> { floorR += r; floorG += g; floorB += b; floorN++ }
                            }
                        }
                    }
                }
            }

            // Compute Sobel gradients + Laplacian sharpness proxy
            var vertStrong = 0
            var horizStrong = 0
            var lapSum = 0L
            var lapCount = 0
            val totalInner = (gridW - 2) * (gridH - 2)

            for (y in 1 until gridH - 1) {
                val row = y * gridW
                for (x in 1 until gridW - 1) {
                    val i = row + x
                    val tl = luma[i - gridW - 1]
                    val tc = luma[i - gridW]
                    val tr = luma[i - gridW + 1]
                    val ml = luma[i - 1]
                    val mc = luma[i]
                    val mr = luma[i + 1]
                    val bl = luma[i + gridW - 1]
                    val bc = luma[i + gridW]
                    val br = luma[i + gridW + 1]

                    val gx = abs((tr + 2 * mr + br) - (tl + 2 * ml + bl))
                    val gy = abs((bl + 2 * bc + br) - (tl + 2 * tc + tr))
                    val mag = gx + gy
                    gxBuf[i] = gx
                    gyBuf[i] = gy
                    magBuf[i] = mag

                    if (gx > 52 && gx > gy * 1.45f) vertStrong++
                    if (gy > 48 && gy > gx * 1.45f) horizStrong++
                    if ((x + y) % 2 == 0) {
                        val lap = abs(4 * mc - tc - bc - ml - mr)
                        lapSum += lap
                        lapCount++
                    }
                }
            }

            val sharpness = if (lapCount > 0) lapSum.toFloat() / lapCount else 10f
            val brightness = (sumY.toFloat() / (gridW * gridH)) / 255f
            val warmth = if (ceilN + wallN + lowN + floorN > 0) {
                (warmSum.toFloat() / (ceilN + wallN + lowN + floorN) / 90f).coerceIn(-1f, 1f)
            } else 0f
            val hasBrightWindow = upperCount > 0 && (brightUpperCount.toFloat() / upperCount) > 0.14f

            val lines = ArrayList<ScreenLine>(64)

            // 1. Extract contiguous vertical wall/door/corner edge segments
            for (x in 2 until gridW - 2 step 3) {
                var runStart = -1
                var runEnergy = 0
                for (y in 4 until gridH - 4) {
                    val idx = y * gridW + x
                    val strong = gxBuf[idx] > 56 && gxBuf[idx] > gyBuf[idx] * 1.35f
                    if (strong) {
                        if (runStart < 0) { runStart = y; runEnergy = 0 }
                        runEnergy += gxBuf[idx]
                    } else if (runStart >= 0) {
                        val len = y - runStart
                        if (len >= 12) {
                            lines.add(
                                ScreenLine(
                                    x1 = x.toFloat() / gridW,
                                    y1 = runStart.toFloat() / gridH,
                                    x2 = x.toFloat() / gridW,
                                    y2 = y.toFloat() / gridH,
                                    kind = LineKind.WALL_VERTICAL,
                                    strength = (runEnergy / (len * 180f)).coerceIn(0.35f, 1f)
                                )
                            )
                        }
                        runStart = -1
                    }
                }
                if (runStart >= 0 && (gridH - 4 - runStart) >= 12) {
                    val len = gridH - 4 - runStart
                    lines.add(
                        ScreenLine(
                            x1 = x.toFloat() / gridW,
                            y1 = runStart.toFloat() / gridH,
                            x2 = x.toFloat() / gridW,
                            y2 = (gridH - 4).toFloat() / gridH,
                            kind = LineKind.WALL_VERTICAL,
                            strength = (runEnergy / (len * 180f)).coerceIn(0.35f, 1f)
                        )
                    )
                }
            }

            // 2. Extract horizontal baseboard/ceiling/table edge segments
            val rowEnergy = IntArray(gridH)
            for (y in 4 until gridH - 4 step 3) {
                var runStart = -1
                var runEnergy = 0
                var rowTotal = 0
                for (x in 4 until gridW - 4) {
                    val idx = y * gridW + x
                    val gy = gyBuf[idx]
                    rowTotal += gy
                    val strong = gy > 46 && gy > gxBuf[idx] * 1.3f
                    if (strong) {
                        if (runStart < 0) { runStart = x; runEnergy = 0 }
                        runEnergy += gy
                    } else if (runStart >= 0) {
                        val len = x - runStart
                        if (len >= 11) {
                            val ny = y.toFloat() / gridH
                            val kind = when {
                                ny < 0.28f -> LineKind.CEILING_SEAM
                                ny > 0.62f -> LineKind.FLOOR_SEAM
                                else -> LineKind.ITEM_EDGE
                            }
                            lines.add(
                                ScreenLine(
                                    x1 = runStart.toFloat() / gridW,
                                    y1 = ny,
                                    x2 = x.toFloat() / gridW,
                                    y2 = ny,
                                    kind = kind,
                                    strength = (runEnergy / (len * 165f)).coerceIn(0.32f, 1f)
                                )
                            )
                        }
                        runStart = -1
                    }
                }
                rowEnergy[y] = rowTotal / (gridW - 8).coerceAtLeast(1)
            }

            // Sort & cap lines so rendering stays buttery-smooth on Galaxy A17
            val topLines = if (lines.size > 48) {
                lines.sortedByDescending { it.strength }.take(48)
            } else {
                lines
            }

            // 3. Estimate horizon row and floor-wall seam distance
            val pitchDeg = getPitchDeg()
            val vFovDeg = getVerticalFovDeg().coerceIn(45f, 80f)
            val camH = getCameraHeightM().takeIf { it > 0.5f } ?: DEFAULT_CAMERA_HEIGHT
            val horizonY = (0.5f + tan(Math.toRadians(pitchDeg.toDouble())).toFloat() /
                (2f * tan(Math.toRadians(vFovDeg * 0.5)).toFloat())).coerceIn(0.05f, 0.90f)

            var bestFloorRowY = (horizonY + 0.28f).coerceIn(0.55f, 0.90f)
            var bestScore = 0f
            val startSearch = ((horizonY + 0.08f) * gridH).toInt().coerceIn(10, gridH - 12)
            val endSearch = (gridH * 0.92f).toInt().coerceIn(startSearch + 1, gridH - 4)
            for (y in startSearch until endSearch step 3) {
                // Prefer strong horizontal baseboard edges in lower frame
                val score = rowEnergy[y] * (0.7f + 0.3f * (y.toFloat() / gridH))
                if (score > bestScore && rowEnergy[y] > 24) {
                    bestScore = score
                    bestFloorRowY = y.toFloat() / gridH
                }
            }

            val angleBelowCenter = (bestFloorRowY - 0.5f) * vFovDeg
            val depressionDeg = (angleBelowCenter - pitchDeg).coerceIn(12f, 70f)
            val estDistM = (camH / tan(Math.toRadians(depressionDeg.toDouble())).toFloat()).coerceIn(1.2f, 6.8f)

            // 4. Detect furniture/item bounding contours in mid/lower band via coarse edge density pooling
            val cellW = 12
            val cellH = 12
            val cols = gridW / cellW
            val rows = gridH / cellH
            val dense = Array(rows) { BooleanArray(cols) }
            val cellStrength = Array(rows) { FloatArray(cols) }

            for (cy in 0 until rows) {
                val fy = (cy + 0.5f) / rows
                if (fy < 0.34f || fy > 0.90f) continue
                for (cx in 0 until cols) {
                    var sum = 0
                    val y0 = cy * cellH
                    val x0 = cx * cellW
                    for (y in y0 until min(y0 + cellH, gridH)) {
                        for (x in x0 until min(x0 + cellW, gridW)) {
                            if (magBuf[y * gridW + x] > 76) sum++
                        }
                    }
                    val density = sum.toFloat() / (cellW * cellH)
                    if (density > 0.24f) {
                        dense[cy][cx] = true
                        cellStrength[cy][cx] = density
                    }
                }
            }

            val visited = Array(rows) { BooleanArray(cols) }
            val items = mutableListOf<ScreenItemBox>()
            val queue = ArrayDeque<Pair<Int, Int>>()

            for (cy in 0 until rows) {
                for (cx in 0 until cols) {
                    if (!dense[cy][cx] || visited[cy][cx]) continue
                    var minX = cx; var maxX = cx; var minY = cy; var maxY = cy
                    var count = 0
                    var strSum = 0f
                    queue.add(Pair(cx, cy))
                    visited[cy][cx] = true
                    while (queue.isNotEmpty()) {
                        val (qx, qy) = queue.removeFirst()
                        count++
                        strSum += cellStrength[qy][qx]
                        minX = min(minX, qx); maxX = max(maxX, qx)
                        minY = min(minY, qy); maxY = max(maxY, qy)
                        for (ny in max(0, qy - 1)..min(rows - 1, qy + 1)) {
                            for (nx in max(0, qx - 1)..min(cols - 1, qx + 1)) {
                                if (dense[ny][nx] && !visited[ny][nx]) {
                                    visited[ny][nx] = true
                                    queue.add(Pair(nx, ny))
                                }
                            }
                        }
                    }
                    val spanW = (maxX - minX + 1).toFloat() / cols
                    val spanH = (maxY - minY + 1).toFloat() / rows
                    if (count >= 2 && spanW in 0.14f..0.68f && spanH in 0.12f..0.54f) {
                        items.add(
                            ScreenItemBox(
                                left = minX.toFloat() / cols,
                                top = minY.toFloat() / rows,
                                right = (maxX + 1).toFloat() / cols,
                                bottom = (maxY + 1).toFloat() / rows,
                                strength = (strSum / count * 2.2f).coerceIn(0.4f, 1f)
                            )
                        )
                    }
                }
            }

            val topItems = items.sortedByDescending { it.strength }.take(5)

            var jpegBytes: ByteArray? = null
            if (keyPixels != null) {
                val bmp = Bitmap.createBitmap(keyPixels, gridW, gridH, Bitmap.Config.ARGB_8888)
                val bos = ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.JPEG, 68, bos)
                bmp.recycle()
                jpegBytes = bos.toByteArray()
            }

            val frame = LiveVisionFrame(
                lines = topLines,
                items = topItems,
                estimatedWallDistanceM = estDistM,
                floorEdgeY = bestFloorRowY,
                verticalEdgeDensity = (vertStrong.toFloat() / totalInner.coerceAtLeast(1) * 4f).coerceIn(0f, 1f),
                horizontalEdgeDensity = (horizStrong.toFloat() / totalInner.coerceAtLeast(1) * 4f).coerceIn(0f, 1f),
                sharpness = sharpness,
                brightness = brightness,
                warmth = warmth,
                hasBrightWindow = hasBrightWindow,
                wallColor = avgRgb(wallR, wallG, wallB, wallN, 0xFF607D8B.toInt()),
                lowerWallColor = avgRgb(lowR, lowG, lowB, lowN, 0xFF455A64.toInt()),
                floorColor = avgRgb(floorR, floorG, floorB, floorN, 0xFF6D4C41.toInt()),
                ceilingColor = avgRgb(ceilR, ceilG, ceilB, ceilN, 0xFFCFD8DC.toInt()),
                frameWidth = gridW,
                frameHeight = gridH
            )
            onResult(frame, jpegBytes)
        } finally {
            imageProxy.close()
        }
    }

    private fun avgRgb(r: Long, g: Long, b: Long, n: Int, fallback: Int): Int {
        if (n <= 0) return fallback
        return Color.rgb((r / n).toInt().coerceIn(0, 255), (g / n).toInt().coerceIn(0, 255), (b / n).toInt().coerceIn(0, 255))
    }
}
