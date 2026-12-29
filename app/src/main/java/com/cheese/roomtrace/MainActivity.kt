package com.cheese.roomtrace

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.MediaStore
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.cheese.roomtrace.ai.RoomAiClassifier
import com.cheese.roomtrace.ai.RoomPredictor
import com.cheese.roomtrace.data.DemoRoomFactory
import com.cheese.roomtrace.data.NUM_SECTORS
import com.cheese.roomtrace.data.RoomScanSession
import com.cheese.roomtrace.data.RoomSnapshot
import com.cheese.roomtrace.databinding.ActivityMainBinding
import com.cheese.roomtrace.sensors.SensorTracker
import com.cheese.roomtrace.ui.GuardianStyle
import com.cheese.roomtrace.vision.LiveEdgeAnalyzer
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.atan
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private enum class Phase {
        MARK_EXITS,
        SCANNING,
        EXPLORE_3D
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var sensorTracker: SensorTracker
    private lateinit var cameraExecutor: ExecutorService

    private val scanSession = RoomScanSession()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var phase = Phase.MARK_EXITS
    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null
    private var savedVideoUri: String? = null
    private var scanStartTimeMs = 0L
    private var scanCompletedTriggered = false
    private var lastKeyframeCheckMs = 0L

    private var currentSnapshot: RoomSnapshot? = null
    private var lastRoomGuess: String? = null
    private var isFirstPerson = false
    private var showPredicted = true
    private var guardianStyle = GuardianStyle.HYBRID

    private val scalePresets = listOf(
        Pair(1.0f, "Human 1.0x"),
        Pair(0.5f, "Kid 0.5x"),
        Pair(0.25f, "Toy 0.25x"),
        Pair(0.12f, "Ant 0.12x")
    )
    private var scaleIndex = 2 // Default Toy 0.25x so shrinking feels dramatic right away!

    private val prefs by lazy { getSharedPreferences("roomtrace_prefs", Context.MODE_PRIVATE) }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            binding.permissionCard.visibility = View.GONE
            startCamera()
        } else {
            binding.permissionCard.visibility = View.VISIBLE
        }
    }

    private val uiTick = object : Runnable {
        override fun run() {
            val pose = sensorTracker.getPose()
            if (phase == Phase.MARK_EXITS) {
                binding.tvSensorBadge.text = "${pose.sensorMode} · Yaw ${pose.yawDeg.roundToInt()}° · Exits ${scanSession.exits.size}"
            } else if (phase == Phase.SCANNING) {
                updateScanHud(pose)
            }
            mainHandler.postDelayed(this, 100L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val dp = resources.displayMetrics.density
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            binding.topBar.setPadding(
                (14 * dp).toInt(),
                bars.top + (10 * dp).toInt(),
                (14 * dp).toInt(),
                0
            )
            binding.bottomBar.setPadding(
                (14 * dp).toInt(),
                0,
                (14 * dp).toInt(),
                bars.bottom + (14 * dp).toInt()
            )
            insets
        }

        sensorTracker = SensorTracker(this)
        cameraExecutor = Executors.newSingleThreadExecutor()

        binding.guardianOverlay.sensorTracker = sensorTracker
        binding.guardianOverlay.scanSession = scanSession
        binding.miniRadar.session = scanSession

        setupListeners()
        enterPhase(Phase.MARK_EXITS)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            binding.permissionCard.visibility = View.VISIBLE
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onResume() {
        super.onResume()
        sensorTracker.start()
        if (phase == Phase.EXPLORE_3D) binding.roomGlView.onResume()
        mainHandler.post(uiTick)
    }

    override fun onPause() {
        super.onPause()
        mainHandler.removeCallbacks(uiTick)
        sensorTracker.stop()
        if (phase == Phase.EXPLORE_3D) binding.roomGlView.onPause()
    }

    override fun onDestroy() {
        super.onDestroy()
        stopVideoRecordingIfActive()
        cameraExecutor.shutdown()
    }

    private fun setupListeners() {
        binding.btnGrantCamera.setOnClickListener {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
        binding.btnDemo.setOnClickListener { loadDemoRoom() }
        binding.btnDemoFallback.setOnClickListener { loadDemoRoom() }
        binding.btnSettings.setOnClickListener { showSettingsDialog() }

        binding.guardianOverlay.onExitCreated = {
            hapticTick()
            updateExitControls()
        }

        binding.btnUndoExit.setOnClickListener {
            if (scanSession.undoExit()) {
                hapticTick()
                updateExitControls()
            }
        }

        binding.btnStartScan.setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(this, "Grant camera access or tap Demo", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            startScanning()
        }

        binding.btnCancelScan.setOnClickListener {
            stopVideoRecordingIfActive()
            scanSession.reset(keepExits = true)
            enterPhase(Phase.MARK_EXITS)
        }

        binding.btnFinishScan.setOnClickListener {
            val pct = (scanSession.getOverallCoverage() * 100f).roundToInt()
            if (pct >= 15 || scanSession.getScannedSectorCount() >= 4) {
                finishScanAndEnter3D()
            } else {
                Toast.makeText(this, "Pan around a bit more (need >= 15%)", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnRescan.setOnClickListener {
            binding.aiResultCard.visibility = View.GONE
            lastRoomGuess = null
            currentSnapshot = null
            savedVideoUri = null
            scanSession.reset(keepExits = false)
            updateExitControls()
            enterPhase(Phase.MARK_EXITS)
        }

        binding.roomGlView.onRoomTapped = {
            if (!isFirstPerson) runAiRoomGuess()
        }
        binding.roomNameTrigger.setOnClickListener { runAiRoomGuess() }
        binding.btnAskAi.setOnClickListener { runAiRoomGuess() }

        binding.roomGlView.onPlayerMoved = { x, z, yawDeg, nearExit ->
            binding.miniRadar.playerX = x
            binding.miniRadar.playerZ = z
            binding.miniRadar.playerYawDeg = yawDeg
            binding.miniRadar.invalidate()
            binding.tvExitWarning.visibility = if (isFirstPerson && nearExit) View.VISIBLE else View.GONE
        }

        binding.virtualJoystick.onMove = { sx, fy ->
            binding.roomGlView.setMoveInput(sx, fy)
        }

        binding.btnJump.setOnClickListener {
            hapticTick()
            binding.roomGlView.jump()
        }

        binding.btnToggleWalk.setOnClickListener {
            toggleFirstPerson(!isFirstPerson)
        }

        binding.btnAiWalkInside.setOnClickListener {
            binding.aiResultCard.visibility = View.GONE
            toggleFirstPerson(true)
        }

        binding.btnCloseAiCard.setOnClickListener {
            binding.aiResultCard.visibility = View.GONE
        }

        binding.btnCycleScale.setOnClickListener {
            scaleIndex = (scaleIndex + 1) % scalePresets.size
            applyScalePreset()
        }

        binding.btnTogglePredict.setOnClickListener {
            showPredicted = !showPredicted
            binding.roomGlView.setShowPredicted(showPredicted)
            binding.miniRadar.showPredicted = showPredicted
            binding.miniRadar.invalidate()
            binding.btnTogglePredict.text = if (showPredicted) getString(R.string.ai_predict_on) else getString(R.string.ai_predict_off)
            hapticTick()
        }

        binding.btnCycleStyle.setOnClickListener {
            guardianStyle = when (guardianStyle) {
                GuardianStyle.HYBRID -> GuardianStyle.WIREFRAME
                GuardianStyle.WIREFRAME -> GuardianStyle.SOLID
                GuardianStyle.SOLID -> GuardianStyle.HYBRID
            }
            binding.roomGlView.setGuardianStyle(guardianStyle)
            binding.btnCycleStyle.text = when (guardianStyle) {
                GuardianStyle.HYBRID -> "Hybrid"
                GuardianStyle.WIREFRAME -> "VR Wire"
                GuardianStyle.SOLID -> "Solid"
            }
            hapticTick()
        }
    }

    private fun enterPhase(newPhase: Phase) {
        phase = newPhase
        binding.guardianOverlay.clearPendingTap()

        when (newPhase) {
            Phase.MARK_EXITS -> {
                binding.cameraContainer.visibility = View.VISIBLE
                binding.roomGlView.visibility = View.GONE
                binding.roomGlView.onPause()

                binding.markTopRow.visibility = View.VISIBLE
                binding.tvMarkPrompt.visibility = View.VISIBLE
                binding.scanProgressPanel.visibility = View.GONE
                binding.exploreTopRow.visibility = View.GONE
                binding.tvExitWarning.visibility = View.GONE

                binding.markBottomPanel.visibility = View.VISIBLE
                binding.scanBottomPanel.visibility = View.GONE
                binding.exploreBottomPanel.visibility = View.GONE
                binding.fpControlsLayer.visibility = View.GONE
                binding.miniRadar.visibility = View.GONE
                binding.aiResultCard.visibility = View.GONE

                binding.guardianOverlay.allowExitDrawing = true
                binding.guardianOverlay.isScanning = false
                updateExitControls()
            }
            Phase.SCANNING -> {
                binding.cameraContainer.visibility = View.VISIBLE
                binding.roomGlView.visibility = View.GONE
                binding.roomGlView.onPause()

                binding.markTopRow.visibility = View.GONE
                binding.tvMarkPrompt.visibility = View.GONE
                binding.scanProgressPanel.visibility = View.VISIBLE
                binding.exploreTopRow.visibility = View.GONE
                binding.tvExitWarning.visibility = View.GONE

                binding.markBottomPanel.visibility = View.GONE
                binding.scanBottomPanel.visibility = View.VISIBLE
                binding.exploreBottomPanel.visibility = View.GONE
                binding.fpControlsLayer.visibility = View.GONE
                binding.miniRadar.visibility = View.VISIBLE
                binding.miniRadar.snapshot = null
                binding.miniRadar.session = scanSession
                binding.aiResultCard.visibility = View.GONE

                binding.guardianOverlay.allowExitDrawing = false
                binding.guardianOverlay.isScanning = true
            }
            Phase.EXPLORE_3D -> {
                binding.cameraContainer.visibility = View.GONE
                binding.roomGlView.visibility = View.VISIBLE
                binding.roomGlView.onResume()

                binding.markTopRow.visibility = View.GONE
                binding.tvMarkPrompt.visibility = View.GONE
                binding.scanProgressPanel.visibility = View.GONE
                binding.exploreTopRow.visibility = View.VISIBLE

                binding.markBottomPanel.visibility = View.GONE
                binding.scanBottomPanel.visibility = View.GONE
                binding.exploreBottomPanel.visibility = View.VISIBLE

                applyScalePreset()
                toggleFirstPerson(false)
            }
        }
    }

    private fun updateExitControls() {
        val count = scanSession.exits.size
        binding.tvExitCount.text = "EXITS: $count"
        binding.btnUndoExit.visibility = if (count > 0) View.VISIBLE else View.GONE
    }

    private fun startScanning() {
        scanCompletedTriggered = false
        savedVideoUri = null
        scanSession.reset(keepExits = true)
        sensorTracker.recenterYaw()
        scanStartTimeMs = System.currentTimeMillis()
        enterPhase(Phase.SCANNING)
        startVideoRecordingIfAvailable()
        hapticTick()
    }

    private fun updateScanHud(pose: SensorTracker.Pose) {
        val elapsedSec = ((System.currentTimeMillis() - scanStartTimeMs) / 1000L).coerceAtLeast(0L)
        val mm = elapsedSec / 60L
        val ss = elapsedSec % 60L
        val recLabel = if (activeRecording != null) "REC" else "LIVE"
        binding.tvRecStatus.text = String.format(Locale.US, "%s %02d:%02d · %s", recLabel, mm, ss, pose.sensorMode)
        binding.recDot.alpha = if ((elapsedSec % 2L) == 0L) 1f else 0.35f

        val pct = (scanSession.getOverallCoverage() * 100f).roundToInt().coerceIn(0, 100)
        binding.pbRoomCoverage.progress = pct
        binding.tvScanPercent.text = "$pct%"
        binding.btnFinishScan.alpha = if (pct >= 15) 1.0f else 0.45f

        val sectorsDone = scanSession.getScannedSectorCount()
        binding.tvScanHint.text = when {
            pose.angularSpeedDegPerSec > 50f -> "Slow down! Moving slower gives sharper blue edges"
            pct < 35 -> "Pan slowly around walls ($sectorsDone/$NUM_SECTORS sectors mapped)"
            pct < 75 -> "Tilt slightly down for floor & up for ceiling ($sectorsDone/$NUM_SECTORS)"
            pct < 100 -> "Almost done! Close the loop back to start ($sectorsDone/$NUM_SECTORS)"
            else -> "100% mapped! Opening 3D room..."
        }

        binding.miniRadar.playerX = 0f
        binding.miniRadar.playerZ = 0f
        binding.miniRadar.playerYawDeg = pose.yawDeg
        binding.miniRadar.invalidate()

        if (pct >= 100 && !scanCompletedTriggered) {
            scanCompletedTriggered = true
            playCompletionCue()
            mainHandler.postDelayed({
                if (phase == Phase.SCANNING) finishScanAndEnter3D()
            }, 650L)
        }
    }

    private fun finishScanAndEnter3D() {
        stopVideoRecordingIfActive()
        val snap = RoomPredictor.buildSnapshot(
            session = scanSession,
            savedVideoUri = savedVideoUri
        )
        currentSnapshot = snap
        lastRoomGuess = null
        binding.roomGlView.setRoomSnapshot(snap)
        binding.roomGlView.setShowPredicted(showPredicted)
        binding.roomGlView.setGuardianStyle(guardianStyle)
        binding.miniRadar.snapshot = snap
        binding.miniRadar.showPredicted = showPredicted

        binding.tvRoomName.text = "Tap Room -> AI Guess"
        updateExploreMetrics(snap)
        enterPhase(Phase.EXPLORE_3D)
        Toast.makeText(this, "Tap the 3D room to let AI guess what room it is!", Toast.LENGTH_LONG).show()
    }

    private fun loadDemoRoom() {
        stopVideoRecordingIfActive()
        val demoSession = DemoRoomFactory.buildDemoSession()
        val snap = RoomPredictor.buildSnapshot(
            session = demoSession,
            overrideScannedItems = DemoRoomFactory.demoScannedItems(),
            isDemo = true
        )
        currentSnapshot = snap
        lastRoomGuess = null
        binding.permissionCard.visibility = View.GONE
        binding.roomGlView.setRoomSnapshot(snap)
        binding.roomGlView.setShowPredicted(showPredicted)
        binding.roomGlView.setGuardianStyle(guardianStyle)
        binding.miniRadar.snapshot = snap
        binding.miniRadar.showPredicted = showPredicted
        binding.tvRoomName.text = "Demo Room (Tap to AI Guess)"
        updateExploreMetrics(snap)
        enterPhase(Phase.EXPLORE_3D)
    }

    private fun updateExploreMetrics(snap: RoomSnapshot) {
        binding.tvRoomMetrics.text = String.format(
            Locale.US,
            "%.1f m² · %d exit%s · %d AI voxels",
            snap.estimatedAreaM2,
            snap.exits.size,
            if (snap.exits.size == 1) "" else "s",
            snap.predictedVoxels.size
        )
    }

    private fun toggleFirstPerson(enable: Boolean) {
        isFirstPerson = enable
        binding.roomGlView.setFirstPersonMode(enable)
        binding.fpControlsLayer.visibility = if (enable) View.VISIBLE else View.GONE
        binding.miniRadar.visibility = if (enable) View.VISIBLE else View.GONE
        binding.tvExitWarning.visibility = View.GONE
        binding.btnToggleWalk.text = if (enable) getString(R.string.dollhouse) else getString(R.string.first_person)
        hapticTick()
    }

    private fun applyScalePreset() {
        val (scale, label) = scalePresets[scaleIndex]
        binding.roomGlView.setPlayerScale(scale)
        binding.btnCycleScale.text = label
        binding.tvScaleReadout.text = String.format(Locale.US, "%.2fx · Eye %.2fm", scale, 1.60f * scale)
    }

    private fun runAiRoomGuess() {
        val snap = currentSnapshot ?: return
        binding.roomGlView.triggerAiScanWave()
        binding.tvRoomName.text = "AI scanning room..."
        hapticTick()

        val key = prefs.getString("gemini_api_key", null)
        lifecycleScope.launch {
            val result = RoomAiClassifier.classify(snap, key)
            lastRoomGuess = result.primaryName
            binding.tvRoomName.text = "${result.primaryName} · ${(result.confidence * 100f).roundToInt()}%"

            // Re-run Minecraft-style predictive voxel generator tailored to the AI-guessed room type!
            val refinedSession = if (snap.isDemo) DemoRoomFactory.buildDemoSession() else scanSession
            val refinedItems = if (snap.isDemo) DemoRoomFactory.demoScannedItems() else snap.scannedItems
            val refinedSnap = RoomPredictor.buildSnapshot(
                session = refinedSession,
                overrideScannedItems = refinedItems,
                roomNameHint = result.primaryName,
                savedVideoUri = snap.savedVideoUri,
                isDemo = snap.isDemo
            )
            currentSnapshot = refinedSnap
            binding.roomGlView.setRoomSnapshot(refinedSnap)
            binding.miniRadar.snapshot = refinedSnap
            updateExploreMetrics(refinedSnap)

            binding.tvAiSource.text = result.source.uppercase(Locale.US)
            binding.tvAiRoomTitle.text = "${result.primaryName} (${(result.confidence * 100f).roundToInt()}%)"
            binding.tvAiTopGuesses.text = result.topGuesses.mapIndexed { idx, (name, p) ->
                "${idx + 1}. $name  ${(p * 100f).roundToInt()}%"
            }.joinToString("\n")
            binding.tvAiClues.text = result.clues.joinToString("\n") { "• $it" }
            binding.aiResultCard.visibility = View.VISIBLE
            playCompletionCue()
        }
    }

    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = providerFuture.get()
            provider.unbindAll()

            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(binding.previewView.surfaceProvider)
            }

            val analyzer = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                .build()
                .also {
                    it.setAnalyzer(
                        cameraExecutor,
                        LiveEdgeAnalyzer(
                            getPitchDeg = { sensorTracker.getPose().pitchDeg },
                            getVerticalFovDeg = { sensorTracker.verticalFovDeg },
                            getCameraHeightM = { sensorTracker.cameraHeightMeters },
                            shouldCaptureKeyframe = {
                                val now = System.currentTimeMillis()
                                if (phase == Phase.SCANNING && scanSession.keyframes.size < 12 && now - lastKeyframeCheckMs > 650L) {
                                    lastKeyframeCheckMs = now
                                    true
                                } else {
                                    false
                                }
                            },
                            onResult = { frame, jpeg ->
                                if (phase == Phase.SCANNING) {
                                    val pose = sensorTracker.getPose()
                                    scanSession.ingestFrame(
                                        yawDeg = pose.yawDeg,
                                        pitchDeg = pose.pitchDeg,
                                        angularSpeedDegPerSec = pose.angularSpeedDegPerSec,
                                        vision = frame,
                                        jpegBytes = jpeg
                                    )
                                }
                                runOnUiThread {
                                    binding.guardianOverlay.visionFrame = frame
                                }
                            }
                        )
                    )
                }

            val recorder = Recorder.Builder()
                .setQualitySelector(QualitySelector.from(Quality.HD))
                .build()
            val vc = VideoCapture.withOutput(recorder)
            videoCapture = vc

            val selector = CameraSelector.DEFAULT_BACK_CAMERA
            val camera = try {
                // Bind Preview + ImageAnalysis + VideoCapture (full real video + live blue edge tracing)
                provider.bindToLifecycle(this, selector, preview, analyzer, vc)
            } catch (_: Exception) {
                // Graceful fallback for budget devices (e.g., Galaxy A17 LEGACY/LIMITED surface limit)
                videoCapture = null
                provider.bindToLifecycle(this, selector, preview, analyzer)
            }
            calibrateFov(camera.cameraInfo)
        }, ContextCompat.getMainExecutor(this))
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun calibrateFov(cameraInfo: androidx.camera.core.CameraInfo) {
        runCatching {
            val c2 = Camera2CameraInfo.from(cameraInfo)
            val focalLengths = c2.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            val sensorSize = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            if (focalLengths != null && focalLengths.isNotEmpty() && sensorSize != null && sensorSize.width > 0f && sensorSize.height > 0f) {
                val f = focalLengths[0]
                // Portrait phone: camera sensor width corresponds to vertical FOV, height to horizontal FOV
                val vFov = Math.toDegrees(2.0 * atan((sensorSize.width / (2.0 * f)))).toFloat().coerceIn(48f, 82f)
                val hFov = Math.toDegrees(2.0 * atan((sensorSize.height / (2.0 * f)))).toFloat().coerceIn(40f, 68f)
                sensorTracker.verticalFovDeg = vFov
                sensorTracker.horizontalFovDeg = hFov
            }
        }
    }

    private fun startVideoRecordingIfAvailable() {
        val vc = videoCapture ?: return
        runCatching {
            val name = "RoomTrace_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.mp4"
            val cv = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/RoomTrace")
                }
            }
            val outputOpts = MediaStoreOutputOptions.Builder(
                contentResolver,
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            ).setContentValues(cv).build()

            activeRecording = vc.output
                .prepareRecording(this, outputOpts)
                .start(ContextCompat.getMainExecutor(this)) { event ->
                    if (event is VideoRecordEvent.Finalize && !event.hasError()) {
                        savedVideoUri = event.outputResults.outputUri.toString()
                    }
                }
        }
    }

    private fun stopVideoRecordingIfActive() {
        runCatching { activeRecording?.stop() }
        activeRecording = null
    }

    private fun showSettingsDialog() {
        val existing = prefs.getString("gemini_api_key", "").orEmpty()
        val input = EditText(this).apply {
            hint = "Optional Gemini API Key (leave blank for offline AI)"
            setText(existing)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setPadding(48, 32, 48, 32)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.settings_title)
            .setMessage("By default RoomTrace uses 100% offline on-device AI to name your room and predict hidden Minecraft-style voxels.\n\nOptionally add a Gemini API key to upgrade room naming to Gemini 2.5 Flash Vision.")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val v = input.text.toString().trim()
                prefs.edit().putString("gemini_api_key", v).apply()
                Toast.makeText(
                    this,
                    if (v.isEmpty()) "Using offline On-Device AI" else "Gemini Vision key saved locally",
                    Toast.LENGTH_SHORT
                ).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun hapticTick() {
        runCatching {
            val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            vib.vibrate(VibrationEffect.createOneShot(24L, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }

    private fun playCompletionCue() {
        hapticTick()
        runCatching {
            val tone = ToneGenerator(AudioManager.STREAM_MUSIC, 60)
            tone.startTone(ToneGenerator.TONE_PROP_ACK, 180)
            mainHandler.postDelayed({ tone.release() }, 280L)
        }
    }
}
