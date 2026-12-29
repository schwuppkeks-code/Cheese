package com.cheese.roomtrace.data

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Generates a realistic dummy bedroom scan so users can immediately test the 3D dollhouse,
 * tap-for-AI room naming, tiny first-person walk, red exit gate, and AI Minecraft prediction.
 */
object DemoRoomFactory {

    fun buildDemoSession(): RoomScanSession {
        val session = RoomScanSession()
        val halfW = 2.6f
        val halfD = 3.1f

        for (i in 0 until NUM_SECTORS) {
            val azRad = Math.toRadians((i * SECTOR_DEGREES + SECTOR_DEGREES * 0.5f).toDouble())
            val dx = sin(azRad).toFloat()
            val dz = -cos(azRad).toFloat()
            val tx = if (abs(dx) > 1e-4f) halfW / abs(dx) else 99f
            val tz = if (abs(dz) > 1e-4f) halfD / abs(dz) else 99f
            val dist = min(tx, tz)

            // Leave one intentional blind corner (sectors 21..25) to showcase AI Minecraft prediction!
            val isBlindCorner = i in 21..25
            val s = session.sectors[i]
            s.addDistanceSample(if (isBlindCorner) dist * 0.86f else dist)
            s.wallCoverage = if (isBlindCorner) 0.14f else 0.96f
            s.floorCoverage = if (isBlindCorner) 0.10f else 0.92f
            s.ceilingCoverage = if (isBlindCorner) 0.08f else 0.85f
            s.wallColor = when {
                i in 6..12 -> 0xFFB0BEC5.toInt() // soft daylight-lit wall
                else -> 0xFF8E9AAF.toInt()
            }
            s.lowerWallColor = 0xFF5D6D7E.toInt()
            s.floorColor = 0xFF795548.toInt() // warm wood floor
            s.ceilingColor = 0xFFDCE4EA.toInt()
            s.verticalEdgeDensity = if (i in 15..20) 0.68f else 0.42f
            s.horizontalEdgeDensity = if (i in 28..35 || i in 0..5) 0.62f else 0.38f
            s.brightness = if (i in 7..11) 0.72f else 0.48f
            s.warmth = 0.24f
            s.clutterScore = 0.55f
            s.hasWindow = i in 8..10
        }

        // Red exit line across the doorway on the East/Front-Right wall
        session.addExit(startX = -0.6f, startZ = halfD, endX = 0.65f, endZ = halfD)

        return session
    }

    fun demoScannedItems(): List<RoomItem> = listOf(
        RoomItem(
            id = 1,
            x = -0.95f,
            z = -1.65f,
            width = 1.95f,
            depth = 2.05f,
            height = 0.58f,
            rotationDeg = 0f,
            color = 0xFF5C6BC0.toInt(),
            label = "Bed Frame",
            confidence = 0.94f,
            isPredicted = false
        ),
        RoomItem(
            id = 2,
            x = 1.85f,
            z = -1.1f,
            width = 0.75f,
            depth = 1.45f,
            height = 0.78f,
            rotationDeg = 0f,
            color = 0xFF8D6E63.toInt(),
            label = "Desk",
            confidence = 0.89f,
            isPredicted = false
        ),
        RoomItem(
            id = 3,
            x = 1.2f,
            z = -1.1f,
            width = 0.52f,
            depth = 0.52f,
            height = 0.92f,
            rotationDeg = 18f,
            color = 0xFF455A64.toInt(),
            label = "Chair",
            confidence = 0.82f,
            isPredicted = false
        ),
        RoomItem(
            id = 4,
            x = -2.05f,
            z = 0.95f,
            width = 0.55f,
            depth = 1.25f,
            height = 1.42f,
            rotationDeg = 0f,
            color = 0xFF6D4C41.toInt(),
            label = "Dresser",
            confidence = 0.85f,
            isPredicted = false
        )
    )
}
