package com.smartcam.app

import androidx.camera.core.ImageProxy
import com.smartcam.engine.Frame
import java.nio.ByteOrder

/** Copies an RGBA_8888 analysis image to a half-size [Frame], averaging 2x2 blocks. */
fun ImageProxy.toFrame(): Frame {
    val plane = planes[0]
    val ints = plane.buffer.order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
    val stride = plane.rowStride / 4
    val w = width / 2; val h = height / 2
    val a = IntArray(width); val b = IntArray(width)
    val out = IntArray(w * h)
    for (y in 0 until h) {
        ints.position(2 * y * stride); ints.get(a)
        ints.position((2 * y + 1) * stride); ints.get(b)
        for (x in 0 until w) {
            val p = a[2 * x]; val q = a[2 * x + 1]; val r = b[2 * x]; val s = b[2 * x + 1]
            // Little-endian RGBA reads as 0xAABBGGRR. Sum red+blue and green in separate lanes.
            val rb = (p and 0xFF00FF) + (q and 0xFF00FF) + (r and 0xFF00FF) + (s and 0xFF00FF) shr 2 and 0xFF00FF
            val g = (p and 0xFF00) + (q and 0xFF00) + (r and 0xFF00) + (s and 0xFF00) shr 2 and 0xFF00
            out[y * w + x] = (rb and 0xFF shl 16) or g or (rb shr 16)
        }
    }
    return Frame(w, h, out)
}
