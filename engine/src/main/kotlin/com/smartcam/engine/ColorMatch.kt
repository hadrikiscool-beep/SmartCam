package com.smartcam.engine

import kotlin.math.cbrt
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sqrt

/** "The camera showed [seen], but it is really [real]." Both 0xRRGGBB. */
data class ColorNote(val seen: Int, val real: Int)

/**
 * The Real camera's colours: the phone's own, minus the usual showroom boost, plus what the
 * user has taught it.
 *
 * Every note is honoured almost exactly, similar colours move with it, and unrelated ones stay
 * put. A note about something white or grey says the light is tinted, so it corrects everything.
 */
class ColorMatch(val notes: List<ColorNote> = emptyList()) {
    private val gains: FloatArray
    private val points: List<FloatArray>
    private val weights: Array<FloatArray>
    private val reach: Float

    init {
        val labs = notes.map { lab(rgb(it.seen)) to lab(rgb(it.real)) }
        val greys = notes.filterIndexed { i, _ -> chroma(labs[i].second) < 0.035f && chroma(labs[i].first) < 0.12f }
        gains = FloatArray(3) { 1f }
        if (greys.isNotEmpty()) {
            for (n in greys) {
                val a = linear(rgb(n.seen)); val b = linear(rgb(n.real))
                val la = maxOf(luminance(a), 1e-3f); val lb = maxOf(luminance(b), 1e-3f)
                // Only the tint counts: how bright the object is says nothing about the light's colour.
                for (k in 0..2) gains[k] *= ((b[k] / lb + 0.02f) / (a[k] / la + 0.02f)).pow(1f / greys.size)
            }
        }
        val from = ArrayList<FloatArray>(); val move = ArrayList<FloatArray>()
        labs.forEachIndexed { i, (_, want) ->
            val start = lab(base(rgb(notes[i].seen)))
            from += start
            move += FloatArray(3) { want[it] - start[it] }
        }
        val biggest = move.maxOfOrNull { length(it) } ?: 0f
        // A big move has to be spread wider, or neighbouring colours would swap places.
        reach = maxOf(0.14f, 1.1f * biggest)
        if (from.isNotEmpty()) for (l in listOf(0.15f, 0.4f, 0.65f, 0.9f)) {
            // Pins that keep greys grey, unless a note speaks about that very grey.
            val pin = floatArrayOf(l, 0f, 0f)
            if (from.all { distance(it, pin) > 0.09f }) { from += pin; move += FloatArray(3) }
        }
        points = from
        weights = solve(from, move)
    }

    fun apply(c: Rgb): Rgb {
        val v = base(floatArrayOf(c.r, c.g, c.b))
        if (points.isEmpty()) return Rgb(v[0], v[1], v[2])
        val p = lab(v)
        val out = p.copyOf()
        points.forEachIndexed { i, q ->
            val k = kernel(p, q)
            for (j in 0..2) out[j] += k * weights[i][j]
        }
        val r = unlab(out)
        return Rgb(r[0], r[1], r[2])
    }

    fun apply(rgb: Int): Int = apply(rgb(rgb).let { Rgb(it[0], it[1], it[2]) }).let { pack(floatArrayOf(it.r, it.g, it.b)) }

    /** Adds a note, replacing one about nearly the same colour, and forgetting the oldest past [MAX_NOTES]. */
    fun with(note: ColorNote): ColorMatch {
        val p = lab(rgb(note.seen))
        return ColorMatch((notes.filter { distance(lab(rgb(it.seen)), p) > 0.05f } + note).takeLast(MAX_NOTES))
    }

    fun withoutLast() = ColorMatch(notes.dropLast(1))

    /** Fits in a preferences string. */
    fun encode() = notes.joinToString(";") { "%06x,%06x".format(it.seen, it.real) }

    private fun base(c: FloatArray): FloatArray {
        val lin = linear(c)
        for (k in 0..2) lin[k] *= gains[k]
        val s = FloatArray(3) { encodeGamma(lin[it].coerceAtLeast(0f)) }
        val l = 0.299f * s[0] + 0.587f * s[1] + 0.114f * s[2]
        // Phones push colour and contrast to look good in a shop.
        return FloatArray(3) { 0.5f + CONTRAST * (l + SATURATION * (s[it] - l) - 0.5f) }
    }

    private fun kernel(a: FloatArray, b: FloatArray): Float { val d = distance(a, b) / reach; return exp(-d * d / 2) }

    /** Solves for the weights whose blended pull moves every point as asked. */
    private fun solve(at: List<FloatArray>, move: List<FloatArray>): Array<FloatArray> {
        val n = at.size
        val m = Array(n) { i -> DoubleArray(n + 3) { j -> if (j < n) kernel(at[i], at[j]) + (if (i == j) 0.01 else 0.0) else move[i][j - n].toDouble() } }
        for (c in 0 until n) {
            val p = (c until n).maxBy { kotlin.math.abs(m[it][c]) }
            val t = m[c]; m[c] = m[p]; m[p] = t
            for (r in 0 until n) if (r != c) {
                val f = m[r][c] / m[c][c]
                for (k in c until n + 3) m[r][k] -= f * m[c][k]
            }
        }
        return Array(n) { i -> FloatArray(3) { (m[i][n + it] / m[i][i]).toFloat() } }
    }

    companion object {
        const val MAX_NOTES = 12
        private const val SATURATION = 0.93f
        private const val CONTRAST = 0.97f

        fun decode(s: String?) = ColorMatch(
            s.orEmpty().split(";").mapNotNull { pair ->
                val v = pair.split(",").mapNotNull { it.toIntOrNull(16) }
                if (v.size == 2) ColorNote(v[0], v[1]) else null
            }
        )

        private fun rgb(c: Int) = floatArrayOf((c shr 16 and 255) / 255f, (c shr 8 and 255) / 255f, (c and 255) / 255f)
        private fun pack(c: FloatArray): Int {
            fun ch(v: Float) = Math.round(v.coerceIn(0f, 1f) * 255)
            return (ch(c[0]) shl 16) or (ch(c[1]) shl 8) or ch(c[2])
        }
        private fun linear(c: FloatArray) = FloatArray(3) { val v = c[it].coerceIn(0f, 1f); if (v <= 0.04045f) v / 12.92f else ((v + 0.055f) / 1.055f).pow(2.4f) }
        private fun encodeGamma(v: Float) = if (v <= 0.0031308f) v * 12.92f else 1.055f * v.pow(1 / 2.4f) - 0.055f
        private fun luminance(c: FloatArray) = 0.2126f * c[0] + 0.7152f * c[1] + 0.0722f * c[2]
        private fun chroma(l: FloatArray) = sqrt(l[1] * l[1] + l[2] * l[2])
        private fun length(v: FloatArray) = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])

        /** Lightness counts half: a colour in shade is still that colour. */
        private fun distance(a: FloatArray, b: FloatArray): Float {
            val l = (a[0] - b[0]) * 0.5f; val x = a[1] - b[1]; val y = a[2] - b[2]
            return sqrt(l * l + x * x + y * y)
        }

        /** OKLab, where equal distances look equally different. */
        private fun lab(c: FloatArray): FloatArray {
            val v = linear(c)
            val l = cbrt(0.41222147f * v[0] + 0.53633254f * v[1] + 0.05144599f * v[2])
            val m = cbrt(0.21190350f * v[0] + 0.68069955f * v[1] + 0.10739696f * v[2])
            val s = cbrt(0.08830246f * v[0] + 0.28171884f * v[1] + 0.62997870f * v[2])
            return floatArrayOf(
                0.21045426f * l + 0.79361779f * m - 0.00407205f * s,
                1.97799850f * l - 2.42859221f * m + 0.45059371f * s,
                0.02590404f * l + 0.78277177f * m - 0.80867577f * s,
            )
        }

        private fun unlab(c: FloatArray): FloatArray {
            val l = (c[0] + 0.39633778f * c[1] + 0.21580376f * c[2]).let { it * it * it }
            val m = (c[0] - 0.10556135f * c[1] - 0.06385417f * c[2]).let { it * it * it }
            val s = (c[0] - 0.08948418f * c[1] - 1.29148555f * c[2]).let { it * it * it }
            return floatArrayOf(
                encodeGamma((4.07674166f * l - 3.30771159f * m + 0.23096993f * s).coerceIn(0f, 1f)),
                encodeGamma((-1.26843800f * l + 2.60975740f * m - 0.34131940f * s).coerceIn(0f, 1f)),
                encodeGamma((-0.00419609f * l - 0.70341861f * m + 1.70761470f * s).coerceIn(0f, 1f)),
            )
        }
    }
}
