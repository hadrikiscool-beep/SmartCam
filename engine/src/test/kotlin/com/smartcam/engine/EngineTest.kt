package com.smartcam.engine

import org.junit.Assert.*
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/** A big still scene, and a phone that looks at a window of it. */
class World(val scene: Frame, var x: Float, var y: Float, val fov: Float = 0.6f, private val viewW: Int = 320, private val viewH: Int = 240) {
    var zoom = 1f
    private val noise = Random(1)

    /** [x], [y] is the view centre in pixels; the unzoomed view covers [fov] of the scene's width. */
    fun view(): Frame {
        val w = scene.width * fov / zoom; val h = w * viewH / viewW
        return Frame(viewW, viewH, IntArray(viewW * viewH) { i ->
            val fx = (x + ((i % viewW + 0.5f) / viewW - 0.5f) * w).coerceIn(0f, scene.width - 1f)
            val fy = (y + ((i / viewW + 0.5f) / viewH - 0.5f) * h).coerceIn(0f, scene.height - 1f)
            val c = scene.rgb[fy.toInt() * scene.width + fx.toInt()]
            val n = noise.nextInt(9) - 4
            fun ch(s: Int) = ((c shr s and 255) + n).coerceIn(0, 255) shl s
            ch(16) or ch(8) or ch(0)
        })
    }

    fun turn(dx: Float, dy: Float) {
        val w = scene.width * fov / zoom
        x += dx * w; y += dy * w * viewH / viewW
    }
}

/** Blobs of colour at many sizes: easy to track, nothing to recognise. */
fun blobScene(w: Int = 1200, h: Int = 900, seed: Long = 3): Frame {
    val r = Random(seed); val px = IntArray(w * h) { 0x7090B0 }
    repeat(140) {
        val cx = r.nextInt(w); val cy = r.nextInt(h); val rad = 10 + r.nextInt(70); val c = r.nextInt(0xFFFFFF)
        for (y in maxOf(0, cy - rad) until min(h, cy + rad)) for (x in maxOf(0, cx - rad) until min(w, cx + rad))
            if ((x - cx) * (x - cx) + (y - cy) * (y - cy) < rad * rad) px[y * w + x] = c
    }
    return Frame(w, h, px)
}

/** Prefers whatever crop is closest to a fixed point of the first view. */
class FixedScorer(private val want: Crop) : CropScorer {
    override fun score(frame: Frame, crops: List<Crop>) = crops.map {
        NetScore(-20f * (abs(it.cx - want.cx) + abs(it.cy - want.cy) + abs(it.size - want.size)), FloatArray(Principle.HEADS))
    }
}

class EngineTest {
    @Test fun trackerFollowsPanAndZoom() {
        val world = World(blobScene(), 600f, 450f)
        val t = MotionTracker()
        t.start(world.view().toLuma(80, 60), 1f)
        val r = Random(5)
        repeat(60) {
            world.turn(0.008f + (r.nextFloat() - 0.5f) * 0.01f, -0.004f + (r.nextFloat() - 0.5f) * 0.01f)
            if (it > 30) world.zoom *= 1.015f
            t.update(world.view().toLuma(80, 60), world.zoom)
            assertTrue("lost at frame $it (${t.confidence})", t.tracked)
        }
        // The scene point first seen at the centre is now displaced against the camera's motion.
        val w = 1200 * 0.6f / world.zoom
        assertEquals((600f - world.x) / w, t.dx, 0.02f)
        assertEquals((450f - world.y) / (w * 0.75f), t.dy, 0.02f)
        assertEquals(world.zoom, t.scale, 0.001f)
    }

    @Test fun trackerReportsLossOnNewScene() {
        val t = MotionTracker()
        t.start(World(blobScene(seed = 3), 600f, 450f).view().toLuma(80, 60), 1f)
        t.update(World(blobScene(seed = 99), 600f, 450f).view().toLuma(80, 60), 1f)
        assertFalse(t.tracked)
    }

    private fun run(want: Crop, roll: (Int) -> Float? = { 0f }, obey: Boolean = true, planDelay: Int = 6, frames: Int = 600): Pair<List<Guidance>, World> {
        val world = World(blobScene(), 600f, 450f)
        val queue = ArrayDeque<Pair<Int, Runnable>>()
        var n = 0
        val coach = Coach(Planner(FixedScorer(want))) { queue += (n + planDelay) to it }
        val seen = ArrayList<Guidance>()
        var target = 1f
        while (n < frames) {
            while (queue.isNotEmpty() && queue.first().first <= n) queue.removeFirst().second.run()
            val g = coach.onFrame(world.view(), n * 33L, world.zoom, 8f, roll(n))
            seen += g
            g.zoomTo?.let { target = it }
            world.zoom += (target - world.zoom).coerceIn(-0.04f, 0.04f)
            if (obey && (g.phase == Phase.MOVE || g.phase == Phase.REFINE)) {
                fun hand(d: Float) = (d * 0.2f).coerceIn(-0.012f, 0.012f)
                world.turn(hand(g.dx), hand(g.dy))
            }
            n++
            if (g.phase == Phase.PERFECT && world.zoom == target) break
        }
        return seen to world
    }

    @Test fun coachLeadsLeftThenChecksThenZoomsThenPerfect() {
        val (seen, world) = run(Crop(0.25f, 0.5f, 0.5f))
        val phases = seen.map { it.phase }.fold(listOf<Phase>()) { a, p -> if (a.lastOrNull() == p) a else a + p }
        assertEquals(listOf(Phase.SCANNING, Phase.MOVE, Phase.ARRIVED, Phase.ZOOMING, Phase.REFINE, Phase.PERFECT), phases)
        assertEquals(Direction.LEFT, seen.first { it.phase == Phase.MOVE }.direction)
        assertEquals("Move left", seen.first { it.phase == Phase.MOVE }.message)
        // Ends at the wanted window: a quarter view to the left and 2x closer.
        assertEquals(600f - 0.25f * 720f, world.x, 0.04f * 720f)
        assertEquals(450f, world.y, 0.04f * 540f)
        assertEquals(2f, world.zoom, 0.06f)
    }

    @Test fun coachKeepsAskingWhileUserStandsStill() {
        val (seen, _) = run(Crop(0.75f, 0.75f, 0.5f), obey = false, frames = 200)
        assertEquals(Phase.MOVE, seen.last().phase)
        assertEquals(Direction.DOWN_RIGHT, seen.last().direction)
    }

    @Test fun coachAsksForLevelBeforePerfect() {
        // The scorer wants the full view, so there is no zoom; the phone hangs 6 degrees clockwise at first.
        val (seen, _) = run(Crop.FULL, roll = { if (it < 90) 6f else 0f })
        val ask = seen.first { it.rotate != 0f }
        assertEquals("Rotate counter-clockwise", ask.message)
        assertTrue(seen.none { it.phase == Phase.ZOOMING })
        assertTrue(seen.indexOfFirst { it.phase == Phase.PERFECT } >= 90)
    }

    @Test fun rulesPreferTheirOwnPrinciple() {
        fun scene(paint: (Int, Int) -> Int) = SceneMaps(Frame(320, 240, IntArray(320 * 240) { paint(it % 320, it / 320) }))
        fun dot(cx: Int, cy: Int, r: Int) = scene { x, y -> if (hypot((x - cx).toFloat(), (y - cy).toFloat()) < r) 0xD03020 else 0x90B8D0 }
        fun s(p: Principle, m: SceneMaps) = CompositionRules.score(p, m, Crop.FULL)
        val centred = dot(160, 120, 25); val third = dot(107, 80, 25); val corner = dot(10, 10, 25)
        val checks = scene { x, y -> if ((x / 20 + y / 20) % 2 == 0) 0x202020 else 0xE0E0E0 }
        assertTrue(s(Principle.THIRDS, third) > s(Principle.THIRDS, centred) + 0.3f)
        assertTrue(s(Principle.SYMMETRY, centred) > s(Principle.SYMMETRY, third) + 0.3f)
        assertTrue(s(Principle.BALANCE, centred) > s(Principle.BALANCE, third) + 0.3f)
        assertTrue(s(Principle.EMPHASIS, centred) > s(Principle.EMPHASIS, corner) + 0.2f)
        assertTrue(s(Principle.NEGATIVE_SPACE, third) > s(Principle.NEGATIVE_SPACE, checks) + 0.3f)
        assertTrue(s(Principle.PATTERN, checks) > s(Principle.PATTERN, third) + 0.3f)
        // A road converging on a small sun, against flat bands that lead nowhere.
        val road = scene { x, y ->
            val d = y - 80
            if (hypot((x - 160).toFloat(), (y - 80).toFloat()) < 9) 0xFFE040
            else if (d > 0 && abs(x - 160) < d) 0x404040 else 0x90A890
        }
        val bands = scene { _, y -> if (y / 40 % 2 == 0) 0x404040 else 0x90A890 }
        assertTrue(s(Principle.LEADING_LINES, road) > s(Principle.LEADING_LINES, bands) + 0.2f)
    }

    @Test fun framingKeepsTheSubjectWhole() {
        val maps = SceneMaps(Frame(320, 240, IntArray(320 * 240) { if (hypot(it % 320 - 100f, it / 320 - 120f) < 25) 0xD03020 else 0x90B8D0 }))
        val whole = Crop(0.35f, 0.5f, 0.6f); val gone = Crop(0.75f, 0.5f, 0.5f); val sliced = Crop(0.62f, 0.5f, 0.6f)
        assertTrue(CompositionRules.losesSubject(maps, gone) > 0.7f)
        assertTrue(CompositionRules.losesSubject(maps, whole) < 0.05f)
        assertTrue(CompositionRules.cutsSubject(maps, sliced) > 0.3f)
        assertEquals(0f, CompositionRules.cutsSubject(maps, whole), 0f)
    }

    @Test fun autoExposureConvergesInsteadOfHunting() {
        // The scene needs +1 stop; the camera applies whatever was asked for last.
        var applied = 0f
        val director = LookDirector { Look(ev = 1f - applied) }
        val frame = Frame(4, 4, IntArray(16))
        val history = List(30) { director.update(frame, -2f, 2f); applied = director.cameraEv; applied }
        assertEquals(1f, history.last(), 0.13f)
        assertTrue("overshoot", history.all { it <= 1.05f })
    }

    @Test fun neutralLookChangesNothing() {
        assertEquals(0x3C78B4, Look().apply(0x3C78B4))
        assertTrue(Look(ev = 1f).apply(0x404040) and 255 > 0x40)
    }
}
