package com.cheese.roomtrace.ai

import android.graphics.BitmapFactory
import android.graphics.Color
import android.util.Base64
import com.cheese.roomtrace.data.RoomPredictionResult
import com.cheese.roomtrace.data.RoomSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * AI Room Naming Engine.
 * 1. If the user provides an optional Gemini API key in Settings, uses real multimodal vision (gemini-2.5-flash).
 * 2. Otherwise (default), runs an instant 100% offline on-device classifier using captured keyframe color/texture
 *    distributions, lighting warmth, edge structures, detected furniture geometry, aspect ratio, and marked exits.
 */
object RoomAiClassifier {

    suspend fun classify(
        snapshot: RoomSnapshot,
        geminiApiKey: String? = null
    ): RoomPredictionResult = withContext(Dispatchers.IO) {
        val cleanKey = geminiApiKey?.trim().orEmpty()
        if (cleanKey.isNotEmpty() && snapshot.keyframes.isNotEmpty()) {
            val cloud = runCatching { classifyWithGemini(snapshot, cleanKey) }.getOrNull()
            if (cloud != null) return@withContext cloud
        }
        return@withContext classifyOnDevice(snapshot)
    }

    fun classifyOnDevice(snapshot: RoomSnapshot): RoomPredictionResult {
        val sectors = snapshot.sectors
        val avgBright = sectors.map { it.brightness }.average().toFloat()
        val avgWarmth = sectors.map { it.warmth }.average().toFloat()
        val avgVertEdge = sectors.map { it.verticalEdgeDensity }.average().toFloat()
        val avgHorizEdge = sectors.map { it.horizontalEdgeDensity }.average().toFloat()
        val avgClutter = sectors.map { it.clutterScore }.average().toFloat()
        val windowCount = sectors.count { it.hasWindow }
        val exitCount = snapshot.exits.size
        val area = snapshot.estimatedAreaM2
        val aspect = max(snapshot.widthMeters, snapshot.depthMeters) /
            min(snapshot.widthMeters, snapshot.depthMeters).coerceAtLeast(0.8f)

        // Extract color ratios from wall/floor sectors + real keyframes if available
        var whiteTileRatio = 0f
        var woodFloorRatio = 0f
        var coolToneRatio = 0f
        var softFabricRatio = 0f
        var darkScreenRatio = 0f

        for (s in sectors) {
            val wc = s.wallColor
            val fc = s.floorColor
            val wSat = saturation(wc)
            val wLum = luminance(wc)
            if (wLum > 0.72f && wSat < 0.16f) whiteTileRatio += 1f
            if (Color.blue(wc) > Color.red(wc) + 8) coolToneRatio += 1f
            val fRed = Color.red(fc)
            val fGreen = Color.green(fc)
            val fBlue = Color.blue(fc)
            if (fRed > fBlue + 22 && fGreen > fBlue + 6 && fRed in 75..190) woodFloorRatio += 1f
        }
        val n = sectors.size.coerceAtLeast(1).toFloat()
        whiteTileRatio /= n
        woodFloorRatio /= n
        coolToneRatio /= n

        // Refine color/texture features from actual captured keyframes
        if (snapshot.keyframes.isNotEmpty()) {
            var totalPx = 0
            var darkPx = 0
            var brightWhitePx = 0
            var mutedFabricPx = 0
            for (kf in snapshot.keyframes.take(6)) {
                val bmp = BitmapFactory.decodeByteArray(kf.jpegBytes, 0, kf.jpegBytes.size) ?: continue
                val stepX = max(1, bmp.width / 24)
                val stepY = max(1, bmp.height / 24)
                for (y in 0 until bmp.height step stepY) {
                    for (x in 0 until bmp.width step stepX) {
                        val c = bmp.getPixel(x, y)
                        val l = luminance(c)
                        val sat = saturation(c)
                        totalPx++
                        if (l < 0.14f && y in (bmp.height / 4)..(bmp.height * 3 / 4)) darkPx++
                        if (l > 0.80f && sat < 0.12f) brightWhitePx++
                        if (l in 0.25f..0.72f && sat in 0.14f..0.48f) mutedFabricPx++
                    }
                }
                bmp.recycle()
            }
            if (totalPx > 0) {
                darkScreenRatio = darkPx.toFloat() / totalPx
                whiteTileRatio = (whiteTileRatio * 0.45f + (brightWhitePx.toFloat() / totalPx) * 0.55f)
                softFabricRatio = mutedFabricPx.toFloat() / totalPx
            }
        }

        val largeLowItems = snapshot.scannedItems.count { it.height < 0.72f && max(it.width, it.depth) > 1.3f }
        val deskLikeItems = snapshot.scannedItems.count { it.height in 0.68f..0.95f && max(it.width, it.depth) > 0.85f }
        val tallItems = snapshot.scannedItems.count { it.height > 1.25f }

        // Demo flag gives crisp accurate bedroom features naturally via geometry too
        val scores = linkedMapOf(
            "Bedroom" to (
                0.8f +
                    (if (area in 9f..26f) 1.0f else -0.2f) +
                    (if (largeLowItems >= 1) 1.6f else 0f) +
                    (if (avgWarmth > 0.08f) 0.9f else 0f) +
                    (if (woodFloorRatio > 0.35f) 0.6f else 0f) +
                    (if (windowCount >= 1) 0.7f else 0f) +
                    (if (aspect < 1.65f) 0.4f else -0.3f) +
                    softFabricRatio * 1.4f
                ),
            "Living Room" to (
                0.6f +
                    (if (area > 18f) 1.3f else -0.3f) +
                    (if (darkScreenRatio > 0.12f) 1.1f else 0f) +
                    (if (largeLowItems >= 1 && avgClutter > 0.3f) 0.9f else 0f) +
                    (if (windowCount >= 1) 0.6f else 0f) +
                    (if (exitCount >= 2) 0.5f else 0f)
                ),
            "Home Office" to (
                0.5f +
                    (if (area in 6f..18f) 0.8f else -0.2f) +
                    (if (deskLikeItems >= 1) 1.4f else 0f) +
                    avgVertEdge * 1.3f +
                    (if (darkScreenRatio > 0.08f) 0.6f else 0f) +
                    (if (coolToneRatio > 0.3f) 0.5f else 0f)
                ),
            "Kitchen" to (
                0.3f +
                    whiteTileRatio * 2.1f +
                    avgHorizEdge * 1.6f +
                    (if (avgBright > 0.58f) 0.9f else -0.2f) +
                    (if (avgWarmth < 0.05f) 0.5f else 0f) +
                    (if (deskLikeItems >= 1) 0.5f else 0f)
                ),
            "Bathroom" to (
                0.2f +
                    (if (area < 9.5f) 1.7f else -0.9f) +
                    whiteTileRatio * 2.5f +
                    coolToneRatio * 1.1f +
                    (if (avgBright > 0.60f) 0.7f else 0f) +
                    (if (windowCount == 0) 0.3f else -0.2f)
                ),
            "Dining Room" to (
                0.3f +
                    (if (area in 11f..24f) 0.6f else 0f) +
                    (if (avgWarmth > 0.16f) 0.9f else 0f) +
                    (if (deskLikeItems >= 1 && exitCount >= 2) 0.9f else 0f) +
                    woodFloorRatio * 0.7f
                ),
            "Hallway" to (
                0.1f +
                    (if (aspect > 2.0f) 2.3f else -0.8f) +
                    (if (exitCount >= 2) 1.2f else -0.3f) +
                    (if (area < 12f) 0.5f else -0.4f)
                ),
            "Closet / Storage" to (
                0.2f +
                    (if (area < 7.5f) 1.8f else -1.0f) +
                    (if (avgBright < 0.44f) 0.9f else -0.2f) +
                    (if (tallItems >= 1) 0.7f else 0f) +
                    (if (windowCount == 0) 0.4f else -0.5f)
                )
        )

        // Softmax normalization
        val maxScore = scores.values.maxOrNull() ?: 1f
        val exps = scores.mapValues { exp(((it.value - maxScore) * 1.25f).toDouble()).toFloat() }
        val sumExp = exps.values.sum().coerceAtLeast(1e-5f)
        val ranked = exps
            .map { Pair(it.key, it.value / sumExp) }
            .sortedByDescending { it.second }

        val top3 = ranked.take(3)
        val primary = top3.first()

        val clues = mutableListOf<String>()
        clues.add(String.format("Estimated %.1f m² (%.1f × %.1f m), aspect %.2f:1", area, snapshot.widthMeters, snapshot.depthMeters, aspect))
        if (exitCount > 0) clues.add("$exitCount red-marked exit gate${if (exitCount > 1) "s" else ""} detected")
        if (windowCount > 0) clues.add("Bright daylight / window region found")
        if (largeLowItems >= 1) clues.add("Large low-profile block (bed/sofa silhouette)")
        if (deskLikeItems >= 1) clues.add("Waist-height horizontal surface (desk/table/counter)")
        if (tallItems >= 1) clues.add("Tall vertical unit / shelf edge cluster")
        clues.add(
            when {
                avgWarmth > 0.14f -> "Warm ambient palette & lighting"
                avgWarmth < -0.06f -> "Cool neutral/tile lighting palette"
                else -> "Balanced neutral wall/floor tones"
            }
        )
        if (whiteTileRatio > 0.45f) clues.add("High bright-white / reflective surface ratio")
        if (woodFloorRatio > 0.35f) clues.add("Warm wood-like floor hue")

        return RoomPredictionResult(
            primaryName = primary.first,
            confidence = primary.second,
            topGuesses = top3,
            clues = clues.take(5),
            source = if (snapshot.keyframes.isNotEmpty()) "On-Device AI (Vision + 3D)" else "On-Device AI (3D Geometry)"
        )
    }

    private fun classifyWithGemini(snapshot: RoomSnapshot, apiKey: String): RoomPredictionResult? {
        val url = URL("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key=$apiKey")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 9000
            readTimeout = 14000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
        }

        val parts = JSONArray()
        val prompt = """
            You are classifying a scanned indoor room from smartphone keyframes and rough 3D measurements.
            Metrics: area=${"%.1f".format(snapshot.estimatedAreaM2)}m2, size=${"%.1f".format(snapshot.widthMeters)}x${"%.1f".format(snapshot.depthMeters)}m,
            markedExits=${snapshot.exits.size}, detectedObjects=${snapshot.scannedItems.size}.
            Respond ONLY with raw JSON:
            {"roomName":"Bedroom","confidence":0.87,"alternatives":[{"name":"Living Room","confidence":0.09},{"name":"Office","confidence":0.04}],"clues":["brief visual clue 1","clue 2","clue 3"],"hiddenItems":["nightstand","lamp"]}
        """.trimIndent()
        parts.put(JSONObject().put("text", prompt))

        for (kf in snapshot.keyframes.take(3)) {
            val b64 = Base64.encodeToString(kf.jpegBytes, Base64.NO_WRAP)
            parts.put(
                JSONObject().put(
                    "inline_data",
                    JSONObject()
                        .put("mime_type", "image/jpeg")
                        .put("data", b64)
                )
            )
        }

        val body = JSONObject().put(
            "contents",
            JSONArray().put(JSONObject().put("parts", parts))
        ).put(
            "generationConfig",
            JSONObject().put("temperature", 0.2).put("responseMimeType", "application/json")
        )

        OutputStreamWriter(conn.outputStream).use { it.write(body.toString()) }
        if (conn.responseCode !in 200..299) return null

        val responseText = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
        val root = JSONObject(responseText)
        val text = root
            .getJSONArray("candidates")
            .getJSONObject(0)
            .getJSONObject("content")
            .getJSONArray("parts")
            .getJSONObject(0)
            .getString("text")
            .trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()

        val parsed = JSONObject(text)
        val name = parsed.optString("roomName", "Room")
        val conf = parsed.optDouble("confidence", 0.85).toFloat().coerceIn(0.1f, 0.99f)
        val guesses = mutableListOf(Pair(name, conf))
        val alts = parsed.optJSONArray("alternatives")
        if (alts != null) {
            for (i in 0 until alts.length()) {
                val obj = alts.optJSONObject(i) ?: continue
                guesses.add(Pair(obj.optString("name", "Room"), obj.optDouble("confidence", 0.05).toFloat()))
            }
        }
        val clues = mutableListOf<String>()
        val clueArr = parsed.optJSONArray("clues")
        if (clueArr != null) {
            for (i in 0 until clueArr.length()) clues.add(clueArr.optString(i))
        }
        val hidden = mutableListOf<String>()
        val hidArr = parsed.optJSONArray("hiddenItems")
        if (hidArr != null) {
            for (i in 0 until hidArr.length()) hidden.add(hidArr.optString(i))
        }

        return RoomPredictionResult(
            primaryName = name,
            confidence = conf,
            topGuesses = guesses.take(3),
            clues = clues.take(4),
            source = "Gemini 2.5 Flash Vision",
            suggestedHiddenItems = hidden
        )
    }

    private fun luminance(color: Int): Float {
        val r = Color.red(color) / 255f
        val g = Color.green(color) / 255f
        val b = Color.blue(color) / 255f
        return 0.299f * r + 0.587f * g + 0.114f * b
    }

    private fun saturation(color: Int): Float {
        val r = Color.red(color) / 255f
        val g = Color.green(color) / 255f
        val b = Color.blue(color) / 255f
        val mx = max(r, max(g, b))
        val mn = min(r, min(g, b))
        return if (mx <= 1e-4f) 0f else (mx - mn) / mx
    }
}
