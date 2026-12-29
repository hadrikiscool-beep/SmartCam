package com.smartcam.engine

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import java.util.Random

/**
 * Develops a saved photo. The viewfinder does the same on the GPU in assets/film.frag; the two are
 * compared by tools/shader_check.py. Nothing here depends on which way up the picture is, because
 * the camera delivers it sideways; dust, leaks, dark corners and the date are on the [Print].
 *
 * @param glow the picture's [glowMap]
 * @param seed picks the grain
 */
class Darkroom(private val film: Film, private val lut: Lut, private val width: Int, private val height: Int, private val glow: Plane3?, private val seed: Int) {
    /** Rows above and below that a row needs, for colour fringing. */
    val margin = if (film.fringe > 0) (film.fringe * max(width, height)).toInt() + 2 else 0

    /**
     * Develops rows [y0] until [y1]. [src] holds rows starting at [srcY0], including the margin where
     * the picture has one; [out] receives just the rows asked for.
     */
    fun develop(src: IntArray, srcY0: Int, out: IntArray, y0: Int, y1: Int) {
        val srcRows = src.size / width
        val c = FloatArray(3); val g = FloatArray(3)
        val grid = GRAIN_ACROSS / max(width, height).toFloat()
        for (y in y0 until y1) for (x in 0 until width) {
            val row = (y - srcY0) * width
            val p = src[row + x]
            var r = (p shr 16 and 255) / 255f; val gr = (p shr 8 and 255) / 255f; var b = (p and 255) / 255f
            if (film.fringe > 0) {
                val dx = x + 0.5f - width / 2f; val dy = y + 0.5f - height / 2f
                val k = 2 * film.fringe
                fun at(s: Float, shift: Int): Float {
                    val fx = (x + dx * s).coerceIn(0f, width - 1f)
                    val fy = (y + dy * s).coerceIn(0f, height - 1f) - srcY0
                    val ix = fx.toInt(); val iy = fy.toInt()
                    val jx = min(ix + 1, width - 1); val jy = min(iy + 1, srcRows - 1)
                    fun ch(xx: Int, yy: Int) = (src[yy * width + xx] shr shift and 255).toFloat()
                    val top = ch(ix, iy) + (fx - ix) * (ch(jx, iy) - ch(ix, iy))
                    val low = ch(ix, jy) + (fx - ix) * (ch(jx, jy) - ch(ix, jy))
                    return (top + (fy - iy) * (low - top)) / 255f
                }
                r = at(k, 16); b = at(-k, 0)
            }
            var rr = r; var gg = gr; var bb = b
            if (glow != null) {
                glow.sample((x + 0.5f) / width, (y + 0.5f) / height, g)
                // Scattered light adds up but can never pass white.
                rr = 1 - (1 - r) * (1 - g[0] * film.glow * film.glowTint.r)
                gg = 1 - (1 - gr) * (1 - g[1] * film.glow * film.glowTint.g)
                bb = 1 - (1 - b) * (1 - g[2] * film.glow * film.glowTint.b)
            }
            lut.sample(rr, gg, bb, c)
            if (film.grain > 0) {
                val l = (0.299f * c[0] + 0.587f * c[1] + 0.114f * c[2]) / 255f
                val n = noise((x + 0.5f) * grid, (y + 0.5f) * grid, seed)
                // Grain shows most in the midtones and hardly at all in clean white.
                val a = n * film.grain * GRAIN * (0.35f + 2.6f * l * (1 - l)) * 255f
                c[0] += a; c[1] += a; c[2] += a
            }
            fun ch(v: Float) = Math.round(v).coerceIn(0, 255)
            out[(y - y0) * width + x] = -0x1000000 or (ch(c[0]) shl 16) or (ch(c[1]) shl 8) or ch(c[2])
        }
    }

    companion object {
        /** Grain cells along the longer side: the same grain on any resolution, as if printed at one size. */
        const val GRAIN_ACROSS = 1100f
        const val GRAIN = 0.20f
        private const val THRESHOLD = 0.62f
        private const val GLOW_LONG = 128

        private fun hash(x: Int, y: Int, seed: Int): Float {
            var h = x * 374761393 + y * 668265263 + seed * 1274126177
            h = (h xor (h ushr 13)) * 1274126177
            return ((h xor (h ushr 16)) and 0xFFFF) / 65535f
        }

        /** Smooth noise around 0, one random value per unit cell. */
        internal fun noise(x: Float, y: Float, seed: Int): Float {
            val ix = x.toInt(); val iy = y.toInt(); val fx = x - ix; val fy = y - iy
            val a = hash(ix, iy, seed) + fx * (hash(ix + 1, iy, seed) - hash(ix, iy, seed))
            val b = hash(ix, iy + 1, seed) + fx * (hash(ix + 1, iy + 1, seed) - hash(ix, iy + 1, seed))
            return a + fy * (b - a) - 0.5f
        }

        /** The light that spills: bright parts of [small] (any small version of the picture), widely blurred. */
        fun glowMap(small: Frame): Plane3 {
            val k = GLOW_LONG.toFloat() / max(small.width, small.height)
            val w = max(1, Math.round(small.width * k)); val h = max(1, Math.round(small.height * k))
            val out = Plane3(w, h)
            for (y in 0 until h) for (x in 0 until w) {
                val x0 = x * small.width / w; val x1 = max(x0 + 1, (x + 1) * small.width / w)
                val y0 = y * small.height / h; val y1 = max(y0 + 1, (y + 1) * small.height / h)
                var r = 0f; var g = 0f; var b = 0f
                for (yy in y0 until min(y1, small.height)) for (xx in x0 until min(x1, small.width)) {
                    val p = small.rgb[yy * small.width + xx]
                    val pr = (p shr 16 and 255) / 255f; val pg = (p shr 8 and 255) / 255f; val pb = (p and 255) / 255f
                    val s = ((max(pr, max(pg, pb)) - THRESHOLD) / (1 - THRESHOLD)).coerceIn(0f, 1f)
                    r += pr * s; g += pg * s; b += pb * s
                }
                val n = 1f / ((x1 - x0) * (y1 - y0))
                out.set(x, y, r * n, g * n, b * n)
            }
            return out.blur()
        }

        /** Every setting film.frag needs, by uniform name. */
        fun uniforms(film: Film): Map<String, FloatArray> = mapOf(
            "uGlow" to floatArrayOf(film.glow * film.glowTint.r, film.glow * film.glowTint.g, film.glow * film.glowTint.b),
            "uGrain" to floatArrayOf(film.grain * GRAIN),
            "uFringe" to floatArrayOf(film.fringe * 2),
        )
    }
}

/** A small three-channel float image. */
class Plane3(val width: Int, val height: Int) {
    private val data = FloatArray(width * height * 3)

    fun set(x: Int, y: Int, r: Float, g: Float, b: Float) { val i = (y * width + x) * 3; data[i] = r; data[i + 1] = g; data[i + 2] = b }

    /** Bilinear, at texture coordinates. */
    fun sample(u: Float, v: Float, out: FloatArray) {
        val x = (u * width - 0.5f).coerceIn(0f, width - 1f); val y = (v * height - 0.5f).coerceIn(0f, height - 1f)
        val ix = x.toInt(); val iy = y.toInt(); val jx = min(ix + 1, width - 1); val jy = min(iy + 1, height - 1)
        val fx = x - ix; val fy = y - iy
        for (k in 0..2) {
            val a = data[(iy * width + ix) * 3 + k]; val b = data[(iy * width + jx) * 3 + k]
            val c = data[(jy * width + ix) * 3 + k]; val d = data[(jy * width + jx) * 3 + k]
            out[k] = (a + fx * (b - a)) * (1 - fy) + (c + fx * (d - c)) * fy
        }
    }

    internal fun blur() = pass(1, 0).pass(0, 1)

    private fun pass(dx: Int, dy: Int): Plane3 {
        val out = Plane3(width, height)
        for (y in 0 until height) for (x in 0 until width) for (k in 0..2) {
            var s = 0f
            for (i in -RADIUS..RADIUS) {
                val xx = (x + i * dx).coerceIn(0, width - 1); val yy = (y + i * dy).coerceIn(0, height - 1)
                s += KERNEL[abs(i)] * data[(yy * width + xx) * 3 + k]
            }
            out.data[(y * width + x) * 3 + k] = s
        }
        return out
    }

    companion object {
        const val RADIUS = 12
        /** A tight core for the halo plus a wide skirt for the haze. */
        val KERNEL = FloatArray(RADIUS + 1) { exp(-it * it / (2 * 1.6f * 1.6f)) + 0.35f * exp(-it * it / (2 * 6f * 6f)) }
            .also { k -> val sum = k[0] + 2 * k.drop(1).sum(); for (i in k.indices) k[i] /= sum }
    }
}

/**
 * What sits on the print rather than in the light: dark corners, light leaks, dust, hairs and the date.
 * A see-through picture laid over the viewfinder and over the saved photo alike, so what you see is
 * what you get, specks included. Pixels are 0xAARRGGBB, not premultiplied.
 */
class Print(val width: Int, val height: Int, film: Film, date: String?, seed: Long) {
    val argb = IntArray(width * height)
    private val r = FloatArray(width * height); private val g = FloatArray(width * height)
    private val b = FloatArray(width * height); private val a = FloatArray(width * height)
    private val random = Random(seed)
    private val unit = max(width, height).toFloat()

    init {
        if (film.vignette > 0 || film.leak > 0) shade(film)
        if (film.dust > 0) dust(film.dust)
        if (date != null) stamp(date)
        for (i in argb.indices) {
            val al = Math.round(a[i] * 255 + random.nextFloat() - 0.5f).coerceIn(0, 255) // dithered, or dark corners show bands
            if (al == 0) continue
            fun ch(v: Float) = Math.round(v / max(a[i], 1e-4f) * 255).coerceIn(0, 255)
            argb[i] = (al shl 24) or (ch(r[i]) shl 16) or (ch(g[i]) shl 8) or ch(b[i])
        }
    }

    /** Lays colour with opacity [al] over what is there. */
    private fun over(x: Int, y: Int, cr: Float, cg: Float, cb: Float, al: Float) {
        if (x < 0 || y < 0 || x >= width || y >= height || al <= 0) return
        val i = y * width + x; val k = min(al, 1f)
        r[i] = cr * k + r[i] * (1 - k); g[i] = cg * k + g[i] * (1 - k); b[i] = cb * k + b[i] * (1 - k)
        a[i] = k + a[i] * (1 - k)
    }

    private fun shade(film: Film) {
        val side = random.nextInt(2); val centre = 0.15f + 0.7f * random.nextFloat(); val phase = random.nextFloat() * 6f
        val strength = film.leak * (0.5f + 0.5f * random.nextFloat())
        for (y in 0 until height) for (x in 0 until width) {
            val u = (x + 0.5f) / width * 2 - 1; val v = (y + 0.5f) / height * 2 - 1
            val d = (u * u + v * v) / 2
            a[y * width + x] = film.vignette * d * d * 0.85f // the first thing on the print, and black
            if (film.leak > 0) {
                val long = if (height >= width) (y + 0.5f) / height else (x + 0.5f) / width
                val across = if (height >= width) (x + 0.5f) / width else (y + 0.5f) / height
                val depth = if (side == 0) across else 1 - across
                if (depth > 0.55f) continue // too faint to see
                val wave = 0.16f + 0.06f * sin(long * 7f + phase)
                val k = exp(-(depth / wave) * (depth / wave)) * exp(-(long - centre) * (long - centre) / 0.09f)
                over(x, y, 1f, 0.35f + 0.45f * k, 0.12f + 0.3f * k * k, 0.85f * k * strength)
            }
        }
    }

    private fun blob(cx: Float, cy: Float, radius: Float, al: Float) {
        val n = (radius + 1.5f).toInt()
        for (y in cy.toInt() - n..cy.toInt() + n) for (x in cx.toInt() - n..cx.toInt() + n) {
            val d = hypot(x + 0.5f - cx, y + 0.5f - cy)
            over(x, y, 0.93f, 0.94f, 0.97f, al * (radius + 0.5f - d).coerceIn(0f, 1f))
        }
    }

    private fun dust(amount: Float) {
        // Specks: mostly pinpoints, a few chunky ones, often in little clusters.
        repeat((130 * amount).toInt()) {
            var x = random.nextFloat() * width; var y = random.nextFloat() * height
            repeat(if (random.nextInt(6) == 0) 4 + random.nextInt(4) else 1) {
                val size = unit * (0.0006f + 0.0028f * random.nextFloat() * random.nextFloat() * random.nextFloat())
                // A few overlapping crumbs: real dust is never round.
                val al = 0.35f + 0.6f * random.nextFloat()
                repeat(3) { blob(x + (random.nextFloat() - 0.5f) * 2.4f * size, y + (random.nextFloat() - 0.5f) * 1.6f * size, max(0.45f, size * 0.6f), al) }
                x += (random.nextGaussian() * unit * 0.007).toFloat(); y += (random.nextGaussian() * unit * 0.007).toFloat()
            }
        }
        // Hairs: thin curls that fade in and out of focus.
        repeat((26 * amount).toInt()) {
            var x = random.nextFloat() * width; var y = random.nextFloat() * height
            var angle = random.nextFloat() * 6.283f; var bend = (random.nextFloat() - 0.5f) * 0.05f
            val steps = (unit * (0.015f + 0.05f * random.nextFloat())).toInt(); val al = 0.2f + 0.5f * random.nextFloat()
            var patch = 0.6f
            for (i in 0 until steps) {
                // Patchy, because parts of it lift off the film and out of focus.
                patch = (patch + (random.nextGaussian() * 0.12).toFloat()).coerceIn(0.05f, 1f)
                blob(x, y, unit * 0.00042f, al * sin(3.1416f * i / steps) * patch)
                bend = (bend + (random.nextGaussian() * 0.006).toFloat()).coerceIn(-0.06f, 0.06f)
                angle += bend
                x += kotlin.math.cos(angle); y += sin(angle)
            }
        }
    }

    /** The orange date of an old camera's data back, bottom right. */
    private fun stamp(text: String) {
        val dot = max(1f, unit * 0.0024f); val advance = 8f * dot
        val x0 = width - unit * 0.045f - text.length * advance; val y0 = height - unit * 0.05f - 7 * dot
        val lit = ArrayList<Pair<Float, Float>>()
        text.forEachIndexed { i, ch ->
            val glyph = GLYPHS[ch] ?: return@forEachIndexed
            for (gy in 0 until 7) for (gx in 0 until 5) if (glyph[gy] shr (4 - gx) and 1 == 1) lit += (x0 + i * advance + gx * dot) to (y0 + gy * dot)
        }
        val halo = 2.2f * dot; val n = (3 * halo).toInt()
        for ((x, y) in lit) for (yy in (y - n).toInt()..(y + n).toInt()) for (xx in (x - n).toInt()..(x + n).toInt()) {
            val d = hypot(xx + 0.5f - x - dot / 2, yy + 0.5f - y - dot / 2) / halo
            over(xx, yy, 1f, 0.42f, 0.05f, 0.10f * exp(-d * d))
        }
        for ((x, y) in lit) for (yy in y.toInt()..(y + dot).toInt()) for (xx in x.toInt()..(x + dot).toInt()) {
            val cover = (min(xx + 1f, x + dot) - max(xx.toFloat(), x)).coerceIn(0f, 1f) * (min(yy + 1f, y + dot) - max(yy.toFloat(), y)).coerceIn(0f, 1f)
            over(xx, yy, 1f, 0.80f, 0.45f, 0.95f * cover)
        }
    }

    private companion object {
        /** 5x7 dots, one int per row. */
        val GLYPHS = mapOf(
            '0' to intArrayOf(14, 17, 17, 17, 17, 17, 14), '1' to intArrayOf(4, 12, 4, 4, 4, 4, 14),
            '2' to intArrayOf(14, 17, 1, 6, 8, 16, 31), '3' to intArrayOf(14, 17, 1, 6, 1, 17, 14),
            '4' to intArrayOf(2, 6, 10, 18, 31, 2, 2), '5' to intArrayOf(31, 16, 30, 1, 1, 17, 14),
            '6' to intArrayOf(14, 16, 16, 30, 17, 17, 14), '7' to intArrayOf(31, 1, 2, 4, 4, 8, 8),
            '8' to intArrayOf(14, 17, 17, 14, 17, 17, 14), '9' to intArrayOf(14, 17, 17, 15, 1, 1, 14),
            '.' to intArrayOf(0, 0, 0, 0, 0, 12, 12),
        )
    }
}
