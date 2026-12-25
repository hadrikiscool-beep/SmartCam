package com.smartcam.engine

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/** Low-resolution maps of a scene that the geometric rules read: luma, edges and saliency. */
class SceneMaps(frame: Frame) {
    val width: Int
    val height: Int
    val luma: Plane
    val gx: Plane
    val gy: Plane
    val edge: Plane
    /** How much each cell stands out from its surroundings; the cells sum to 1. */
    val saliency: Plane

    init {
        val scale = LONG_SIDE.toFloat() / max(frame.width, frame.height)
        width = Math.round(frame.width * scale)
        height = Math.round(frame.height * scale)
        val n = width * height
        val r = FloatArray(n); val g = FloatArray(n); val b = FloatArray(n)
        for (y in 0 until height) for (x in 0 until width) {
            val x0 = x * frame.width / width; val x1 = max(x0 + 1, (x + 1) * frame.width / width)
            val y0 = y * frame.height / height; val y1 = max(y0 + 1, (y + 1) * frame.height / height)
            var sr = 0; var sg = 0; var sb = 0
            for (yy in y0 until y1) for (xx in x0 until x1) {
                val c = frame.rgb[yy * frame.width + xx]
                sr += c shr 16 and 255; sg += c shr 8 and 255; sb += c and 255
            }
            val k = 1f / (255f * (x1 - x0) * (y1 - y0)); val i = y * width + x
            r[i] = sr * k; g[i] = sg * k; b[i] = sb * k
        }
        // Opponent colour space: brightness, red-green, blue-yellow.
        val l = Plane(width, height, FloatArray(n) { 0.299f * r[it] + 0.587f * g[it] + 0.114f * b[it] })
        val rg = Plane(width, height, FloatArray(n) { r[it] - g[it] })
        val by = Plane(width, height, FloatArray(n) { b[it] - (r[it] + g[it]) / 2 })
        luma = l
        gx = Plane(width, height); gy = Plane(width, height); edge = Plane(width, height)
        for (y in 1 until height - 1) for (x in 1 until width - 1) {
            val dx = (l[x + 1, y] - l[x - 1, y]) / 2; val dy = (l[x, y + 1] - l[x, y - 1]) / 2
            gx[x, y] = dx; gy[x, y] = dy; edge[x, y] = sqrt(dx * dx + dy * dy)
        }
        val s = FloatArray(n)
        val channels = listOf(l, rg, by)
        for (c in channels) {
            val mean = c.data.average().toFloat()
            val fine = blur(c, 1)
            val near = blur(c, max(width, height) / 10)
            val far = blur(c, max(width, height) / 4)
            for (i in 0 until n) {
                s[i] += abs(fine.data[i] - near.data[i]) + abs(fine.data[i] - far.data[i]) + 0.5f * abs(fine.data[i] - mean)
            }
        }
        val smooth = blur(Plane(width, height, s), 2)
        // Squaring keeps the peaks and drops the haze of slightly-different background.
        var total = 0f
        for (i in 0 until n) { smooth.data[i] = smooth.data[i] * smooth.data[i]; total += smooth.data[i] }
        for (i in 0 until n) smooth.data[i] = if (total > 1e-9f) smooth.data[i] / total else 1f / n
        saliency = smooth
    }

    private fun blur(p: Plane, radius: Int): Plane {
        val w = p.width; val h = p.height
        val sum = DoubleArray((w + 1) * (h + 1))
        for (y in 0 until h) {
            var row = 0.0
            for (x in 0 until w) {
                row += p[x, y]
                sum[(y + 1) * (w + 1) + x + 1] = sum[y * (w + 1) + x + 1] + row
            }
        }
        val out = Plane(w, h)
        for (y in 0 until h) for (x in 0 until w) {
            val x0 = max(0, x - radius); val x1 = minOf(w, x + radius + 1)
            val y0 = max(0, y - radius); val y1 = minOf(h, y + radius + 1)
            val v = sum[y1 * (w + 1) + x1] - sum[y0 * (w + 1) + x1] - sum[y1 * (w + 1) + x0] + sum[y0 * (w + 1) + x0]
            out[x, y] = (v / ((x1 - x0) * (y1 - y0))).toFloat()
        }
        return out
    }

    private companion object { const val LONG_SIDE = 96 }
}
