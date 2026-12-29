package com.smartcam.engine

import kotlin.math.abs
import kotlin.math.pow

/**
 * A photographic correction. [ev] is in stops; the others are 0 for "leave alone".
 * The same arithmetic is in training/look.py: the network learned to undo exactly this.
 */
data class Look(val ev: Float = 0f, val contrast: Float = 0f, val saturation: Float = 0f, val warmth: Float = 0f) {

    /** Row-major 4x5 colour matrix on 0..255 values, in the layout of android.graphics.ColorMatrix. */
    fun matrix(): FloatArray {
        val gain = 2f.pow(ev / 2.2f)
        val c = 2f.pow(contrast)
        val s = 2f.pow(saturation)
        val channel = floatArrayOf(gain * 2f.pow(warmth), gain, gain * 2f.pow(-warmth))
        val lum = floatArrayOf(0.299f, 0.587f, 0.114f)
        val m = FloatArray(20)
        for (row in 0..2) {
            for (col in 0..2) m[row * 5 + col] = c * ((1 - s) * lum[col] + if (row == col) s else 0f) * channel[col]
            m[row * 5 + 4] = 127.5f * (1 - c)
        }
        m[18] = 1f
        return m
    }

    fun isNeutral() = abs(ev) < 0.03f && abs(contrast) < 0.02f && abs(saturation) < 0.02f && abs(warmth) < 0.01f

    fun apply(rgb: Int): Int {
        val m = matrix()
        val r = rgb shr 16 and 255; val g = rgb shr 8 and 255; val b = rgb and 255
        fun row(i: Int) = Math.round(m[i * 5] * r + m[i * 5 + 1] * g + m[i * 5 + 2] * b + m[i * 5 + 4]).coerceIn(0, 255)
        return (row(0) shl 16) or (row(1) shl 8) or row(2)
    }
}

fun interface LookModel {
    /** The correction that would make [frame] look professionally graded. */
    fun suggest(frame: Frame): Look
}

/**
 * Turns per-frame suggestions into a steady look. Exposure goes to the camera, where it recovers
 * real light rather than stretching pixels. That changes the next frame, so exposure is a feedback
 * loop: each suggestion is a correction on top of what is already applied. Colour is applied after
 * the analysed frame is taken, so there each suggestion is absolute.
 */
class LookDirector(private val model: LookModel) {
    /** Exposure compensation the camera should use, in stops. */
    var cameraEv = 0f; private set
    var grade = Look(); private set
    private var started = false

    fun reset(ev: Float = 0f) { cameraEv = ev; grade = Look(); started = false }

    /** @param bias stops the chosen camera wants to be off a normal exposure, which must not be "fixed" */
    fun update(frame: Frame, minEv: Float, maxEv: Float, bias: Float = 0f) {
        val s = model.suggest(frame).let { it.copy(ev = it.ev + bias) }
        // Ignore tiny errors so the exposure settles instead of hunting.
        if (abs(s.ev) > 0.12f) {
            cameraEv = (cameraEv + 0.4f * s.ev).coerceIn(maxOf(minEv, -MAX_EV), minOf(maxEv, MAX_EV))
        }
        val k = if (started) 0.25f else 1f
        started = true
        fun mix(old: Float, new: Float) = old + k * (new * STRENGTH - old)
        grade = Look(0f, mix(grade.contrast, s.contrast), mix(grade.saturation, s.saturation), mix(grade.warmth, s.warmth))
    }

    private companion object {
        const val MAX_EV = 1.7f
        /** Slightly under the full suggestion, so the scene stays believable. */
        const val STRENGTH = 0.8f
    }
}
