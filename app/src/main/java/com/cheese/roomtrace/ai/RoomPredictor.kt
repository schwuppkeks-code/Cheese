package com.cheese.roomtrace.ai

import com.cheese.roomtrace.data.DEFAULT_CEILING_HEIGHT
import com.cheese.roomtrace.data.NUM_SECTORS
import com.cheese.roomtrace.data.PredictedVoxel
import com.cheese.roomtrace.data.RoomItem
import com.cheese.roomtrace.data.RoomScanSession
import com.cheese.roomtrace.data.RoomSector
import com.cheese.roomtrace.data.RoomSnapshot
import com.cheese.roomtrace.data.VoxelKind
import com.cheese.roomtrace.data.blendColor
import com.cheese.roomtrace.data.shiftColorBrightness
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Predictive spatial completion engine ("AI Minecraft" style).
 * Fills occluded/unscanned walls, floor pockets, ceiling gaps, and plausible hidden furniture
 * using 3D voxel blocks clearly tagged as predicted so users can toggle them live.
 */
object RoomPredictor {

    fun buildSnapshot(
        session: RoomScanSession,
        overrideScannedItems: List<RoomItem>? = null,
        roomNameHint: String? = null,
        savedVideoUri: String? = null,
        isDemo: Boolean = false
    ): RoomSnapshot {
        val completedSectors = session.sectors.map { src ->
            RoomSector(
                index = src.index,
                wallCoverage = src.wallCoverage,
                floorCoverage = src.floorCoverage,
                ceilingCoverage = src.ceilingCoverage,
                distanceMeters = src.distanceMeters,
                distanceSamples = src.distanceSamples,
                wallColor = src.wallColor,
                lowerWallColor = src.lowerWallColor,
                floorColor = src.floorColor,
                ceilingColor = src.ceilingColor,
                verticalEdgeDensity = src.verticalEdgeDensity,
                horizontalEdgeDensity = src.horizontalEdgeDensity,
                brightness = src.brightness,
                warmth = src.warmth,
                clutterScore = src.clutterScore,
                hasWindow = src.hasWindow,
                hasExit = src.hasExit,
                isPredicted = false
            )
        }

        // 1. Mark low-coverage slices as AI-predicted & circularly interpolate their distance + colors
        val knownIndices = completedSectors.indices.filter {
            completedSectors[it].wallCoverage >= 0.34f || completedSectors[it].distanceSamples >= 2
        }

        if (knownIndices.isEmpty()) {
            for (s in completedSectors) {
                s.distanceMeters = 2.7f
                s.isPredicted = true
            }
        } else {
            for (i in 0 until NUM_SECTORS) {
                val s = completedSectors[i]
                if (s.wallCoverage < 0.34f && s.distanceSamples < 2) {
                    s.isPredicted = true
                    var prevIdx = -1
                    var nextIdx = -1
                    var prevDist = NUM_SECTORS
                    var nextDist = NUM_SECTORS
                    for (k in knownIndices) {
                        val cw = Math.floorMod(i - k, NUM_SECTORS)
                        val ccw = Math.floorMod(k - i, NUM_SECTORS)
                        if (cw in 1 until prevDist) { prevDist = cw; prevIdx = k }
                        if (ccw in 1 until nextDist) { nextDist = ccw; nextIdx = k }
                    }
                    if (prevIdx >= 0 && nextIdx >= 0) {
                        val t = prevDist.toFloat() / (prevDist + nextDist)
                        val a = completedSectors[prevIdx]
                        val b = completedSectors[nextIdx]
                        s.distanceMeters = (a.distanceMeters + (b.distanceMeters - a.distanceMeters) * t).coerceIn(1.3f, 6.2f)
                        s.wallColor = blendColor(a.wallColor, b.wallColor, t)
                        s.lowerWallColor = blendColor(a.lowerWallColor, b.lowerWallColor, t)
                        s.floorColor = blendColor(a.floorColor, b.floorColor, t)
                        s.ceilingColor = blendColor(a.ceilingColor, b.ceilingColor, t)
                    } else if (prevIdx >= 0) {
                        s.distanceMeters = completedSectors[prevIdx].distanceMeters
                    }
                }
            }
        }

        // 2. Mild circular smoothing filter to turn noisy monocular depth into cleaner room walls
        val smoothed = FloatArray(NUM_SECTORS)
        for (i in 0 until NUM_SECTORS) {
            val prev = completedSectors[Math.floorMod(i - 1, NUM_SECTORS)].distanceMeters
            val cur = completedSectors[i].distanceMeters
            val next = completedSectors[Math.floorMod(i + 1, NUM_SECTORS)].distanceMeters
            val weightCur = if (completedSectors[i].hasExit) 0.7f else 0.5f
            val weightSide = (1f - weightCur) * 0.5f
            smoothed[i] = (prev * weightSide + cur * weightCur + next * weightSide).coerceIn(1.25f, 6.5f)
        }
        for (i in 0 until NUM_SECTORS) {
            completedSectors[i].distanceMeters = smoothed[i]
        }

        val poly = completedSectors.map { it.wallPoint() }
        var minX = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE
        var minZ = Float.MAX_VALUE; var maxZ = -Float.MAX_VALUE
        for ((px, pz) in poly) {
            minX = min(minX, px); maxX = max(maxX, px)
            minZ = min(minZ, pz); maxZ = max(maxZ, pz)
        }
        val widthM = (maxX - minX).coerceAtLeast(2.2f)
        val depthM = (maxZ - minZ).coerceAtLeast(2.2f)
        val areaM2 = computePolygonArea(poly).coerceAtLeast(3.5f)

        val scannedItems = overrideScannedItems ?: session.extractScannedItems()
        val ceilingH = DEFAULT_CEILING_HEIGHT

        // 3. Build Minecraft-style predictive voxel blocks for unseen walls, floor pockets, ceiling gaps
        val voxels = mutableListOf<PredictedVoxel>()
        val voxelSize = 0.34f

        for (s in completedSectors) {
            val (wx, wz) = s.wallPoint()
            val normLen = hypot(wx, wz).coerceAtLeast(0.1f)
            val inX = -wx / normLen
            val inZ = -wz / normLen

            // Wall fill voxels where wall wasn't confidently scanned
            if (s.isPredicted || s.wallCoverage < 0.48f) {
                val tiers = 5
                val tierH = ceilingH / tiers
                val col = shiftColorBrightness(blendColor(s.wallColor, 0xFF7C4DFF.toInt(), 0.45f), 1.05f)
                for (t in 0 until tiers) {
                    // Checkerboard slight inset for iconic Minecraft-chunk silhouette
                    val inset = 0.10f + ((s.index + t) % 2) * 0.04f
                    voxels.add(
                        PredictedVoxel(
                            x = wx + inX * inset,
                            y = (t + 0.5f) * tierH,
                            z = wz + inZ * inset,
                            sizeX = voxelSize,
                            sizeY = tierH * 0.90f,
                            sizeZ = voxelSize,
                            color = col,
                            kind = VoxelKind.WALL_FILL
                        )
                    )
                }
            }

            // Floor shadow/gap voxels in low floor coverage sectors
            if (s.floorCoverage < 0.45f) {
                val steps = if (s.isPredicted) 3 else 1
                val col = shiftColorBrightness(blendColor(s.floorColor, 0xFF00E5FF.toInt(), 0.38f), 1.0f)
                for (k in 1..steps) {
                    val dist = (s.distanceMeters - 0.38f - (k - 1) * 0.42f).coerceAtLeast(0.55f)
                    val px = -inX * dist
                    val pz = -inZ * dist
                    voxels.add(
                        PredictedVoxel(
                            x = px,
                            y = 0.03f,
                            z = pz,
                            sizeX = 0.36f,
                            sizeY = 0.055f,
                            sizeZ = 0.36f,
                            color = col,
                            kind = VoxelKind.FLOOR_FILL
                        )
                    )
                }
            }

            // Ceiling voxels where camera never tilted upward
            if (s.ceilingCoverage < 0.30f && s.index % 2 == 0) {
                val dist = (s.distanceMeters * 0.65f).coerceAtLeast(0.75f)
                voxels.add(
                    PredictedVoxel(
                        x = -inX * dist,
                        y = ceilingH - 0.07f,
                        z = -inZ * dist,
                        sizeX = 0.38f,
                        sizeY = 0.10f,
                        sizeZ = 0.38f,
                        color = blendColor(s.ceilingColor, 0xFF9575CD.toInt(), 0.42f),
                        kind = VoxelKind.CEILING_FILL
                    )
                )
            }
        }

        // 4. Add voxel shadows directly behind scanned furniture items ("unseen backsides")
        for (item in scannedItems) {
            val len = hypot(item.x, item.z).coerceAtLeast(0.1f)
            val behindDist = len + item.depth * 0.55f + 0.16f
            val sectorDist = completedSectors.minByOrNull {
                val (wx, wz) = it.wallPoint()
                hypot(wx - item.x, wz - item.z)
            }?.distanceMeters ?: 3.2f
            if (behindDist < sectorDist - 0.15f) {
                val bx = item.x / len * behindDist
                val bz = item.z / len * behindDist
                voxels.add(
                    PredictedVoxel(
                        x = bx,
                        y = (item.height * 0.42f).coerceAtLeast(0.18f),
                        z = bz,
                        sizeX = 0.30f,
                        sizeY = 0.30f,
                        sizeZ = 0.30f,
                        color = blendColor(item.color, 0xFFB388FF.toInt(), 0.52f),
                        kind = VoxelKind.FURNITURE_GUESS
                    )
                )
            }
        }

        // 5. Predict room-type-aware hidden furniture items inside occluded/open pockets
        val predictedItems = generatePredictedItems(
            sectors = completedSectors,
            scannedItems = scannedItems,
            exits = session.exits,
            roomNameHint = roomNameHint
        )

        // Stack subtle Minecraft voxels along each predicted item so it reads unmistakably as AI-generated
        for (p in predictedItems) {
            val blocksX = max(1, (p.width / 0.38f).toInt().coerceAtMost(3))
            val blocksZ = max(1, (p.depth / 0.38f).toInt().coerceAtMost(3))
            val cellX = p.width / blocksX
            val cellZ = p.depth / blocksZ
            for (ix in 0 until blocksX) {
                for (iz in 0 until blocksZ) {
                    val ox = p.x + (ix - (blocksX - 1) * 0.5f) * cellX
                    val oz = p.z + (iz - (blocksZ - 1) * 0.5f) * cellZ
                    val bh = p.height * (0.85f + ((ix + iz) % 2) * 0.15f)
                    voxels.add(
                        PredictedVoxel(
                            x = ox,
                            y = bh * 0.5f,
                            z = oz,
                            sizeX = cellX * 0.88f,
                            sizeY = bh * 0.90f,
                            sizeZ = cellZ * 0.88f,
                            color = p.color,
                            kind = VoxelKind.FURNITURE_GUESS
                        )
                    )
                }
            }
        }

        return RoomSnapshot(
            sectors = completedSectors,
            exits = session.exits.toList(),
            scannedItems = scannedItems,
            predictedItems = predictedItems,
            predictedVoxels = voxels,
            ceilingHeight = ceilingH,
            estimatedAreaM2 = areaM2,
            widthMeters = widthM,
            depthMeters = depthM,
            keyframes = session.keyframes.toList(),
            savedVideoUri = savedVideoUri,
            overallCoverage = session.getOverallCoverage(),
            isDemo = isDemo
        )
    }

    private fun generatePredictedItems(
        sectors: List<RoomSector>,
        scannedItems: List<RoomItem>,
        exits: List<com.cheese.roomtrace.data.ExitGate>,
        roomNameHint: String?
    ): List<RoomItem> {
        val hint = roomNameHint?.lowercase().orEmpty()
        val templates = when {
            "bed" in hint -> listOf(
                Triple("Nightstand", floatArrayOf(0.55f, 0.48f, 0.56f), 0xFF9575CD.toInt()),
                Triple("Wardrobe Box", floatArrayOf(0.95f, 0.52f, 1.72f), 0xFF7E57C2.toInt()),
                Triple("Floor Lamp", floatArrayOf(0.36f, 0.36f, 1.48f), 0xFF00BCD4.toInt())
            )
            "living" in hint -> listOf(
                Triple("Coffee Table", floatArrayOf(1.10f, 0.62f, 0.46f), 0xFF7E57C2.toInt()),
                Triple("Side Table", floatArrayOf(0.48f, 0.48f, 0.58f), 0xFF9575CD.toInt()),
                Triple("TV Console", floatArrayOf(1.30f, 0.40f, 0.56f), 0xFF536DFE.toInt())
            )
            "kitchen" in hint -> listOf(
                Triple("Counter Extension", floatArrayOf(1.15f, 0.60f, 0.90f), 0xFF7E57C2.toInt()),
                Triple("Bar Stool", floatArrayOf(0.40f, 0.40f, 0.72f), 0xFF26C6DA.toInt()),
                Triple("Pantry Rack", floatArrayOf(0.75f, 0.45f, 1.65f), 0xFF9575CD.toInt())
            )
            "office" in hint || "study" in hint -> listOf(
                Triple("Bookshelf", floatArrayOf(0.95f, 0.36f, 1.68f), 0xFF7E57C2.toInt()),
                Triple("Filing Cube", floatArrayOf(0.48f, 0.52f, 0.68f), 0xFF26C6DA.toInt()),
                Triple("Side Chair", floatArrayOf(0.52f, 0.52f, 0.86f), 0xFF9575CD.toInt())
            )
            "bath" in hint -> listOf(
                Triple("Linen Rack", floatArrayOf(0.55f, 0.38f, 1.35f), 0xFF7E57C2.toInt()),
                Triple("Vanity Box", floatArrayOf(0.72f, 0.48f, 0.86f), 0xFF26C6DA.toInt())
            )
            "dining" in hint -> listOf(
                Triple("Sideboard", floatArrayOf(1.20f, 0.46f, 0.84f), 0xFF7E57C2.toInt()),
                Triple("Dining Chair", floatArrayOf(0.48f, 0.48f, 0.90f), 0xFF26C6DA.toInt())
            )
            else -> listOf(
                Triple("Predicted Table", floatArrayOf(0.88f, 0.58f, 0.68f), 0xFF7E57C2.toInt()),
                Triple("Corner Shelf", floatArrayOf(0.62f, 0.40f, 1.42f), 0xFF26C6DA.toInt())
            )
        }

        // Prioritize the least-scanned sectors (away from red exits) for hidden furniture predictions
        val candidateSectors = sectors
            .filter { !it.hasExit }
            .sortedBy { it.totalCoverage }

        val placed = mutableListOf<RoomItem>()
        var id = 100
        for ((name, dims, color) in templates) {
            val chosen = candidateSectors.firstOrNull { s ->
                val azRad = Math.toRadians(s.azimuthDeg.toDouble())
                val dist = (s.distanceMeters - max(dims[0], dims[1]) * 0.6f - 0.18f).coerceAtLeast(0.8f)
                val cx = (sin(azRad) * dist).toFloat()
                val cz = (-cos(azRad) * dist).toFloat()
                val clearOfExits = exits.none { hypot(it.midX - cx, it.midZ - cz) < 1.15f }
                val clearOfScanned = scannedItems.none {
                    hypot(it.x - cx, it.z - cz) < (max(it.width, it.depth) + max(dims[0], dims[1])) * 0.58f
                }
                val clearOfPlaced = placed.none {
                    hypot(it.x - cx, it.z - cz) < (max(it.width, it.depth) + max(dims[0], dims[1])) * 0.65f
                }
                clearOfExits && clearOfScanned && clearOfPlaced
            } ?: continue

            val azRad = Math.toRadians(chosen.azimuthDeg.toDouble())
            val dist = (chosen.distanceMeters - max(dims[0], dims[1]) * 0.58f - 0.18f).coerceAtLeast(0.8f)
            placed.add(
                RoomItem(
                    id = id++,
                    x = (sin(azRad) * dist).toFloat(),
                    z = (-cos(azRad) * dist).toFloat(),
                    width = dims[0],
                    depth = dims[1],
                    height = dims[2],
                    rotationDeg = -chosen.azimuthDeg,
                    color = color,
                    label = "AI: $name",
                    confidence = 0.52f,
                    isPredicted = true
                )
            )
        }
        return placed
    }

    private fun computePolygonArea(poly: List<Pair<Float, Float>>): Float {
        if (poly.size < 3) return 0f
        var sum = 0f
        for (i in poly.indices) {
            val (x1, z1) = poly[i]
            val (x2, z2) = poly[(i + 1) % poly.size]
            sum += (x1 * z2 - x2 * z1)
        }
        return abs(sum) * 0.5f
    }
}
