package com.cheese.roomtrace.ui

import android.content.Context
import android.graphics.Color
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import com.cheese.roomtrace.data.NUM_SECTORS
import com.cheese.roomtrace.data.RoomItem
import com.cheese.roomtrace.data.RoomSnapshot
import com.cheese.roomtrace.data.pointInPolygon
import com.cheese.roomtrace.data.shiftColorBrightness
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

enum class GuardianStyle {
    HYBRID,      // Textured/colored room + glowing blue VR safety wireframe
    WIREFRAME,   // Pure futuristic dark void + glowing VR Guardian lines
    SOLID        // Clean colored room & furniture with red exit bars
}

/**
 * Interactive OpenGL ES 2.0 3D room renderer supporting:
 * - Dollhouse Orbit mode (tap the room to trigger AI room naming scan wave!)
 * - First-Person Miniature Walk mode (shrink down to 0.12x Ant Size, jump onto blocks!)
 * - Minecraft-style AI predicted voxel blocks for unseen/occluded room zones
 * - Electric blue VR Guardian floor safety grid & glowing red exit barrier walls
 */
class RoomGlSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : GLSurfaceView(context, attrs) {

    private val renderer = RoomRenderer()

    var onRoomTapped: (() -> Unit)? = null
    var onPlayerMoved: ((x: Float, z: Float, yawDeg: Float, nearExit: Boolean) -> Unit)? = null

    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var downTouchX = 0f
    private var downTouchY = 0f
    private var movedDistance = 0f
    private var activeLookPointer = MotionEvent.INVALID_POINTER_ID

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (!renderer.firstPersonMode) {
                    renderer.orbitDistance = (renderer.orbitDistance / detector.scaleFactor).coerceIn(3.2f, 13.5f)
                }
                return true
            }
        }
    )

    init {
        setEGLContextClientVersion(2)
        setRenderer(renderer)
        renderMode = RENDERMODE_CONTINUOUSLY
    }

    fun setRoomSnapshot(snapshot: RoomSnapshot) {
        queueEvent { renderer.setSnapshot(snapshot) }
    }

    fun setFirstPersonMode(enabled: Boolean) {
        queueEvent {
            renderer.firstPersonMode = enabled
            if (enabled) {
                // Spawn slightly back from center facing forward into room
                renderer.fpX = 0f
                renderer.fpZ = 0.65f
                renderer.fpY = 0f
                renderer.fpVelY = 0f
                renderer.fpPitch = -4f
            }
        }
    }

    fun setPlayerScale(scale: Float) {
        queueEvent { renderer.targetPlayerScale = scale.coerceIn(0.10f, 1.0f) }
    }

    fun setShowPredicted(show: Boolean) {
        queueEvent { renderer.showPredicted = show }
    }

    fun setGuardianStyle(style: GuardianStyle) {
        queueEvent { renderer.guardianStyle = style }
    }

    fun setMoveInput(strafe: Float, forward: Float) {
        renderer.moveStrafe = strafe
        renderer.moveForward = forward
    }

    fun jump() {
        queueEvent { renderer.triggerJump() }
    }

    fun triggerAiScanWave() {
        queueEvent { renderer.scanWaveRadius = 0.05f }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        if (scaleDetector.isInProgress) {
            movedDistance = 999f
            return true
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activeLookPointer = event.getPointerId(0)
                lastTouchX = event.x
                lastTouchY = event.y
                downTouchX = event.x
                downTouchY = event.y
                movedDistance = 0f
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val idx = event.findPointerIndex(activeLookPointer)
                if (idx >= 0) {
                    val x = event.getX(idx)
                    val y = event.getY(idx)
                    val dx = x - lastTouchX
                    val dy = y - lastTouchY
                    lastTouchX = x
                    lastTouchY = y
                    movedDistance += hypot(dx, dy)

                    if (renderer.firstPersonMode) {
                        renderer.fpYaw += dx * 0.22f
                        renderer.fpPitch = (renderer.fpPitch - dy * 0.18f).coerceIn(-78f, 78f)
                    } else {
                        renderer.orbitYaw += dx * 0.36f
                        renderer.orbitPitch = (renderer.orbitPitch + dy * 0.26f).coerceIn(14f, 82f)
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (movedDistance < 26f && hypot(event.x - downTouchX, event.y - downTouchY) < 26f) {
                    triggerAiScanWave()
                    post { onRoomTapped?.invoke() }
                }
                activeLookPointer = MotionEvent.INVALID_POINTER_ID
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                activeLookPointer = MotionEvent.INVALID_POINTER_ID
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private inner class RoomRenderer : Renderer {

        private var program = 0
        private var posHandle = 0
        private var colorHandle = 0
        private var mvpHandle = 0

        private val projMatrix = FloatArray(16)
        private val viewMatrix = FloatArray(16)
        private val mvpMatrix = FloatArray(16)

        private var snapshot: RoomSnapshot? = null
        private var roomPoly: List<Pair<Float, Float>> = emptyList()

        // Pre-built GPU buffers (x,y,z, r,g,b,a per vertex)
        private var solidRoomTris: FloatBuffer? = null
        private var solidRoomVertCount = 0
        private var ceilingTris: FloatBuffer? = null
        private var ceilingVertCount = 0
        private var scannedItemsTris: FloatBuffer? = null
        private var scannedItemsVertCount = 0
        private var predictedTris: FloatBuffer? = null
        private var predictedVertCount = 0
        private var predictedWireLines: FloatBuffer? = null
        private var predictedWireVertCount = 0
        private var guardianLines: FloatBuffer? = null
        private var guardianVertCount = 0
        private var itemWireLines: FloatBuffer? = null
        private var itemWireVertCount = 0
        private var exitTris: FloatBuffer? = null
        private var exitVertCount = 0
        private var exitLines: FloatBuffer? = null
        private var exitLineVertCount = 0
        private var waveLineBuf: FloatBuffer? = null

        @Volatile var firstPersonMode = false
        @Volatile var targetPlayerScale = 0.25f
        private var currentPlayerScale = 0.25f
        @Volatile var showPredicted = true
        @Volatile var guardianStyle = GuardianStyle.HYBRID

        @Volatile var orbitYaw = 32f
        @Volatile var orbitPitch = 42f
        @Volatile var orbitDistance = 7.4f

        @Volatile var fpX = 0f
        @Volatile var fpY = 0f
        @Volatile var fpZ = 0.6f
        @Volatile var fpYaw = 0f
        @Volatile var fpPitch = -4f
        var fpVelY = 0f
        @Volatile var moveStrafe = 0f
        @Volatile var moveForward = 0f
        @Volatile var scanWaveRadius = -1f

        private var lastTimeNs = System.nanoTime()
        private var bobPhase = 0f
        private var reportAccum = 0f

        private val vertexShaderCode = """
            uniform mat4 uMVP;
            attribute vec3 aPos;
            attribute vec4 aColor;
            varying vec4 vColor;
            void main() {
                gl_Position = uMVP * vec4(aPos, 1.0);
                vColor = aColor;
            }
        """.trimIndent()

        private val fragmentShaderCode = """
            precision mediump float;
            varying vec4 vColor;
            void main() {
                gl_FragColor = vColor;
            }
        """.trimIndent()

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            GLES20.glClearColor(0.03f, 0.05f, 0.09f, 1f)
            GLES20.glEnable(GLES20.GL_DEPTH_TEST)
            GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)

            val vs = compileShader(GLES20.GL_VERTEX_SHADER, vertexShaderCode)
            val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentShaderCode)
            program = GLES20.glCreateProgram().also {
                GLES20.glAttachShader(it, vs)
                GLES20.glAttachShader(it, fs)
                GLES20.glLinkProgram(it)
            }
            posHandle = GLES20.glGetAttribLocation(program, "aPos")
            colorHandle = GLES20.glGetAttribLocation(program, "aColor")
            mvpHandle = GLES20.glGetUniformLocation(program, "uMVP")

            snapshot?.let { rebuildBuffers(it) }
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            GLES20.glViewport(0, 0, width, height)
            val ratio = width.toFloat() / height.coerceAtLeast(1)
            Matrix.perspectiveM(projMatrix, 0, 62f, ratio, 0.06f, 45f)
        }

        fun setSnapshot(snap: RoomSnapshot) {
            snapshot = snap
            roomPoly = snap.sectors.map { it.wallPoint() }
            if (program != 0) rebuildBuffers(snap)
        }

        fun triggerJump() {
            if (firstPersonMode && fpY <= getFloorHeightAt(fpX, fpZ) + 0.04f) {
                fpVelY = 2.6f * (0.45f + 0.55f * currentPlayerScale)
            }
        }

        override fun onDrawFrame(gl: GL10?) {
            val now = System.nanoTime()
            val dt = ((now - lastTimeNs) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
            lastTimeNs = now

            if (!firstPersonMode) {
                orbitYaw += dt * 4.5f * (if (abs(moveForward) < 0.01f) 1f else 0f)
            }

            currentPlayerScale += (targetPlayerScale - currentPlayerScale) * (dt * 7f).coerceAtMost(1f)
            var nearExit = false

            if (firstPersonMode) {
                nearExit = stepFirstPersonPhysics(dt)
                val eyeHeight = (1.60f * currentPlayerScale).coerceAtLeast(0.16f)
                val moving = hypot(moveStrafe, moveForward) > 0.1f
                if (moving) bobPhase += dt * (8f + (1f - currentPlayerScale) * 5f)
                val bob = if (moving) sin(bobPhase) * 0.025f * currentPlayerScale else 0f
                val camY = fpY + eyeHeight + bob

                val yawRad = Math.toRadians(fpYaw.toDouble())
                val pitchRad = Math.toRadians(fpPitch.toDouble())
                val dirX = (sin(yawRad) * cos(pitchRad)).toFloat()
                val dirY = sin(pitchRad).toFloat()
                val dirZ = (-cos(yawRad) * cos(pitchRad)).toFloat()
                Matrix.setLookAtM(
                    viewMatrix, 0,
                    fpX, camY, fpZ,
                    fpX + dirX, camY + dirY, fpZ + dirZ,
                    0f, 1f, 0f
                )
            } else {
                val yawRad = Math.toRadians(orbitYaw.toDouble())
                val pitchRad = Math.toRadians(orbitPitch.toDouble())
                val ex = (sin(yawRad) * cos(pitchRad) * orbitDistance).toFloat()
                val ey = (sin(pitchRad) * orbitDistance + 0.9f).toFloat()
                val ez = (cos(yawRad) * cos(pitchRad) * orbitDistance).toFloat()
                Matrix.setLookAtM(viewMatrix, 0, ex, ey, ez, 0f, 0.95f, 0f, 0f, 1f, 0f)
            }

            reportAccum += dt
            if (reportAccum >= 0.05f) {
                reportAccum = 0f
                val snapX = fpX; val snapZ = fpZ; val snapYaw = fpYaw; val snapExit = nearExit
                post { onPlayerMoved?.invoke(snapX, snapZ, snapYaw, snapExit) }
            }

            Matrix.multiplyMM(mvpMatrix, 0, projMatrix, 0, viewMatrix, 0)

            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
            GLES20.glUseProgram(program)
            GLES20.glUniformMatrix4fv(mvpHandle, 1, false, mvpMatrix, 0)

            val drawSolid = guardianStyle != GuardianStyle.WIREFRAME
            val drawWire = guardianStyle != GuardianStyle.SOLID

            // 1. Solid room shell & floor
            if (drawSolid && solidRoomTris != null) {
                drawArray(GLES20.GL_TRIANGLES, solidRoomTris!!, solidRoomVertCount)
            }
            if (drawSolid && firstPersonMode && ceilingTris != null) {
                drawArray(GLES20.GL_TRIANGLES, ceilingTris!!, ceilingVertCount)
            }

            // 2. Scanned furniture blocks
            if (drawSolid && scannedItemsTris != null) {
                drawArray(GLES20.GL_TRIANGLES, scannedItemsTris!!, scannedItemsVertCount)
            }

            // 3. VR Guardian blue wireframe lines
            if (drawWire && guardianLines != null) {
                GLES20.glLineWidth(2.6f)
                drawArray(GLES20.GL_LINES, guardianLines!!, guardianVertCount)
            }
            if (drawWire && itemWireLines != null) {
                GLES20.glLineWidth(2.8f)
                drawArray(GLES20.GL_LINES, itemWireLines!!, itemWireVertCount)
            }

            // 4. Minecraft-style AI predicted voxels for hidden/unseen room areas
            if (showPredicted) {
                if (predictedTris != null && predictedVertCount > 0) {
                    GLES20.glDepthMask(false)
                    drawArray(GLES20.GL_TRIANGLES, predictedTris!!, predictedVertCount)
                    GLES20.glDepthMask(true)
                }
                if (predictedWireLines != null && predictedWireVertCount > 0) {
                    GLES20.glLineWidth(2.2f)
                    drawArray(GLES20.GL_LINES, predictedWireLines!!, predictedWireVertCount)
                }
            }

            // 5. Glowing RED exit barrier walls
            if (exitTris != null && exitVertCount > 0) {
                GLES20.glDepthMask(false)
                drawArray(GLES20.GL_TRIANGLES, exitTris!!, exitVertCount)
                GLES20.glDepthMask(true)
            }
            if (exitLines != null && exitLineVertCount > 0) {
                GLES20.glLineWidth(5.5f)
                drawArray(GLES20.GL_LINES, exitLines!!, exitLineVertCount)
            }

            // 6. AI Scan radial pulse ring when user taps the room!
            if (scanWaveRadius >= 0f) {
                scanWaveRadius += dt * 4.8f
                if (scanWaveRadius > 6.5f) {
                    scanWaveRadius = -1f
                } else {
                    drawScanWave(scanWaveRadius)
                }
            }
        }

        private fun stepFirstPersonPhysics(dt: Float): Boolean {
            val yawRad = Math.toRadians(fpYaw.toDouble())
            val fwdX = sin(yawRad).toFloat()
            val fwdZ = -cos(yawRad).toFloat()
            val rightX = cos(yawRad).toFloat()
            val rightZ = sin(yawRad).toFloat()

            val speed = (2.15f * (0.35f + 0.65f * currentPlayerScale))
            val vx = (fwdX * moveForward + rightX * moveStrafe) * speed
            val vz = (fwdZ * moveForward + rightZ * moveStrafe) * speed

            val tryX = fpX + vx * dt
            val tryZ = fpZ + vz * dt
            val snap = snapshot

            if (roomPoly.size >= 3 && pointInPolygon(tryX, tryZ, roomPoly)) {
                val floorAtNew = getFloorHeightAt(tryX, tryZ)
                // Allow stepping/landing onto furniture blocks if jumping high enough
                if (fpY >= floorAtNew - 0.14f) {
                    fpX = tryX
                    fpZ = tryZ
                } else if (pointInPolygon(tryX, fpZ, roomPoly) && fpY >= getFloorHeightAt(tryX, fpZ) - 0.14f) {
                    fpX = tryX
                } else if (pointInPolygon(fpX, tryZ, roomPoly) && fpY >= getFloorHeightAt(fpX, tryZ) - 0.14f) {
                    fpZ = tryZ
                }
            } else {
                // Wall slide
                if (roomPoly.size >= 3 && pointInPolygon(tryX, fpZ, roomPoly)) fpX = tryX
                if (roomPoly.size >= 3 && pointInPolygon(fpX, tryZ, roomPoly)) fpZ = tryZ
            }

            // Gravity & landing
            val supportY = getFloorHeightAt(fpX, fpZ)
            fpVelY -= 8.4f * dt
            fpY += fpVelY * dt
            if (fpY <= supportY) {
                fpY = supportY
                fpVelY = 0f
            }

            return snap?.exits?.any {
                pointToSegmentDist(fpX, fpZ, it.startX, it.startZ, it.endX, it.endZ) < 0.72f
            } == true
        }

        private fun getFloorHeightAt(x: Float, z: Float): Float {
            val snap = snapshot ?: return 0f
            var highest = 0f
            val items = if (showPredicted) snap.scannedItems + snap.predictedItems else snap.scannedItems
            for (it in items) {
                val dx = abs(x - it.x)
                val dz = abs(z - it.z)
                val rPad = 0.08f
                if (dx <= it.width * 0.5f + rPad && dz <= it.depth * 0.5f + rPad) {
                    highest = max(highest, it.height)
                }
            }
            return highest
        }

        private fun drawScanWave(radius: Float) {
            val segs = 48
            val floats = FloatArray(segs * 2 * 7)
            val alpha = (1f - radius / 6.5f).coerceIn(0f, 1f)
            var idx = 0
            for (i in 0 until segs) {
                val a1 = (i.toFloat() / segs) * Math.PI * 2.0
                val a2 = ((i + 1).toFloat() / segs) * Math.PI * 2.0
                idx = putVert(floats, idx, (sin(a1) * radius).toFloat(), 0.08f, (-cos(a1) * radius).toFloat(), 0.35f, 0.92f, 1f, alpha)
                idx = putVert(floats, idx, (sin(a2) * radius).toFloat(), 0.08f, (-cos(a2) * radius).toFloat(), 0.72f, 0.52f, 1f, alpha)
            }
            val buf = toBuffer(floats)
            waveLineBuf = buf
            GLES20.glLineWidth(6f)
            drawArray(GLES20.GL_LINES, buf, segs * 2)
        }

        private fun rebuildBuffers(snap: RoomSnapshot) {
            val solidVerts = mutableListOf<Float>()
            val ceilVerts = mutableListOf<Float>()
            val wireVerts = mutableListOf<Float>()
            val itemSolidVerts = mutableListOf<Float>()
            val itemWireVerts = mutableListOf<Float>()
            val predSolidVerts = mutableListOf<Float>()
            val predWireVerts = mutableListOf<Float>()
            val exitSolidVerts = mutableListOf<Float>()
            val exitLineVerts = mutableListOf<Float>()

            val ch = snap.ceilingHeight
            val sectors = snap.sectors

            // Floor polygon fan + walls per sector
            for (i in 0 until NUM_SECTORS) {
                val s1 = sectors[i]
                val s2 = sectors[(i + 1) % NUM_SECTORS]
                val (x1, z1) = s1.wallPoint()
                val (x2, z2) = s2.wallPoint()

                val fc = s1.floorColor
                val fr = Color.red(fc) / 255f * 0.78f
                val fg = Color.green(fc) / 255f * 0.78f
                val fb = Color.blue(fc) / 255f * 0.78f
                // Subtle checkerboard contrast per slice
                val fMod = if (i % 2 == 0) 0.92f else 1.05f
                addTri(solidVerts, 0f, 0f, 0f, x1, 0f, z1, x2, 0f, z2, fr * fMod, fg * fMod, fb * fMod, 1f)

                // Ceiling fan (only drawn in First-Person mode so Dollhouse stays open)
                val cc = s1.ceilingColor
                val cr = Color.red(cc) / 255f * 0.75f
                val cg = Color.green(cc) / 255f * 0.75f
                val cb = Color.blue(cc) / 255f * 0.75f
                addTri(ceilVerts, 0f, ch, 0f, x2, ch, z2, x1, ch, z1, cr, cg, cb, 0.96f)

                // Wall quad split into lower baseboard + upper wall
                val wallTint = if (s1.isPredicted) shiftColorBrightness(s1.wallColor, 0.72f) else s1.wallColor
                val alpha = if (s1.isPredicted) 0.42f else 0.92f
                val wr = Color.red(wallTint) / 255f
                val wg = Color.green(wallTint) / 255f
                val wb = Color.blue(wallTint) / 255f
                // Light modulation by angle for crisp depth perception
                val shade = (0.72f + 0.28f * sin(Math.toRadians(s1.azimuthDeg.toDouble()).toFloat() * 2f + 0.6f)).coerceIn(0.65f, 1.0f)

                val baseH = 0.68f
                val lc = s1.lowerWallColor
                val lr = Color.red(lc) / 255f * shade * 0.85f
                val lg = Color.green(lc) / 255f * shade * 0.85f
                val lb = Color.blue(lc) / 255f * shade * 0.85f
                addQuad(solidVerts, x1, 0f, z1, x2, 0f, z2, x2, baseH, z2, x1, baseH, z1, lr, lg, lb, alpha)
                addQuad(solidVerts, x1, baseH, z1, x2, baseH, z2, x2, ch, z2, x1, ch, z1, wr * shade, wg * shade, wb * shade, alpha)

                // Bright window glow panel if detected
                if (s1.hasWindow) {
                    addQuad(
                        solidVerts,
                        x1 * 0.985f, 1.05f, z1 * 0.985f,
                        x2 * 0.985f, 1.05f, z2 * 0.985f,
                        x2 * 0.985f, 2.10f, z2 * 0.985f,
                        x1 * 0.985f, 2.10f, z1 * 0.985f,
                        0.72f, 0.90f, 1.0f, 0.78f
                    )
                }

                // VR Guardian glowing blue wireframe perimeter & wall ribs
                val lineR = if (s1.hasExit) 1f else if (s1.isPredicted) 0.68f else 0f
                val lineG = if (s1.hasExit) 0.18f else if (s1.isPredicted) 0.50f else 0.88f
                val lineB = if (s1.hasExit) 0.34f else 1f
                // Floor curb
                addLine(wireVerts, x1, 0.015f, z1, x2, 0.015f, z2, lineR, lineG, lineB, 0.95f)
                // Waist safety ring
                addLine(wireVerts, x1, 1.0f, z1, x2, 1.0f, z2, lineR, lineG, lineB, 0.32f)
                // Ceiling border
                addLine(wireVerts, x1, ch, z1, x2, ch, z2, lineR, lineG, lineB, 0.68f)
                // Vertical ribs
                if (i % 2 == 0 || s1.isPredicted) {
                    addLine(wireVerts, x1, 0f, z1, x1, ch, z1, lineR, lineG, lineB, if (s1.isPredicted) 0.55f else 0.30f)
                }
            }

            // VR Guardian floor safety grid (0.5m cells clipped to polygon)
            var gx = -5.5f
            while (gx <= 5.5f) {
                var gz = -5.5f
                while (gz <= 5.5f) {
                    if (pointInPolygon(gx, gz, roomPoly) && pointInPolygon(gx + 0.5f, gz, roomPoly)) {
                        addLine(wireVerts, gx, 0.01f, gz, gx + 0.5f, 0.01f, gz, 0f, 0.72f, 1f, 0.28f)
                    }
                    if (pointInPolygon(gx, gz, roomPoly) && pointInPolygon(gx, gz + 0.5f, roomPoly)) {
                        addLine(wireVerts, gx, 0.01f, gz, gx, 0.01f, gz + 0.5f, 0f, 0.72f, 1f, 0.28f)
                    }
                    gz += 0.5f
                }
                gx += 0.5f
            }

            // Scanned furniture blocks + electric blue wireframe outlines
            for (item in snap.scannedItems) {
                appendBox(itemSolidVerts, itemWireVerts, item.x, item.height * 0.5f, item.z, item.width, item.height, item.depth, item.color, 0.90f, 0f, 0.90f, 1f, 0.95f)
            }

            // Minecraft-style AI predicted voxel cubes
            for (v in snap.predictedVoxels) {
                appendBox(predSolidVerts, predWireVerts, v.x, v.y, v.z, v.sizeX, v.sizeY, v.sizeZ, v.color, 0.42f, 0.72f, 0.54f, 1f, 0.85f)
            }

            // Glowing RED exit barrier doorway walls
            for (ex in snap.exits) {
                val h = ex.heightMeters
                addQuad(exitSolidVerts, ex.startX, 0f, ex.startZ, ex.endX, 0f, ex.endZ, ex.endX, h, ex.endZ, ex.startX, h, ex.startZ, 1f, 0.14f, 0.30f, 0.44f)
                // Posts + top/bottom + diagonal hazard bars
                addLine(exitLineVerts, ex.startX, 0f, ex.startZ, ex.startX, h, ex.startZ, 1f, 0.18f, 0.34f, 1f)
                addLine(exitLineVerts, ex.endX, 0f, ex.endZ, ex.endX, h, ex.endZ, 1f, 0.18f, 0.34f, 1f)
                addLine(exitLineVerts, ex.startX, 0.03f, ex.startZ, ex.endX, 0.03f, ex.endZ, 1f, 0.18f, 0.34f, 1f)
                addLine(exitLineVerts, ex.startX, h, ex.startZ, ex.endX, h, ex.endZ, 1f, 0.18f, 0.34f, 1f)
                for (k in 1..4) {
                    val y = h * (k / 5f)
                    addLine(exitLineVerts, ex.startX, y, ex.startZ, ex.endX, y, ex.endZ, 1f, 0.35f, 0.45f, 0.88f)
                }
                addLine(exitLineVerts, ex.startX, 0f, ex.startZ, ex.endX, h, ex.endZ, 1f, 0.25f, 0.38f, 0.65f)
                addLine(exitLineVerts, ex.endX, 0f, ex.endZ, ex.startX, h, ex.startZ, 1f, 0.25f, 0.38f, 0.65f)
            }

            solidRoomTris = toBuffer(solidVerts); solidRoomVertCount = solidVerts.size / 7
            ceilingTris = toBuffer(ceilVerts); ceilingVertCount = ceilVerts.size / 7
            guardianLines = toBuffer(wireVerts); guardianVertCount = wireVerts.size / 7
            scannedItemsTris = toBuffer(itemSolidVerts); scannedItemsVertCount = itemSolidVerts.size / 7
            itemWireLines = toBuffer(itemWireVerts); itemWireVertCount = itemWireVerts.size / 7
            predictedTris = toBuffer(predSolidVerts); predictedVertCount = predSolidVerts.size / 7
            predictedWireLines = toBuffer(predWireVerts); predictedWireVertCount = predWireVerts.size / 7
            exitTris = toBuffer(exitSolidVerts); exitVertCount = exitSolidVerts.size / 7
            exitLines = toBuffer(exitLineVerts); exitLineVertCount = exitLineVerts.size / 7
        }

        private fun appendBox(
            triOut: MutableList<Float>,
            lineOut: MutableList<Float>,
            cx: Float, cy: Float, cz: Float,
            w: Float, h: Float, d: Float,
            color: Int, alpha: Float,
            lr: Float, lg: Float, lb: Float, la: Float
        ) {
            val hx = w * 0.5f; val hy = h * 0.5f; val hz = d * 0.5f
            val r = Color.red(color) / 255f
            val g = Color.green(color) / 255f
            val b = Color.blue(color) / 255f

            val x0 = cx - hx; val x1 = cx + hx
            val y0 = cy - hy; val y1 = cy + hy
            val z0 = cz - hz; val z1 = cz + hz

            // 6 faces with subtle directional shading so Minecraft cubes read crisply
            addQuad(triOut, x0, y0, z1, x1, y0, z1, x1, y1, z1, x0, y1, z1, r * 0.92f, g * 0.92f, b * 0.92f, alpha)
            addQuad(triOut, x1, y0, z0, x0, y0, z0, x0, y1, z0, x1, y1, z0, r * 0.72f, g * 0.72f, b * 0.72f, alpha)
            addQuad(triOut, x0, y0, z0, x0, y0, z1, x0, y1, z1, x0, y1, z0, r * 0.80f, g * 0.80f, b * 0.80f, alpha)
            addQuad(triOut, x1, y0, z1, x1, y0, z0, x1, y1, z0, x1, y1, z1, r * 0.86f, g * 0.86f, b * 0.86f, alpha)
            addQuad(triOut, x0, y1, z1, x1, y1, z1, x1, y1, z0, x0, y1, z0, min(1f, r * 1.12f), min(1f, g * 1.12f), min(1f, b * 1.12f), alpha)
            addQuad(triOut, x0, y0, z0, x1, y0, z0, x1, y0, z1, x0, y0, z1, r * 0.62f, g * 0.62f, b * 0.62f, alpha)

            // 12 crisp wireframe edges
            addLine(lineOut, x0, y0, z0, x1, y0, z0, lr, lg, lb, la)
            addLine(lineOut, x1, y0, z0, x1, y0, z1, lr, lg, lb, la)
            addLine(lineOut, x1, y0, z1, x0, y0, z1, lr, lg, lb, la)
            addLine(lineOut, x0, y0, z1, x0, y0, z0, lr, lg, lb, la)

            addLine(lineOut, x0, y1, z0, x1, y1, z0, lr, lg, lb, la)
            addLine(lineOut, x1, y1, z0, x1, y1, z1, lr, lg, lb, la)
            addLine(lineOut, x1, y1, z1, x0, y1, z1, lr, lg, lb, la)
            addLine(lineOut, x0, y1, z1, x0, y1, z0, lr, lg, lb, la)

            addLine(lineOut, x0, y0, z0, x0, y1, z0, lr, lg, lb, la)
            addLine(lineOut, x1, y0, z0, x1, y1, z0, lr, lg, lb, la)
            addLine(lineOut, x1, y0, z1, x1, y1, z1, lr, lg, lb, la)
            addLine(lineOut, x0, y0, z1, x0, y1, z1, lr, lg, lb, la)
        }

        private fun addQuad(
            out: MutableList<Float>,
            x1: Float, y1: Float, z1: Float,
            x2: Float, y2: Float, z2: Float,
            x3: Float, y3: Float, z3: Float,
            x4: Float, y4: Float, z4: Float,
            r: Float, g: Float, b: Float, a: Float
        ) {
            addTri(out, x1, y1, z1, x2, y2, z2, x3, y3, z3, r, g, b, a)
            addTri(out, x1, y1, z1, x3, y3, z3, x4, y4, z4, r, g, b, a)
        }

        private fun addTri(
            out: MutableList<Float>,
            x1: Float, y1: Float, z1: Float,
            x2: Float, y2: Float, z2: Float,
            x3: Float, y3: Float, z3: Float,
            r: Float, g: Float, b: Float, a: Float
        ) {
            out.add(x1); out.add(y1); out.add(z1); out.add(r); out.add(g); out.add(b); out.add(a)
            out.add(x2); out.add(y2); out.add(z2); out.add(r); out.add(g); out.add(b); out.add(a)
            out.add(x3); out.add(y3); out.add(z3); out.add(r); out.add(g); out.add(b); out.add(a)
        }

        private fun addLine(
            out: MutableList<Float>,
            x1: Float, y1: Float, z1: Float,
            x2: Float, y2: Float, z2: Float,
            r: Float, g: Float, b: Float, a: Float
        ) {
            out.add(x1); out.add(y1); out.add(z1); out.add(r); out.add(g); out.add(b); out.add(a)
            out.add(x2); out.add(y2); out.add(z2); out.add(r); out.add(g); out.add(b); out.add(a)
        }

        private fun putVert(arr: FloatArray, start: Int, x: Float, y: Float, z: Float, r: Float, g: Float, b: Float, a: Float): Int {
            arr[start] = x; arr[start + 1] = y; arr[start + 2] = z
            arr[start + 3] = r; arr[start + 4] = g; arr[start + 5] = b; arr[start + 6] = a
            return start + 7
        }

        private fun drawArray(mode: Int, buffer: FloatBuffer, count: Int) {
            if (count <= 0) return
            val stride = 7 * 4
            buffer.position(0)
            GLES20.glEnableVertexAttribArray(posHandle)
            GLES20.glVertexAttribPointer(posHandle, 3, GLES20.GL_FLOAT, false, stride, buffer)
            buffer.position(3)
            GLES20.glEnableVertexAttribArray(colorHandle)
            GLES20.glVertexAttribPointer(colorHandle, 4, GLES20.GL_FLOAT, false, stride, buffer)
            GLES20.glDrawArrays(mode, 0, count)
            GLES20.glDisableVertexAttribArray(posHandle)
            GLES20.glDisableVertexAttribArray(colorHandle)
        }

        private fun toBuffer(list: List<Float>): FloatBuffer {
            val bb = ByteBuffer.allocateDirect(list.size * 4).order(ByteOrder.nativeOrder())
            val fb = bb.asFloatBuffer()
            for (v in list) fb.put(v)
            fb.position(0)
            return fb
        }

        private fun toBuffer(arr: FloatArray): FloatBuffer {
            val bb = ByteBuffer.allocateDirect(arr.size * 4).order(ByteOrder.nativeOrder())
            val fb = bb.asFloatBuffer()
            fb.put(arr)
            fb.position(0)
            return fb
        }

        private fun compileShader(type: Int, code: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, code)
            GLES20.glCompileShader(s)
            return s
        }

        private fun pointToSegmentDist(px: Float, pz: Float, ax: Float, az: Float, bx: Float, bz: Float): Float {
            val abx = bx - ax; val abz = bz - az
            val len2 = (abx * abx + abz * abz).coerceAtLeast(1e-5f)
            val t = (((px - ax) * abx + (pz - az) * abz) / len2).coerceIn(0f, 1f)
            val cx = ax + t * abx; val cz = az + t * abz
            return hypot(px - cx, pz - cz)
        }
    }
}
