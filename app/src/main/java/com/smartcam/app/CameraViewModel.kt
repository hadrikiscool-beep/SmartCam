package com.smartcam.app

import android.annotation.SuppressLint
import android.app.Application
import android.graphics.Bitmap
import android.hardware.camera2.CaptureRequest
import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.MeteringPoint
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.viewModelScope
import com.smartcam.engine.Coach
import com.smartcam.engine.ColorMatch
import com.smartcam.engine.ColorNote
import com.smartcam.engine.Film
import com.smartcam.engine.Frame
import com.smartcam.engine.Guidance
import com.smartcam.engine.Look
import com.smartcam.engine.Lut
import com.smartcam.engine.LookDirector
import com.smartcam.engine.OnnxCropScorer
import com.smartcam.engine.OnnxLookModel
import com.smartcam.engine.Phase
import com.smartcam.engine.Planner
import com.smartcam.engine.Principle
import com.smartcam.engine.Print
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

/** The user is telling the Real camera what a colour is: the camera [seen] it so, and it really is [real]. */
data class Picking(val seen: Int, val real: Int)

data class UiState(
    val film: Film = Film.STANDARD,
    val dateStamp: Boolean = true,
    /** Dust, dark corners and the date, to lay over the viewfinder. */
    val print: Bitmap? = null,
    val match: ColorMatch = ColorMatch(),
    val picking: Picking? = null,
    /** The live film preview does not work on this phone; photos still get developed. */
    val plainPreview: Boolean = false,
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
            film = Film.entries.find { it.name == prefs.getString("film", null) } ?: Film.STANDARD,
            dateStamp = prefs.getBoolean("date", true),
            match = ColorMatch.decode(prefs.getString("match", null)),
        )
    )
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val level = LevelSensor(app)
    private val saver = PhotoSaver(app)
    private val frames = Executors.newSingleThreadExecutor()
    private val thinking = Executors.newSingleThreadExecutor()
    private val colours = Executors.newSingleThreadExecutor()
    private val processor = FilmProcessor(app)
    private val coloursStale = AtomicBoolean()
    private val printStale = AtomicBoolean()
    @Volatile private var lut: Lut? = null
    @Volatile private var portrait = true
    @Volatile private var latest: Frame? = null
    private var shots = 1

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
        refreshColours()
        refreshPrint()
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
            val group = UseCaseGroup.Builder().addUseCase(preview).addUseCase(capture).addUseCase(analysis)
            if (!_state.value.plainPreview) group.addEffect(FilmEffect(processor) { e ->
                Log.e(TAG, "film preview", e)
                _state.update { it.copy(plainPreview = true) }
                fail("This phone cannot show the camera's look live. Your photos will still have it.")
            })
            provider.unbindAll()
            camera = provider.bindToLifecycle(owner, selector, group.build())
            this.preview = preview; this.capture = capture; this.analysis = analysis
            setRotation(rotation)
            zoomJob?.cancel()
            zoomGoal = 1f; baseZoom = 1f
            _state.update { it.copy(zoom = 1f) }
            meterForFilm()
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
        latest = frame
        if (portrait != frame.height >= frame.width) { portrait = !portrait; refreshPrint() }
        if (s.autoLook && s.film != Film.REAL) grade(frame, timeMs)
        val coach = coach
        if (coach == null || !s.coachOn || s.front || s.resting || s.picking != null) {
            if (s.guidance != null) _state.update { it.copy(guidance = null) }
            return
        }
        val zoom = info.zoomState.value ?: return
        val g = coach.onFrame(frame, timeMs, zoom.zoomRatio, zoom.maxZoomRatio, level.roll(rotationDegrees))
        _state.update { it.copy(guidance = if (it.coachOn && !it.resting && it.picking == null) g else null) }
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
                val film = _state.value.film
                d.update(frame, range.lower * step, range.upper * step, film.ev)
                if (!_state.value.autoLook || film != _state.value.film || film == Film.REAL) return@execute
                if (exposure.isExposureCompensationSupported && step > 0) {
                    val index = (d.cameraEv / step).roundToInt().coerceIn(range.lower, range.upper)
                    if (index != exposure.exposureCompensationIndex) camera?.cameraControl?.setExposureCompensationIndex(index)
                }
                // An old camera has its own colours; there, auto look only minds the exposure.
                _state.update { it.copy(look = if (film == Film.STANDARD) d.grade.copy(ev = d.cameraEv) else Look(ev = d.cameraEv)) }
                if (film == Film.STANDARD) refreshColours()
            } finally {
                lookBusy.set(false)
            }
        }
    }

    // ---- colour ----

    /** Works out the current colours afresh, off the main thread; quick repeats collapse into one. */
    private fun refreshColours() {
        if (!coloursStale.compareAndSet(false, true)) return
        colours.execute {
            coloursStale.set(false)
            val s = _state.value
            val look = if (s.autoLook) s.look.copy(ev = 0f) else Look() // the camera did the exposure
            val match = s.picking?.let { s.match.with(ColorNote(it.seen, it.real)) } ?: s.match
            val next = Lut.of(s.film, look, match)
            lut = if (s.film == Film.STANDARD && look.isNeutral()) null else next
            processor.load(s.film, next)
        }
    }

    private fun refreshPrint() {
        if (!printStale.compareAndSet(false, true)) return
        colours.execute {
            printStale.set(false)
            val s = _state.value
            val picture = if (!s.film.vintage) null else {
                val w = if (portrait) 1200 else 1600; val h = if (portrait) 1600 else 1200
                val date = if (s.dateStamp) SimpleDateFormat("yyyy.MM.dd", Locale.US).format(Date()) else null
                Bitmap.createBitmap(Print(w, h, s.film, date, shots.toLong()).argb, w, h, Bitmap.Config.ARGB_8888)
            }
            _state.update { it.copy(print = picture) }
        }
    }

    /** Sets the exposure and white balance the chosen camera would have used. */
    @OptIn(ExperimentalCamera2Interop::class)
    private fun meterForFilm() {
        val film = _state.value.film
        thinking.execute { director?.reset(film.ev) }
        val camera = camera ?: return
        val exposure = camera.cameraInfo.exposureState
        val step = exposure.exposureCompensationStep.toFloat()
        if (exposure.isExposureCompensationSupported && step > 0) {
            val range = exposure.exposureCompensationRange
            camera.cameraControl.setExposureCompensationIndex((film.ev / step).roundToInt().coerceIn(range.lower, range.upper))
        }
        val balance = if (film.daylight) CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT else CaptureRequest.CONTROL_AWB_MODE_AUTO
        Camera2CameraControl.from(camera.cameraControl).setCaptureRequestOptions(
            CaptureRequestOptions.Builder().setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, balance).build()
        )
    }

    fun choose(film: Film) {
        // Changing film halfway through developing would spoil the photo.
        if (film == _state.value.film || _state.value.saving) return
        prefs.edit().putString("film", film.name).apply()
        _state.update { it.copy(film = film, look = Look(ev = film.ev), picking = null) }
        meterForFilm(); refreshColours(); refreshPrint()
    }

    fun toggleDate() {
        val on = !_state.value.dateStamp
        prefs.edit().putBoolean("date", on).apply()
        _state.update { it.copy(dateStamp = on) }
        refreshPrint()
    }

    /** Starts matching the colour at [u], [v] (0..1 across and down the viewfinder). */
    fun pick(u: Float, v: Float) {
        val frame = latest ?: return
        val seen = frame.average(if (_state.value.front) 1 - u else u, v)
        _state.update { it.copy(picking = Picking(seen, it.match.apply(seen)), guidance = null) }
        refreshColours()
    }

    fun adjustPick(real: Int) {
        _state.update { s -> s.copy(picking = s.picking?.copy(real = real)) }
        refreshColours()
    }

    fun cancelPick() { _state.update { it.copy(picking = null) }; refreshColours(); nextShot() }

    fun savePick() {
        val p = _state.value.picking ?: return
        remember(_state.value.match.with(ColorNote(p.seen, p.real)))
        nextShot()
    }

    fun undoMatch() = remember(_state.value.match.withoutLast())
    fun resetMatch() = remember(ColorMatch())

    private fun remember(match: ColorMatch) {
        prefs.edit().putString("match", match.encode()).apply()
        _state.update { it.copy(match = match, picking = null) }
        refreshColours()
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
        meterForFilm(); refreshColours()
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
        _state.update { it.copy(saving = true) }
        capture.flashMode = if (s.flash) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF
        val file = File.createTempFile("shot", ".jpg", getApplication<Application>().cacheDir)
        val options = ImageCapture.OutputFileOptions.Builder(file).build()
        capture.takePicture(options, { it.run() }, object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(results: ImageCapture.OutputFileResults) {
                viewModelScope.launch {
                    try {
                        val uri = withContext(Dispatchers.IO) {
                            colours.submit {}.get() // let a look that was only just chosen finish
                            saver.save(file, Recipe(s.film, lut, _state.value.print, shots))
                        }
                        _state.update { it.copy(saving = false, lastPhoto = uri, resting = it.coachOn && !it.front, guidance = null) }
                        shots++ // the next frame of film has its own dust and light leaks
                        refreshPrint()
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
        colours.shutdown()
        processor.release()
    }

    private companion object {
        const val TAG = "SmartCam"
        const val STEP_MS = 16L
    }
}
