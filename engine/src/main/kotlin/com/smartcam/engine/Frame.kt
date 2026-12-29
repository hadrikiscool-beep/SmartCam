package com.smartcam.engine

/** An upright RGB image, one 0xRRGGBB int per pixel. */
class Frame(val width: Int, val height: Int, val rgb: IntArray) {
    init { require(rgb.size == width * height) }

    /** The colour around a point given in 0..1, averaged over a fingertip's worth of pixels. */
    fun average(u: Float, v: Float): Int {
        val r = maxOf(2, maxOf(width, height) / 80)
        val cx = (u * width).toInt().coerceIn(0, width - 1); val cy = (v * height).toInt().coerceIn(0, height - 1)
        var red = 0; var green = 0; var blue = 0; var n = 0
        for (y in maxOf(0, cy - r)..minOf(height - 1, cy + r)) for (x in maxOf(0, cx - r)..minOf(width - 1, cx + r)) {
            val c = rgb[y * width + x]
            red += c shr 16 and 255; green += c shr 8 and 255; blue += c and 255; n++
        }
        return ((red / n) shl 16) or ((green / n) shl 8) or (blue / n)
    }
}

/** A single-channel float image. */
class Plane(val width: Int, val height: Int, val data: FloatArray = FloatArray(width * height)) {
    operator fun get(x: Int, y: Int) = data[y * width + x]
    operator fun set(x: Int, y: Int, v: Float) { data[y * width + x] = v }
}

/** A window in normalised view coordinates. [size] is a fraction of both the view's width and height. */
data class Crop(val cx: Float, val cy: Float, val size: Float) {
    val left get() = cx - size / 2
    val top get() = cy - size / 2

    companion object { val FULL = Crop(0.5f, 0.5f, 1f) }
}

internal fun luma(c: Int) =
    (0.299f * (c shr 16 and 255) + 0.587f * (c shr 8 and 255) + 0.114f * (c and 255)) / 255f

/** Area-averaged luma with [w] x [h] pixels. */
fun Frame.toLuma(w: Int, h: Int): Plane {
    val out = Plane(w, h)
    for (y in 0 until h) {
        val y0 = y * height / h
        val y1 = maxOf(y0 + 1, (y + 1) * height / h)
        for (x in 0 until w) {
            val x0 = x * width / w
            val x1 = maxOf(x0 + 1, (x + 1) * width / w)
            var sum = 0f
            for (yy in y0 until y1) for (xx in x0 until x1) sum += luma(rgb[yy * width + xx])
            out[x, y] = sum / ((y1 - y0) * (x1 - x0))
        }
    }
    return out
}

/**
 * Writes [crop] resized to [size] x [size] into [out] as NCHW floats in -1..1.
 * Averages over the source footprint so it matches the antialiased resize used in training.
 */
internal fun Frame.sampleCrop(crop: Crop, size: Int, out: FloatArray, offset: Int) {
    val sx = crop.size * width / size
    val sy = crop.size * height / size
    val x0 = crop.left * width
    val y0 = crop.top * height
    val nx = maxOf(1, Math.round(sx))
    val ny = maxOf(1, Math.round(sy))
    val area = size * size
    val scale = 1f / (nx * ny * 127.5f)
    for (y in 0 until size) for (x in 0 until size) {
        var r = 0f; var g = 0f; var b = 0f
        for (j in 0 until ny) {
            val fy = (y0 + (y + (j + 0.5f) / ny) * sy - 0.5f).coerceIn(0f, height - 1f)
            val iy = fy.toInt(); val wy = fy - iy
            val row0 = iy * width; val row1 = minOf(iy + 1, height - 1) * width
            for (i in 0 until nx) {
                val fx = (x0 + (x + (i + 0.5f) / nx) * sx - 0.5f).coerceIn(0f, width - 1f)
                val ix = fx.toInt(); val wx = fx - ix
                val ix1 = minOf(ix + 1, width - 1)
                val a = rgb[row0 + ix]; val c = rgb[row0 + ix1]
                val d = rgb[row1 + ix]; val e = rgb[row1 + ix1]
                val wa = (1 - wx) * (1 - wy); val wc = wx * (1 - wy)
                val wd = (1 - wx) * wy; val we = wx * wy
                r += wa * (a shr 16 and 255) + wc * (c shr 16 and 255) + wd * (d shr 16 and 255) + we * (e shr 16 and 255)
                g += wa * (a shr 8 and 255) + wc * (c shr 8 and 255) + wd * (d shr 8 and 255) + we * (e shr 8 and 255)
                b += wa * (a and 255) + wc * (c and 255) + wd * (d and 255) + we * (e and 255)
            }
        }
        val p = offset + y * size + x
        out[p] = r * scale - 1f
        out[p + area] = g * scale - 1f
        out[p + 2 * area] = b * scale - 1f
    }
}
