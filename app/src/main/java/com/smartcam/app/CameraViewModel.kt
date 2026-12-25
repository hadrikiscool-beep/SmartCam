package com.smartcam.app

import android.annotation.SuppressLint
import android.app.Application
import android.net.Uri
import android.util.Log
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.MeteringPoint
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.viewModelScope
import com.smartcam.engine.Coach
import com.smartcam.engine.Frame
import com.smartcam.engine.Guidance
import com.smartcam.engine.Look
import com.smartcam.engine.LookDirector
import com.smartcam.engine.OnnxCropScorer
import com.smartcam.engine.OnnxLookModel
import com.smartcam.engine.Phase
import com.smartcam.engine.Planner
import com.smartcam.engine.Principle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

data class UiState(
    val principle: Principle = Principle.AUTO,
    val coachOn: Boolean = true,
    val autoLook: Boolean = true,
    val autoShutter: Boolean = false,
    val flash: Boolean = false,
    val front: Boolean = false,
    val zoom: Float = 1f,
    /** Null while the coach is off, resting after a photo, or still loading. */
    val guidance: Guidance? = null,
    val look: Look = Look(),
    /** A photo was just taken; the coach waits to be asked for the next one. */
    val resting: Boolean = false,
    val saving: Boolean = false,
    val lastPhoto: Uri? = null,
    val error: String? = null,
)

class CameraViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("settings", 0)
    private val _state = MutableStateFlow(
        UiState(
            principle = Principle.entries.find { it.name == prefs.getString("principle", null) } ?: Principle.AUTO,
            coachOn = prefs.getBoolean("coach", true),
            autoLook = prefs.getBoolean("look", true),
            autoShutter = prefs.getBoolean("shutter", false),
        )
    )
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val level = LevelSensor(app)
    private val saver = PhotoSaver(app)
    private val frames = Executors.newSingleThreadExecutor()
    private val thinking = Executors.newSingleThreadExecutor()

    @Volatile private var coach: Coach? = null
    @Volatile private var director: LookDirector? = null
    private var models: List<AutoCloseable> = emptyList() // touched only on [thinking]
    private val lookBusy = AtomicBoolean()
    private var lastLookMs = 0L

    @Volatile private var camera: Camera? = null
    private var preview: Preview? = null
    private var capture: ImageCapture? = null
    private var analysis: ImageAnalysis? = null
    @Volatile private var rotationDegrees = 0

    private var zoomJob: Job? = null
    private var zoomGoal = 1f
    /** The zoom scenes are surveyed from: what the user last pinched to. */
    private var baseZoom = 1f
    private var perfectSince = 0L

    init {
        thinking.execute {
            try {
                fun asset(name: String) = app.assets.open(name).use { it.readBytes() }
                val scorer = OnnxCropScorer(asset("composition.onnx"))
                val look = OnnxLookModel(asset("look.onnx"))
                models = listOf(scorer, look)
                director = LookDirector(look)
                coach = Coach(Planner(scorer), thinking).also { it.restart(_state.value.principle, baseZoom) }
            } catch (e: Exception) {
                Log.e(TAG, "loading the engine", e)
                fail("The smart engine could not start. The camera still works.")
            }
        }
    }

    // ---- camera ----

    /** Suspends until the camera is bound. Call again when [UiState.front] or the preview view changes. */
    suspend fun bind(owner: LifecycleOwner, surface: Preview.SurfaceProvider, rotation: Int) {
        try {
            val provider = ProcessCameraProvider.awaitInstance(getApplication())
            val fourThree = AspectRatioStrategy(AspectRatio.RATIO_4_3, AspectRatioStrategy.FALLBACK_RULE_AUTO)
            val sameShape = ResolutionSelector.Builder().setAspectRatioStrategy(fourThree).build()
            val preview = Preview.Builder().setResolutionSelector(sameShape).setTargetRotation(rotation).build()
            preview.surfaceProvider = surface
            val capture = ImageCapture.Builder().setResolutionSelector(sameShape).setTargetRotation(rotation)
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY).build()
            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(
                    ResolutionSelector.Builder().setAspectRatioStrategy(fourThree).setResolutionStrategy(
                        ResolutionStrategy(android.util.Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                    ).build()
                )
                .setTargetRotation(rotation)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .setOutputImageRotationEnabled(true)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
            analysis.setAnalyzer(frames) { image ->
                val timeMs = image.imageInfo.timestamp / 1_000_000
                onFrame(image.use { it.toFrame() }, timeMs)
            }
            val wanted = if (_state.value.front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
            val selector = if (provider.hasCamera(wanted)) wanted else CameraSelector.Builder().build()
            val useCases = arrayOf<UseCase>(preview, capture, analysis)
            provider.unbindAll()
            camera = provider.bindToLifecycle(owner, selector, *useCases)
            this.preview = preview; this.capture = capture; this.analysis = analysis
            setRotation(rotation)
            zoomJob?.cancel()
            zoomGoal = 1f; baseZoom = 1f
            _state.update { it.copy(zoom = 1f) }
            director?.let { d -> thinking.execute { d.reset() } }
            nextShot()
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.e(TAG, "binding the camera", e)
            fail("The camera could not be opened. Another app may be using it.")
        }
    }

    /** Needed on its own because flipping between the two landscapes does not recreate the activity. */
    fun setRotation(rotation: Int) {
        rotationDegrees = rotation * 90 // Surface.ROTATION_0..270 are 0..3
        preview?.targetRotation = rotation
        capture?.targetRotation = rotation
        analysis?.targetRotation = rotation
    }

    fun startSensors() = level.start()
    fun stopSensors() = level.stop()

    // ---- per frame, on [frames] ----

    private fun onFrame(frame: Frame, timeMs: Long) {
        val s = _state.value
        val info = camera?.cameraInfo ?: return
        if (s.autoLook) grade(frame, timeMs)
        val coach = coach
        if (coach == null || !s.coachOn || s.front || s.resting) {
            if (s.guidance != null) _state.update { it.copy(guidance = null) }
            return
        }
        val zoom = info.zoomState.value ?: return
        val g = coach.onFrame(frame, timeMs, zoom.zoomRatio, zoom.maxZoomRatio, level.roll(rotationDegrees))
        _state.update { it.copy(guidance = if (it.coachOn && !it.resting) g else null) }
        g.zoomTo?.let { goal -> viewModelScope.launch { animateZoom(goal) } }

        val settled = g.phase == Phase.PERFECT && (g.zoomTo == null || abs(zoom.zoomRatio / g.zoomTo!! - 1f) < 0.02f)
        if (!settled) perfectSince = 0L
        else if (perfectSince == 0L) perfectSince = timeMs
        else if (s.autoShutter && timeMs - perfectSince > 500) {
            perfectSince = 0L
            viewModelScope.launch { shoot() }
        }
    }

    private fun grade(frame: Frame, timeMs: Long) {
        val d = director ?: return
        if (timeMs - lastLookMs < 350 || !lookBusy.compareAndSet(false, true)) return
        lastLookMs = timeMs
        thinking.execute {
            try {
                val exposure = camera?.cameraInfo?.exposureState ?: return@execute
                val step = exposure.exposureCompensationStep.toFloat()
                val range = exposure.exposureCompensationRange
                d.update(frame, range.lower * step, range.upper * step)
                if (!_state.value.autoLook) return@execute
                if (exposure.isExposureCompensationSupported && step > 0) {
                    val index = (d.cameraEv / step).roundToInt().coerceIn(range.lower, range.upper)
                    if (index != exposure.exposureCompensationIndex) camera?.cameraControl?.setExposureCompensationIndex(index)
                }
                _state.update { it.copy(look = d.grade.copy(ev = d.cameraEv)) }
            } finally {
                lookBusy.set(false)
            }
        }
    }

    // ---- actions, on the main thread ----

    fun choose(principle: Principle) {
        prefs.edit().putString("principle", principle.name).apply()
        _state.update { it.copy(principle = principle) }
        nextShot()
    }

    fun toggleCoach() {
        val on = !_state.value.coachOn
        prefs.edit().putBoolean("coach", on).apply()
        _state.update { it.copy(coachOn = on, guidance = null) }
        if (on) nextShot()
    }

    fun toggleLook() {
        val on = !_state.value.autoLook
        prefs.edit().putBoolean("look", on).apply()
        _state.update { it.copy(autoLook = on, look = Look()) }
        thinking.execute {
            director?.reset()
            if (!on) camera?.cameraControl?.setExposureCompensationIndex(0)
        }
    }

    fun toggleAutoShutter() {
        val on = !_state.value.autoShutter
        prefs.edit().putBoolean("shutter", on).apply()
        _state.update { it.copy(autoShutter = on) }
    }

    fun toggleFlash() = _state.update { it.copy(flash = !it.flash) }
    fun flip() = _state.update { it.copy(front = !it.front, guidance = null) }
    fun dismissError() = _state.update { it.copy(error = null) }
    private fun fail(message: String) = _state.update { it.copy(error = message, saving = false) }

    /** Scans the scene afresh. */
    fun nextShot() {
        _state.update { it.copy(resting = false) }
        coach?.restart(_state.value.principle, baseZoom)
        animateZoom(baseZoom)
    }

    fun pinch(factor: Float) {
        val limits = camera?.cameraInfo?.zoomState?.value ?: return
        zoomJob?.cancel()
        baseZoom = (limits.zoomRatio * factor).coerceIn(limits.minZoomRatio, limits.maxZoomRatio)
        zoomGoal = baseZoom
        applyZoom(baseZoom)
        coach?.restart(_state.value.principle, baseZoom)
    }

    fun focus(point: MeteringPoint) {
        camera?.cameraControl?.startFocusAndMetering(FocusMeteringAction.Builder(point).build())
    }

    private fun applyZoom(ratio: Float) {
        camera?.cameraControl?.setZoomRatio(ratio)
        _state.update { it.copy(zoom = ratio) }
    }

    /** Glides to [goal] at a constant perceived speed: a doubling takes about 900 ms. */
    private fun animateZoom(goal: Float) {
        if (goal == zoomGoal && (zoomJob?.isActive == true || _state.value.zoom == goal)) return
        zoomGoal = goal
        zoomJob?.cancel()
        zoomJob = viewModelScope.launch {
            var z = camera?.cameraInfo?.zoomState?.value?.zoomRatio ?: return@launch
            val step = 2f.pow(STEP_MS / 900f)
            while (z != goal) {
                z = if (z < goal) minOf(z * step, goal) else maxOf(z / step, goal)
                applyZoom(z)
                delay(STEP_MS)
            }
        }
    }

    @SuppressLint("RestrictedApi")
    fun shoot() {
        val capture = capture ?: return
        if (_state.value.saving) return
        val s = _state.value
        // Exposure is already in the pixels, through the camera; only colour is left to apply.
        val grade = if (s.autoLook) s.look.copy(ev = 0f) else Look()
        _state.update { it.copy(saving = true) }
        capture.flashMode = if (s.flash) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF
        val file = File.createTempFile("shot", ".jpg", getApplication<Application>().cacheDir)
        val options = ImageCapture.OutputFileOptions.Builder(file).build()
        capture.takePicture(options, { it.run() }, object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(results: ImageCapture.OutputFileResults) {
                viewModelScope.launch {
                    try {
                        val uri = withContext(Dispatchers.IO) { saver.save(file, grade) }
                        _state.update { it.copy(saving = false, lastPhoto = uri, resting = it.coachOn && !it.front, guidance = null) }
                        animateZoom(baseZoom)
                    } catch (e: Exception) {
                        Log.e(TAG, "saving", e)
                        fail("The photo could not be saved.")
                    } finally {
                        file.delete()
                    }
                }
            }

            override fun onError(e: ImageCaptureException) {
                Log.e(TAG, "capturing", e)
                file.delete()
                fail("The photo could not be taken. Try again.")
            }
        })
    }

    override fun onCleared() {
        level.stop()
        analysis?.clearAnalyzer()
        frames.shutdown()
        frames.awaitTermination(1, TimeUnit.SECONDS) // it hands work to [thinking]
        thinking.execute { models.forEach { it.close() } }
        thinking.shutdown()
    }

    private companion object {
        const val TAG = "SmartCam"
        const val STEP_MS = 16L
    }
}
