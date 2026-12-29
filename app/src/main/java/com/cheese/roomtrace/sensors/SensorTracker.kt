package com.cheese.roomtrace.sensors

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import com.cheese.roomtrace.data.DEFAULT_CAMERA_HEIGHT
import com.cheese.roomtrace.data.Vec3
import com.cheese.roomtrace.data.normalizeAzimuth
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Tracks 3D camera orientation using the best available sensors on the device.
 * Works on Galaxy A17 5G (with gyroscope) AND Galaxy A17 4G (accel + magnetometer fallback).
 */
class SensorTracker(context: Context) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val rotationVectorSensor: Sensor? =
        sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
    private val accelSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val magSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
    private val gyroSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

    private val usingRotationVector: Boolean = rotationVectorSensor != null

    private val gravity = FloatArray(3)
    private val geomagnetic = FloatArray(3)
    private var hasGravity = false
    private var hasMag = false

    private val rawMatrix = FloatArray(9)
    private val smoothMatrix = FloatArray(9).apply {
        this[0] = 1f; this[4] = 1f; this[8] = 1f
    }
    private var matrixInitialized = false
    private val orientationAngles = FloatArray(3)

    private val lock = Any()
    private var currentYawDeg = 0f
    private var currentPitchDeg = 0f
    private var currentRollDeg = 0f
    private var currentAngularSpeedDegPerSec = 0f
    private var lastTimestampNs = 0L
    private var lastYawDeg = 0f
    private var lastPitchDeg = 0f
    private var yawOffsetDeg = 0f
    private var hasSensorUpdate = false

    var horizontalFovDeg: Float = 54f
    var verticalFovDeg: Float = 66f
    var cameraHeightMeters: Float = DEFAULT_CAMERA_HEIGHT

    data class Pose(
        val yawDeg: Float,
        val pitchDeg: Float,
        val rollDeg: Float,
        val angularSpeedDegPerSec: Float,
        /** 3x3 matrix mapping device coords to Android world ENU coords. */
        val deviceToWorld: FloatArray,
        val hasSensor: Boolean,
        val sensorMode: String
    )

    val sensorModeName: String
        get() = when {
            rotationVectorSensor?.type == Sensor.TYPE_ROTATION_VECTOR -> "Fused 9-Axis"
            rotationVectorSensor?.type == Sensor.TYPE_GAME_ROTATION_VECTOR -> "Gyro+Accel"
            accelSensor != null && magSensor != null -> "Accel+Compass"
            else -> "Touch Fallback"
        }

    fun start() {
        val delay = SensorManager.SENSOR_DELAY_GAME
        if (usingRotationVector) {
            sensorManager.registerListener(this, rotationVectorSensor, delay)
        } else {
            accelSensor?.let { sensorManager.registerListener(this, it, delay) }
            magSensor?.let { sensorManager.registerListener(this, it, delay) }
        }
        gyroSensor?.let { sensorManager.registerListener(this, it, delay) }
    }

    fun stop() {
        sensorManager.unregisterListener(this)
    }

    fun recenterYaw() {
        synchronized(lock) {
            yawOffsetDeg = normalizeAzimuth(yawOffsetDeg + currentYawDeg)
        }
    }

    fun getPose(): Pose {
        synchronized(lock) {
            return Pose(
                yawDeg = normalizeAzimuth(currentYawDeg - yawOffsetDeg),
                pitchDeg = currentPitchDeg,
                rollDeg = currentRollDeg,
                angularSpeedDegPerSec = currentAngularSpeedDegPerSec,
                deviceToWorld = smoothMatrix.copyOf(),
                hasSensor = hasSensorUpdate,
                sensorMode = sensorModeName
            )
        }
    }

    /**
     * Converts a normalized screen point (nx, ny) in [0..1] to a unit ray in Room Y-up coordinates.
     * Room coords: +X = East/Right, +Y = Up, -Z = North/Forward.
     */
    fun screenToRoomRay(nx: Float, ny: Float, deviceToWorld: FloatArray): Vec3 {
        val tanH = tan(Math.toRadians(horizontalFovDeg * 0.5)).toFloat()
        val tanV = tan(Math.toRadians(verticalFovDeg * 0.5)).toFloat()
        val dx = (nx - 0.5f) * 2f * tanH
        val dy = (0.5f - ny) * 2f * tanV
        val dz = -1f

        val wx = deviceToWorld[0] * dx + deviceToWorld[1] * dy + deviceToWorld[2] * dz
        val wy = deviceToWorld[3] * dx + deviceToWorld[4] * dy + deviceToWorld[5] * dz
        val wz = deviceToWorld[6] * dx + deviceToWorld[7] * dy + deviceToWorld[8] * dz

        // Apply yawOffsetDeg rotation around world +Z (room +Y)
        val rawRoom = Vec3(wx, wz, -wy).normalized()
        return rotateAroundY(rawRoom, yawOffsetDeg)
    }

    /**
     * Projects a 3D point in Room Y-up coordinates back to normalized screen space (nx, ny).
     * Returns null if point is behind camera plane.
     */
    fun roomPointToScreen(worldPoint: Vec3, deviceToWorld: FloatArray): Pair<Float, Float>? {
        val relX = worldPoint.x
        val relY = worldPoint.y - cameraHeightMeters
        val relZ = worldPoint.z
        val unrot = rotateAroundY(Vec3(relX, relY, relZ), -yawOffsetDeg)

        // Room Y-up -> Android ENU
        val wx = unrot.x
        val wy = -unrot.z
        val wz = unrot.y

        // Transpose(deviceToWorld) * worldVec
        val dx = deviceToWorld[0] * wx + deviceToWorld[3] * wy + deviceToWorld[6] * wz
        val dy = deviceToWorld[1] * wx + deviceToWorld[4] * wy + deviceToWorld[7] * wz
        val dz = deviceToWorld[2] * wx + deviceToWorld[5] * wy + deviceToWorld[8] * wz

        if (dz >= -0.08f) return null
        val tanH = tan(Math.toRadians(horizontalFovDeg * 0.5)).toFloat()
        val tanV = tan(Math.toRadians(verticalFovDeg * 0.5)).toFloat()
        val nx = 0.5f + (dx / -dz) / (2f * tanH)
        val ny = 0.5f - (dy / -dz) / (2f * tanV)
        return Pair(nx, ny)
    }

    /**
     * Raycasts a screen coordinate onto the horizontal floor (y = 0) to place Red Exit lines.
     */
    fun screenToFloorPoint(nx: Float, ny: Float, deviceToWorld: FloatArray, fallbackDistM: Float = 3.0f): Pair<Float, Float> {
        val ray = screenToRoomRay(nx, ny, deviceToWorld)
        val clampedDy = ray.y.coerceAtMost(-0.20f)
        val t = (-cameraHeightMeters / clampedDy).coerceIn(1.2f, fallbackDistM.coerceIn(2.2f, 5.2f))
        return Pair(ray.x * t, ray.z * t)
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_GAME_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(rawMatrix, event.values)
                updateFromRotationMatrix(rawMatrix, event.timestamp)
            }
            Sensor.TYPE_ACCELEROMETER -> {
                val alpha = 0.18f
                if (!hasGravity) {
                    gravity[0] = event.values[0]
                    gravity[1] = event.values[1]
                    gravity[2] = event.values[2]
                    hasGravity = true
                } else {
                    gravity[0] += alpha * (event.values[0] - gravity[0])
                    gravity[1] += alpha * (event.values[1] - gravity[1])
                    gravity[2] += alpha * (event.values[2] - gravity[2])
                }
                if (!usingRotationVector && hasMag) {
                    if (SensorManager.getRotationMatrix(rawMatrix, null, gravity, geomagnetic)) {
                        updateFromRotationMatrix(rawMatrix, event.timestamp)
                    }
                }
            }
            Sensor.TYPE_MAGNETIC_FIELD -> {
                val alpha = 0.14f
                if (!hasMag) {
                    geomagnetic[0] = event.values[0]
                    geomagnetic[1] = event.values[1]
                    geomagnetic[2] = event.values[2]
                    hasMag = true
                } else {
                    geomagnetic[0] += alpha * (event.values[0] - geomagnetic[0])
                    geomagnetic[1] += alpha * (event.values[1] - geomagnetic[1])
                    geomagnetic[2] += alpha * (event.values[2] - geomagnetic[2])
                }
            }
            Sensor.TYPE_GYROSCOPE -> {
                val gx = event.values[0]
                val gy = event.values[1]
                val gz = event.values[2]
                val degPerSec = Math.toDegrees(sqrt((gx * gx + gy * gy + gz * gz).toDouble())).toFloat()
                synchronized(lock) {
                    currentAngularSpeedDegPerSec = currentAngularSpeedDegPerSec * 0.7f + degPerSec * 0.3f
                }
            }
        }
    }

    private fun updateFromRotationMatrix(matrix: FloatArray, timestampNs: Long) {
        synchronized(lock) {
            val alpha = if (matrixInitialized) (if (usingRotationVector) 0.42f else 0.18f) else 1f
            for (i in 0 until 9) {
                smoothMatrix[i] += alpha * (matrix[i] - smoothMatrix[i])
            }
            matrixInitialized = true

            // Compute forward camera direction (-Z device axis) in Android world ENU
            val fwdWx = -smoothMatrix[2]
            val fwdWy = -smoothMatrix[5]
            val fwdWz = -smoothMatrix[8]
            val roomFwd = Vec3(fwdWx, fwdWz, -fwdWy).normalized()

            val yaw = normalizeAzimuth(Math.toDegrees(atan2(roomFwd.x.toDouble(), (-roomFwd.z).toDouble())).toFloat())
            val horizLen = sqrt(roomFwd.x * roomFwd.x + roomFwd.z * roomFwd.z).coerceAtLeast(1e-5f)
            val pitch = Math.toDegrees(atan2(roomFwd.y.toDouble(), horizLen.toDouble())).toFloat()

            // Estimate roll using device +X axis projected against world up
            SensorManager.getOrientation(smoothMatrix, orientationAngles)
            val roll = Math.toDegrees(orientationAngles[2].toDouble()).toFloat()

            if (gyroSensor == null && lastTimestampNs > 0L) {
                val dt = (timestampNs - lastTimestampNs) / 1_000_000_000f
                if (dt in 0.004f..0.5f) {
                    var dy = abs(yaw - lastYawDeg)
                    if (dy > 180f) dy = 360f - dy
                    val dp = abs(pitch - lastPitchDeg)
                    val speed = sqrt(dy * dy + dp * dp) / dt
                    currentAngularSpeedDegPerSec = currentAngularSpeedDegPerSec * 0.75f + speed * 0.25f
                }
            }

            currentYawDeg = yaw
            currentPitchDeg = pitch
            currentRollDeg = roll
            lastYawDeg = yaw
            lastPitchDeg = pitch
            lastTimestampNs = timestampNs
            hasSensorUpdate = true
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun rotateAroundY(v: Vec3, degrees: Float): Vec3 {
        val rad = Math.toRadians(degrees.toDouble())
        val c = kotlin.math.cos(rad).toFloat()
        val s = kotlin.math.sin(rad).toFloat()
        return Vec3(
            x = v.x * c + v.z * s,
            y = v.y,
            z = -v.x * s + v.z * c
        )
    }
}
