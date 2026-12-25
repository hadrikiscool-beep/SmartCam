package com.smartcam.engine

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Follows a point of the scene while the phone pans and zooms.
 *
 * After [start], a point p of the starting view appears at `0.5 + scale * (p - 0.5) + shift`
 * in the latest view. Each frame is matched to a key frame rather than to the previous frame,
 * so holding still does not accumulate drift.
 */
class MotionTracker {
    var scale = 1f; private set
    var dx = 0f; private set
    var dy = 0f; private set
    /** Correlation with the key frame, -1..1. Low means blur, a flat scene, or a different scene. */
    var confidence = 1f; private set
    /** View widths moved since the previous frame. */
    var speed = 0f; private set

    val tracked get() = confidence > MIN_CONFIDENCE

    private var key: Plane? = null
    private var keyZoom = 1f
    private var keyScale = 1f
    private var keyDx = 0f
    private var keyDy = 0f
    private var sx = 0f // shift since the key frame, in pixels
    private var sy = 0f
    private var vx = 0f
    private var vy = 0f

    fun start(view: Plane, zoom: Float) {
        scale = 1f; dx = 0f; dy = 0f; confidence = 1f; speed = 0f; vx = 0f; vy = 0f
        rekey(view, zoom)
    }

    private fun rekey(view: Plane, zoom: Float) {
        key = view; keyZoom = zoom; keyScale = scale; keyDx = dx; keyDy = dy; sx = 0f; sy = 0f
    }

    fun update(view: Plane, zoom: Float) {
        val k = key
        if (k == null || k.width != view.width || k.height != view.height) return start(view, zoom)
        val r = zoom / keyZoom
        val ref = if (abs(r - 1f) < 0.002f) k else rescale(k, r)

        // Coarse search around where the phone was heading, then refine at finer levels.
        val c4 = shrink(shrink(view)); val r4 = shrink(shrink(ref))
        val wide = if (tracked) 6 else 9
        var bx = Math.round((sx + vx) / 4); var by = Math.round((sy + vy) / 4)
        var best = search(r4, c4, bx, by, wide)
        bx = best[0]; by = best[1]
        val c2 = shrink(view); val r2 = shrink(ref)
        best = search(r2, c2, bx * 2, by * 2, 2)
        best = search(ref, view, best[0] * 2, best[1] * 2, 2)
        bx = best[0]; by = best[1]
        val ncc = ncc(ref, view, bx, by)
        confidence = ncc
        if (!tracked) { vx = 0f; vy = 0f; return }

        val fx = bx + peak(ncc(ref, view, bx - 1, by), ncc, ncc(ref, view, bx + 1, by))
        val fy = by + peak(ncc(ref, view, bx, by - 1), ncc, ncc(ref, view, bx, by + 1))
        vx = fx - sx; vy = fy - sy
        speed = sqrt((vx / view.width) * (vx / view.width) + (vy / view.height) * (vy / view.height))
        sx = fx; sy = fy
        scale = keyScale * r
        dx = keyDx * r + fx / view.width
        dy = keyDy * r + fy / view.height
        val far = maxOf(abs(fx) / view.width, abs(fy) / view.height)
        if (far > 0.2f || r > 1.25f || r < 0.8f) rekey(view, zoom)
    }

    private fun peak(a: Float, b: Float, c: Float): Float {
        val d = a - 2 * b + c
        return if (d < -1e-6f) (0.5f * (a - c) / d).coerceIn(-0.5f, 0.5f) else 0f
    }

    private fun search(a: Plane, b: Plane, x0: Int, y0: Int, radius: Int): IntArray {
        var top = -2f; val out = intArrayOf(x0, y0)
        for (y in y0 - radius..y0 + radius) for (x in x0 - radius..x0 + radius) {
            val v = ncc(a, b, x, y)
            if (v > top) { top = v; out[0] = x; out[1] = y }
        }
        return out
    }

    /** Normalised correlation of a(x, y) with b(x + sx, y + sy), so exposure changes do not matter. */
    private fun ncc(a: Plane, b: Plane, sx: Int, sy: Int): Float {
        val x0 = maxOf(0, -sx); val x1 = minOf(a.width, a.width - sx)
        val y0 = maxOf(0, -sy); val y1 = minOf(a.height, a.height - sy)
        val n = (x1 - x0) * (y1 - y0)
        if (x1 <= x0 || y1 <= y0 || n < a.width * a.height * 0.35f) return -1f
        var sa = 0f; var sb = 0f; var saa = 0f; var sbb = 0f; var sab = 0f
        for (y in y0 until y1) {
            val ia = y * a.width; val ib = (y + sy) * b.width + sx
            for (x in x0 until x1) {
                val p = a.data[ia + x]; val q = b.data[ib + x]
                sa += p; sb += q; saa += p * p; sbb += q * q; sab += p * q
            }
        }
        val va = saa - sa * sa / n; val vb = sbb - sb * sb / n
        if (va < n * 2e-5f || vb < n * 2e-5f) return -1f // nothing to lock on to
        return (sab - sa * sb / n) / sqrt(va * vb)
    }

    private fun shrink(p: Plane): Plane {
        val out = Plane(p.width / 2, p.height / 2)
        for (y in 0 until out.height) for (x in 0 until out.width) {
            out[x, y] = (p[2 * x, 2 * y] + p[2 * x + 1, 2 * y] + p[2 * x, 2 * y + 1] + p[2 * x + 1, 2 * y + 1]) / 4
        }
        return out
    }

    private fun rescale(p: Plane, r: Float): Plane {
        val out = Plane(p.width, p.height)
        val mx = (p.width - 1) / 2f; val my = (p.height - 1) / 2f
        for (y in 0 until p.height) for (x in 0 until p.width) {
            val fx = (mx + (x - mx) / r).coerceIn(0f, p.width - 1f)
            val fy = (my + (y - my) / r).coerceIn(0f, p.height - 1f)
            val ix = fx.toInt(); val iy = fy.toInt()
            val jx = minOf(ix + 1, p.width - 1); val jy = minOf(iy + 1, p.height - 1)
            val wx = fx - ix; val wy = fy - iy
            out[x, y] = (p[ix, iy] * (1 - wx) + p[jx, iy] * wx) * (1 - wy) + (p[ix, jy] * (1 - wx) + p[jx, jy] * wx) * wy
        }
        return out
    }

    private companion object { const val MIN_CONFIDENCE = 0.5f }
}
