package com.smartcam.engine

import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.sqrt

enum class Phase { SCANNING, MOVE, ARRIVED, ZOOMING, REFINE, PERFECT }

enum class Direction(val label: String) {
    LEFT("left"), RIGHT("right"), UP("up"), DOWN("down"),
    UP_LEFT("up and left"), UP_RIGHT("up and right"), DOWN_LEFT("down and left"), DOWN_RIGHT("down and right"),
}

/** Everything the screen needs to draw one frame of coaching. */
data class Guidance(
    val phase: Phase,
    val message: String,
    /** Where the phone should turn, in view widths and heights; zero when there is nowhere to go. */
    val dx: Float = 0f,
    val dy: Float = 0f,
    val direction: Direction? = null,
    /** The framing being aimed for, in the current view. */
    val target: Crop? = null,
    /** Degrees the phone must rotate to be level (positive: clockwise), or 0. */
    val rotate: Float = 0f,
    /** Zoom ratio the camera should be animating to. */
    val zoomTo: Float? = null,
    val principle: Principle = Principle.AUTO,
    val score: Int? = null,
)

/**
 * Walks the user from "pointing roughly at it" to "perfect":
 * scan, arrow, check mark, zoom, fine adjustment, done.
 *
 * Call [onFrame] for every analysed frame, from one thread. Planning runs on [background] so
 * tracking never stalls; the phone may move meanwhile, which the tracker accounts for.
 */
class Coach(private val planner: Planner, private val background: Executor) {
    private val tracker = MotionTracker()
    private var phase = Phase.SCANNING
    private var principle = Principle.AUTO
    private var baseZoom = 1f
    private var plan: Plan? = null
    private var refined = false
    private var zoomTo: Float? = null
    private var since = 0L        // when the current phase began
    private var steadySince = -1L // when the current "hold it there" began
    private var lostSince = -1L
    private var fresh = true
    private var pending: AtomicReference<Result<Plan>?>? = null
    private var reset: Reset? = null

    private class Reset(val principle: Principle, val baseZoom: Float)

    /** Starts over. [baseZoom] is the zoom the scene is surveyed from. Safe from any thread. */
    @Synchronized fun restart(principle: Principle, baseZoom: Float = 1f) { reset = Reset(principle, baseZoom) }

    @Synchronized private fun takeReset() = reset.also { reset = null }

    /**
     * @param zoom the zoom ratio the frame was taken at
     * @param maxZoom the largest ratio the camera allows
     * @param roll degrees the phone is rotated clockwise from level, or null when pointing up or down
     */
    fun onFrame(frame: Frame, timeMs: Long, zoom: Float, maxZoom: Float, roll: Float?): Guidance {
        takeReset()?.let { principle = it.principle; baseZoom = it.baseZoom; rescan(timeMs) }
        val portrait = frame.height >= frame.width
        val view = if (portrait) frame.toLuma(SHORT, LONG) else frame.toLuma(LONG, SHORT)
        if (fresh) { tracker.start(view, zoom); fresh = false; since = timeMs } else tracker.update(view, zoom)

        if (tracker.tracked) lostSince = -1L
        else if (lostSince < 0) lostSince = timeMs
        // A long loss means a different scene; mid-zoom the picture is allowed to be a mess.
        if (phase != Phase.SCANNING && phase != Phase.ZOOMING && lostSince >= 0 && timeMs - lostSince > LOST_MS) {
            rescan(timeMs); tracker.start(view, zoom); fresh = false
        }

        return when (phase) {
            Phase.SCANNING -> scan(frame, view, timeMs, zoom)
            Phase.MOVE -> move(timeMs)
            Phase.ARRIVED -> arrived(timeMs, zoom, maxZoom)
            Phase.ZOOMING -> zooming(frame, view, timeMs, zoom)
            Phase.REFINE -> refine(timeMs, zoom, maxZoom, roll)
            Phase.PERFECT -> perfect(timeMs, roll)
        }
    }

    private fun enter(next: Phase, timeMs: Long) { phase = next; since = timeMs; steadySince = -1L }

    private fun rescan(timeMs: Long) {
        plan = null; pending = null; refined = false; fresh = true; lostSince = -1L
        zoomTo = baseZoom
        enter(Phase.SCANNING, timeMs)
    }

    /** Where the target's centre is relative to the view's centre. */
    private fun offset(): Pair<Float, Float> {
        val c = plan!!.crop
        return (tracker.scale * (c.cx - 0.5f) + tracker.dx) to (tracker.scale * (c.cy - 0.5f) + tracker.dy)
    }

    private fun held(ok: Boolean, timeMs: Long, needMs: Long): Boolean {
        if (!ok) { steadySince = -1L; return false }
        if (steadySince < 0) steadySince = timeMs
        return timeMs - steadySince >= needMs
    }

    private fun startPlanning(frame: Frame, view: Plane, zoom: Float, work: () -> Plan) {
        tracker.start(view, zoom)
        val box = AtomicReference<Result<Plan>?>()
        pending = box
        background.execute { box.set(runCatching(work)) }
    }

    /** The finished plan, or null while it is still being worked out. */
    private fun finishedPlan(): Plan? {
        val result = pending?.get() ?: return null
        pending = null
        return result.getOrThrow()
    }

    private fun scan(frame: Frame, view: Plane, timeMs: Long, zoom: Float): Guidance {
        val atBase = abs(zoom / baseZoom - 1f) < 0.03f || timeMs - since > ZOOM_TIMEOUT_MS
        if (pending == null) {
            val calm = atBase && tracker.tracked && tracker.speed < 0.02f
            // A flat scene never tracks, so do not wait for calm forever.
            if (held(calm, timeMs, 250) || (atBase && timeMs - since > 4000)) {
                val wanted = principle
                startPlanning(frame, view, zoom) { planner.survey(frame, wanted) }
            }
        }
        val done = finishedPlan()
        if (done != null) {
            plan = done; refined = false; zoomTo = null
            enter(Phase.MOVE, timeMs)
            return move(timeMs)
        }
        val text = if (pending == null && !tracker.tracked) "Hold steady" else "Looking for the best shot"
        return Guidance(phase, text, principle = principle, zoomTo = zoomTo)
    }

    private fun guide(message: (Direction) -> String, idle: String, rotate: Float = 0f): Guidance {
        val p = plan!!
        val (x, y) = offset()
        val dir = direction(x, y)
        return Guidance(
            phase, if (dir != null) message(dir) else idle, x, y, dir,
            Crop(0.5f + x, 0.5f + y, p.crop.size * tracker.scale), rotate, null, p.principle, p.score,
        )
    }

    private fun move(timeMs: Long): Guidance {
        val (x, y) = offset()
        if (held(tracker.tracked && sqrt(x * x + y * y) < ARRIVE, timeMs, 200)) {
            enter(Phase.ARRIVED, timeMs)
            return guide({ "Got it" }, "Got it").copy(direction = null)
        }
        // The target can end up well outside the view if the user turns the wrong way.
        if (abs(x) > 1.2f || abs(y) > 1.2f) rescan(timeMs).also { return Guidance(phase, "Looking for the best shot", principle = principle, zoomTo = zoomTo) }
        return guide({ "Move ${it.label}" }, "Hold it there")
    }

    private fun arrived(timeMs: Long, zoom: Float, maxZoom: Float): Guidance {
        val size = plan!!.crop.size
        if (timeMs - since >= CHECK_MS) {
            if (size > 0.95f) {
                // Already framed at this zoom: nothing to zoom into, just finish the angle.
                refined = true
                enter(Phase.REFINE, timeMs)
            } else {
                zoomTo = (zoom / size * Planner.REFINE_SIZE).coerceIn(zoom, maxZoom)
                enter(Phase.ZOOMING, timeMs)
            }
        }
        return guide({ "Got it" }, "Got it").copy(direction = null, zoomTo = if (phase == Phase.ZOOMING) zoomTo else null)
    }

    private fun zooming(frame: Frame, view: Plane, timeMs: Long, zoom: Float): Guidance {
        if (pending == null) {
            val arrived = abs(zoom / zoomTo!! - 1f) < 0.02f || timeMs - since > ZOOM_TIMEOUT_MS
            if (held(arrived, timeMs, 200)) {
                val wanted = plan!!.principle
                startPlanning(frame, view, zoom) { planner.refine(frame, wanted) }
            }
        }
        finishedPlan()?.let {
            plan = it; refined = true
            zoomTo = null
            enter(Phase.REFINE, timeMs)
        }
        return Guidance(phase, "Zooming in", zoomTo = zoomTo, principle = plan!!.principle, score = plan!!.score)
    }

    private fun tilt(roll: Float?) = if (roll != null && abs(roll) > LEVEL && abs(roll) < 20f) -roll else 0f

    private fun refine(timeMs: Long, zoom: Float, maxZoom: Float, roll: Float?): Guidance {
        val (x, y) = offset()
        val centred = tracker.tracked && sqrt(x * x + y * y) < FINE
        val rotate = tilt(roll)
        if (held(centred && rotate == 0f, timeMs, 300)) {
            enter(Phase.PERFECT, timeMs)
            val size = plan!!.crop.size * tracker.scale
            zoomTo = if (size < 0.97f) (zoom / size).coerceAtMost(maxZoom) else null
            return perfect(timeMs, roll)
        }
        if (centred && rotate != 0f) {
            return guide({ "" }, "").copy(message = if (rotate > 0) "Rotate clockwise" else "Rotate counter-clockwise", direction = null, rotate = rotate)
        }
        return guide({ "A little ${it.label}" }, "Hold it there", rotate)
    }

    private fun perfect(timeMs: Long, roll: Float?): Guidance {
        val (x, y) = offset()
        if (tracker.tracked && sqrt(x * x + y * y) > DRIFT) {
            zoomTo = null
            enter(Phase.REFINE, timeMs)
            return guide({ "A little ${it.label}" }, "Hold it there", tilt(roll))
        }
        return guide({ "Perfect" }, "Perfect").copy(direction = null, zoomTo = zoomTo)
    }

    companion object {
        private const val SHORT = 60
        private const val LONG = 80
        const val ARRIVE = 0.04f
        const val FINE = 0.018f
        private const val DRIFT = 0.06f
        private const val LEVEL = 1.5f
        const val CHECK_MS = 700L
        private const val LOST_MS = 1200L
        private const val ZOOM_TIMEOUT_MS = 2500L

        fun direction(x: Float, y: Float): Direction? {
            val ax = abs(x); val ay = abs(y)
            if (sqrt(x * x + y * y) < FINE) return null
            // Name both axes only when they matter about equally.
            val h = ax > ay * 0.45f; val v = ay > ax * 0.45f
            return when {
                h && v -> if (y < 0) (if (x < 0) Direction.UP_LEFT else Direction.UP_RIGHT)
                          else (if (x < 0) Direction.DOWN_LEFT else Direction.DOWN_RIGHT)
                h -> if (x < 0) Direction.LEFT else Direction.RIGHT
                else -> if (y < 0) Direction.UP else Direction.DOWN
            }
        }
    }
}
