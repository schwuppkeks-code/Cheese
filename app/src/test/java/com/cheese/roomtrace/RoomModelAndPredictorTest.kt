package com.cheese.roomtrace

import com.cheese.roomtrace.ai.RoomAiClassifier
import com.cheese.roomtrace.ai.RoomPredictor
import com.cheese.roomtrace.data.DemoRoomFactory
import com.cheese.roomtrace.data.LineKind
import com.cheese.roomtrace.data.LiveVisionFrame
import com.cheese.roomtrace.data.NUM_SECTORS
import com.cheese.roomtrace.data.RoomScanSession
import com.cheese.roomtrace.data.ScreenItemBox
import com.cheese.roomtrace.data.ScreenLine
import com.cheese.roomtrace.data.VoxelKind
import com.cheese.roomtrace.data.pointInPolygon
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomModelAndPredictorTest {

    @Test
    fun exitMarkingAndUndoUpdateSectorFlags() {
        val session = RoomScanSession()
        session.addExit(-0.7f, 2.8f, 0.7f, 2.8f)
        assertEquals(1, session.exits.size)
        assertTrue(session.sectors.any { it.hasExit })

        val undone = session.undoExit()
        assertTrue(undone)
        assertEquals(0, session.exits.size)
        assertTrue(session.sectors.none { it.hasExit })
    }

    @Test
    fun full360ScanReachesHighCoverage() {
        val session = RoomScanSession()
        val dummyVision = LiveVisionFrame(
            lines = listOf(ScreenLine(0.2f, 0.1f, 0.2f, 0.8f, LineKind.WALL_VERTICAL, 0.9f)),
            items = listOf(ScreenItemBox(0.3f, 0.5f, 0.6f, 0.85f, 0.8f)),
            estimatedWallDistanceM = 2.6f,
            floorEdgeY = 0.74f,
            verticalEdgeDensity = 0.5f,
            horizontalEdgeDensity = 0.4f,
            sharpness = 26f,
            brightness = 0.55f,
            warmth = 0.15f,
            hasBrightWindow = false,
            wallColor = 0xFF90A4AE.toInt(),
            lowerWallColor = 0xFF546E7A.toInt(),
            floorColor = 0xFF6D4C41.toInt(),
            ceilingColor = 0xFFDCE4EA.toInt(),
            frameWidth = 120,
            frameHeight = 160
        )

        repeat(6) {
            for (deg in 0 until 360 step 10) {
                session.ingestFrame(deg.toFloat(), -14f, 12f, dummyVision)
                session.ingestFrame(deg.toFloat(), 14f, 12f, dummyVision)
            }
        }

        val coverage = session.getOverallCoverage()
        assertTrue("Expected coverage >= 0.95, got $coverage", coverage >= 0.95f)
        assertEquals(NUM_SECTORS, session.getScannedSectorCount())
    }

    @Test
    fun demoRoomPredictorFillsBlindCornerWithMinecraftVoxels() {
        val session = DemoRoomFactory.buildDemoSession()
        val snap = RoomPredictor.buildSnapshot(
            session = session,
            overrideScannedItems = DemoRoomFactory.demoScannedItems(),
            roomNameHint = "Bedroom",
            isDemo = true
        )
        assertTrue(snap.sectors.any { it.isPredicted })
        assertTrue(snap.predictedVoxels.any { it.kind == VoxelKind.WALL_FILL })
        assertTrue(snap.predictedItems.isNotEmpty())
        assertTrue("Area should be realistic, got ${snap.estimatedAreaM2}", snap.estimatedAreaM2 in 20f..40f)
    }

    @Test
    fun aiClassifierIdentifiesDemoBedroom() {
        val session = DemoRoomFactory.buildDemoSession()
        val snap = RoomPredictor.buildSnapshot(
            session = session,
            overrideScannedItems = DemoRoomFactory.demoScannedItems(),
            isDemo = true
        )
        val result = RoomAiClassifier.classifyOnDevice(snap)
        assertEquals("Bedroom", result.primaryName)
        assertTrue(result.confidence > 0.30f)
        assertEquals(3, result.topGuesses.size)
        assertTrue(result.clues.isNotEmpty())
    }

    @Test
    fun pointInPolygonDetectsInsideAndOutside() {
        val square = listOf(
            Pair(-2f, -2f),
            Pair(2f, -2f),
            Pair(2f, 2f),
            Pair(-2f, 2f)
        )
        assertTrue(pointInPolygon(0f, 0f, square))
        assertFalse(pointInPolygon(3f, 0f, square))
    }
}
