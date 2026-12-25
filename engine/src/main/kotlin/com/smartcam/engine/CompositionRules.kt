package com.smartcam.engine

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Textbook geometry for each principle, scored 0..1 for a crop of a scene. */
object CompositionRules {
    private const val GRID = 24

    fun score(principle: Principle, maps: SceneMaps, crop: Crop): Float = when (principle) {
        Principle.AUTO -> 0f
        Principle.THIRDS -> powerPoints(maps, crop, 1f / 3f)
        Principle.GOLDEN_RATIO -> powerPoints(maps, crop, 0.382f)
        Principle.SYMMETRY -> symmetry(maps, crop)
        Principle.NEGATIVE_SPACE -> negativeSpace(maps, crop)
        Principle.LEADING_LINES -> leadingLines(maps, crop)
        Principle.EMPHASIS -> emphasis(maps, crop)
        Principle.PATTERN -> pattern(maps, crop)
        Principle.BALANCE -> balance(maps, crop)
    }

    /** How much of the scene's main subject the crop's border slices through, 0..1. */
    fun cutsSubject(maps: SceneMaps, crop: Crop): Float {
        val s = sample(maps.saliency, crop)
        val strong = maps.saliency.data.max() * 0.3f
        var border = 0; var cut = 0
        for (i in s.indices) {
            val x = i % GRID; val y = i / GRID
            if (x > 0 && y > 0 && x < GRID - 1 && y < GRID - 1) continue
            border++
            if (s[i] > strong) cut++
        }
        // An eighth of the border is half of one side: as bad as it gets.
        return min(1f, 8f * cut / border)
    }

    /** Share of the scene's main subject left out of the crop, 0..1. Zero for scenes without a compact subject. */
    fun losesSubject(maps: SceneMaps, crop: Crop): Float {
        val s = maps.saliency
        val strong = s.data.max() * 0.3f
        var total = 0f; var kept = 0f; var cells = 0
        for (y in 0 until s.height) for (x in 0 until s.width) {
            val v = s[x, y]
            if (v <= strong) continue
            total += v; cells++
            val u = (x + 0.5f) / s.width - crop.left; val w = (y + 0.5f) / s.height - crop.top
            if (u in 0f..crop.size && w in 0f..crop.size) kept += v
        }
        // When a third of the picture is "the subject", it is a texture or a vista, and free to crop.
        val compact = (1f - 3f * cells / s.data.size).coerceIn(0f, 1f)
        return compact * (1f - kept / max(total, 1e-9f))
    }

    /** Samples [p] inside the crop on a GRID x GRID lattice. */
    private fun sample(p: Plane, crop: Crop) = FloatArray(GRID * GRID) { i ->
        val u = (i % GRID + 0.5f) / GRID; val v = (i / GRID + 0.5f) / GRID
        val x = ((crop.left + u * crop.size) * p.width).toInt().coerceIn(0, p.width - 1)
        val y = ((crop.top + v * crop.size) * p.height).toInt().coerceIn(0, p.height - 1)
        p[x, y]
    }

    /** Saliency inside the crop, summing to 1. */
    private fun weights(maps: SceneMaps, crop: Crop): FloatArray {
        val s = sample(maps.saliency, crop)
        val total = max(s.sum(), 1e-9f)
        for (i in s.indices) s[i] /= total
        return s
    }

    private fun centroid(w: FloatArray): Pair<Float, Float> {
        var x = 0f; var y = 0f
        for (i in w.indices) { x += w[i] * (i % GRID + 0.5f) / GRID; y += w[i] * (i / GRID + 0.5f) / GRID }
        return x to y
    }

    /** Centre of the strongest blob, which is steadier than the raw peak and sharper than the centroid. */
    private fun subject(w: FloatArray): Pair<Float, Float> {
        val peak = w.max()
        val strong = FloatArray(w.size) { if (w[it] > peak * 0.5f) w[it] else 0f }
        val total = max(strong.sum(), 1e-9f)
        for (i in strong.indices) strong[i] /= total
        return centroid(strong)
    }

    private fun powerPoints(maps: SceneMaps, crop: Crop, line: Float): Float {
        val (x, y) = subject(weights(maps, crop))
        val dx = min(abs(x - line), abs(x - (1 - line)))
        val dy = min(abs(y - line), abs(y - (1 - line)))
        fun near(d: Float) = exp(-d * d / (2 * 0.07f * 0.07f))
        // On a line is good; on an intersection of two lines is best.
        return 0.35f * max(near(dx), near(dy)) + 0.65f * near(dx) * near(dy)
    }

    private fun symmetry(maps: SceneMaps, crop: Crop): Float {
        val l = sample(maps.luma, crop); val e = sample(maps.edge, crop)
        val leftRight = max(0f, mirrorNcc(l, true)) * 0.6f + max(0f, mirrorNcc(e, true)) * 0.4f
        val topBottom = max(0f, mirrorNcc(l, false)) * 0.6f + max(0f, mirrorNcc(e, false)) * 0.4f
        return max(leftRight, topBottom)
    }

    private fun mirrorNcc(p: FloatArray, horizontal: Boolean): Float {
        val mean = p.average().toFloat()
        var cross = 0f; var power = 1e-6f
        for (y in 0 until GRID) for (x in 0 until GRID) {
            val a = p[y * GRID + x] - mean
            val b = (if (horizontal) p[y * GRID + GRID - 1 - x] else p[(GRID - 1 - y) * GRID + x]) - mean
            cross += a * b; power += a * a
        }
        return cross / power
    }

    /** Share of the frame holding 80% of the visual interest: small means one compact subject. */
    private fun spread(w: FloatArray): Float {
        val sorted = w.sortedArrayDescending()
        var sum = 0f; var n = 0
        while (sum < 0.8f && n < sorted.size) sum += sorted[n++]
        return n.toFloat() / w.size
    }

    private fun negativeSpace(maps: SceneMaps, crop: Crop): Float {
        val e = sample(maps.edge, crop)
        val quiet = e.count { it < 0.02f }.toFloat() / e.size
        val room = 1f - min(1f, abs(quiet - 0.78f) / 0.78f)
        val compact = 1f - min(1f, spread(weights(maps, crop)) / 0.6f)
        return 0.6f * room + 0.4f * compact
    }

    private fun emphasis(maps: SceneMaps, crop: Crop): Float {
        val w = weights(maps, crop)
        val sp = spread(w)
        val size = exp(-(sp - 0.22f) * (sp - 0.22f) / (2 * 0.14f * 0.14f))
        var border = 0f
        for (i in w.indices) {
            val x = i % GRID; val y = i / GRID
            if (x < 2 || y < 2 || x >= GRID - 2 || y >= GRID - 2) border += w[i]
        }
        // A subject that touches the border is being cut off.
        return size * (1f - min(1f, border * 2f)) * 0.7f + (1f - min(1f, border * 2f)) * 0.3f
    }

    private fun balance(maps: SceneMaps, crop: Crop): Float {
        val (x, y) = centroid(weights(maps, crop))
        val torque = sqrt((x - 0.5f) * (x - 0.5f) + 0.4f * (y - 0.5f) * (y - 0.5f))
        return exp(-torque * torque / (2 * 0.06f * 0.06f))
    }

    private fun pattern(maps: SceneMaps, crop: Crop): Float {
        val e = sample(maps.edge, crop)
        val cells = 4; val step = GRID / cells
        val energy = FloatArray(cells * cells)
        for (i in e.indices) energy[(i / GRID / step) * cells + (i % GRID) / step] += e[i] / (step * step)
        val mean = energy.average().toFloat()
        val sd = sqrt(energy.map { (it - mean) * (it - mean) }.average()).toFloat()
        return min(1f, mean / 0.06f) * exp(-1.2f * sd / max(mean, 1e-4f))
    }

    /** Strong diagonal edges whose extensions pass through the subject, as a road to a mountain does. */
    private fun leadingLines(maps: SceneMaps, crop: Crop): Float {
        val gx = sample(maps.gx, crop); val gy = sample(maps.gy, crop)
        val (sx, sy) = subject(weights(maps, crop))
        var hit = 0f; var total = 0f
        for (i in gx.indices) {
            val m = sqrt(gx[i] * gx[i] + gy[i] * gy[i])
            if (m < 0.025f) continue
            val nx = gx[i] / m; val ny = gy[i] / m
            val x = (i % GRID + 0.5f) / GRID - sx; val y = (i / GRID + 0.5f) / GRID - sy
            val far = sqrt(x * x + y * y)
            if (far < 0.12f) continue
            total += m
            // The gradient is normal to the edge, so this is the subject's distance from the edge's line.
            val miss = abs(nx * x + ny * y)
            val diagonal = 4f * nx * nx * ny * ny
            hit += m * exp(-miss * miss / (2 * 0.06f * 0.06f)) * (0.3f + 0.7f * diagonal) * min(1f, far / 0.4f)
        }
        return if (total < 0.2f) 0f else min(1f, 2.5f * hit / total)
    }
}
