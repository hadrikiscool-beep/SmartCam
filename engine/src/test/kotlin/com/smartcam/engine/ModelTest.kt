package com.smartcam.engine

import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.Random
import java.util.concurrent.Executor
import javax.imageio.ImageIO
import kotlin.math.abs

/** Runs the models that ship in the app. */
class ModelTest {
    private fun asset(name: String) = File(System.getProperty("models"), name).readBytes()
    private val scorer = OnnxCropScorer(asset("composition.onnx"))
    private val look = OnnxLookModel(asset("look.onnx"))

    @Test fun modelsLoadAndGiveUsableNumbers() {
        val frame = World(blobScene(), 600f, 450f).view()
        val scores = scorer.score(frame, listOf(Crop.FULL, Crop(0.4f, 0.4f, 0.5f)))
        assertTrue(scores.all { s -> s.quality.isFinite() && s.principles.size == Principle.HEADS && s.principles.all { it.isFinite() } })
        for (p in Principle.entries) Planner(scorer).survey(frame, p)
    }

    @Test fun autoLookBrightensDarkAndDarkensBright() {
        val scene = World(blobScene(), 600f, 450f).view()
        fun at(ev: Float) = look.suggest(Frame(scene.width, scene.height, IntArray(scene.rgb.size) { Look(ev = ev).apply(scene.rgb[it]) })).ev
        assertTrue("dark ${at(-2f)} normal ${at(0f)} bright ${at(1.5f)}", at(-2f) > at(0f) + 0.3f && at(0f) > at(1.5f) + 0.3f)
    }

    /**
     * gradle :engine:test -Pscenes=/folder/of/photos
     * An obedient user follows the coach around each photo; the result has to beat random framings.
     */
    @Test fun coachImprovesRealScenes() {
        val folder = System.getProperty("scenes")
        assumeTrue("no -Pscenes folder", folder != null)
        val files = File(folder!!).listFiles { f -> f.extension == "jpg" }!!.sorted()
        val picks = Principle.entries
        var perfect = 0; var wide = 0; var better = 0f; var ruleBetter = 0f; var ruled = 0; val seconds = ArrayList<Float>(); val zooms = ArrayList<Float>()
        val random = Random(7)
        files.forEachIndexed { i, file ->
            val img = ImageIO.read(file)
            val scene = Frame(img.width, img.height, img.getRGB(0, 0, img.width, img.height, null, 0, img.width))
            val fov = 0.7f
            val slack = 1 - fov
            val halfH = fov * img.width * 0.75f / 2
            val world = World(
                scene, img.width * (0.5f + (random.nextFloat() - 0.5f) * slack),
                (halfH + random.nextFloat() * maxOf(0f, img.height - 2 * halfH)), fov,
            )
            val startX = world.x; val startY = world.y
            val wanted = picks[i % picks.size]
            val first = world.view()
            val coach = Coach(Planner(scorer), Executor { it.run() })
            coach.restart(wanted)
            var goal = 1f; var n = 0; var last: Guidance
            var used = wanted
            do {
                last = coach.onFrame(world.view(), n * 33L, world.zoom, 8f, 0f)
                last.zoomTo?.let { goal = it }
                world.zoom += (goal - world.zoom).coerceIn(-0.03f, 0.03f)
                if (last.phase == Phase.MOVE || last.phase == Phase.REFINE) {
                    fun hand(d: Float) = (d * 0.15f).coerceIn(-0.01f, 0.01f) + (random.nextGaussian() * 0.0015).toFloat()
                    world.turn(hand(last.dx), hand(last.dy))
                }
                used = last.principle
                n++
            } while (n < 900 && !(last.phase == Phase.PERFECT && abs(world.zoom - goal) < 1e-3f))
            val final = world.view()
            // Fair opponents: what someone would get by zooming the same amount somewhere at random.
            val others = List(20) {
                val s = 1 / world.zoom; val w = fov * img.width; val room = (1 - s) * w
                World(scene, startX + (random.nextFloat() - 0.5f) * room, startY + (random.nextFloat() - 0.5f) * room * 0.75f, fov)
                    .also { it.zoom = world.zoom }.view()
            }
            fun q(f: Frame) = scorer.score(f, listOf(Crop.FULL))[0].quality
            fun rule(f: Frame) = CompositionRules.score(used, SceneMaps(f), Crop.FULL)
            if (last.phase == Phase.PERFECT) perfect++
            if (world.zoom < 1.05f) wide++ else {
                better += others.count { q(final) > q(it) } / 20f
                if (used != Principle.AUTO) { ruled++; ruleBetter += others.count { rule(final) > rule(it) } / 20f }
            }
            seconds += n * 0.033f; zooms += world.zoom
            System.getProperty("shots")?.let { out ->
                val both = java.awt.image.BufferedImage(650, 240, java.awt.image.BufferedImage.TYPE_INT_RGB)
                both.setRGB(0, 0, 320, 240, first.rgb, 0, 320); both.setRGB(330, 0, 320, 240, final.rgb, 0, 320)
                ImageIO.write(both, "png", File(out, "%03d_%s.png".format(i, wanted.name)))
            }
        }
        val zoomed = files.size - wide
        println("scenes ${files.size}: perfect $perfect, left unzoomed $wide")
        println("beats random framing at the same zoom: network ${better / zoomed}, principle geometry ${ruleBetter / ruled}")
        println("median ${seconds.sorted()[files.size / 2]} s, median zoom ${zooms.sorted()[files.size / 2]}")
        assertTrue(perfect >= files.size * 0.9)
        assertTrue(better / zoomed > 0.6f && ruleBetter / ruled > 0.6f)
    }
}
