package com.smartcam.engine

/** A colour cube: any colour-to-colour change, however involved, at one fixed cost per pixel. */
class Lut(map: (Rgb) -> Rgb) {
    /** RGBA bytes, red changing fastest, as a 3D texture expects them. */
    val bytes = ByteArray(SIZE * SIZE * SIZE * 4)
    private val table = FloatArray(SIZE * SIZE * SIZE * 3)

    init {
        val top = SIZE - 1f
        var i = 0
        for (b in 0 until SIZE) for (g in 0 until SIZE) for (r in 0 until SIZE) {
            val c = map(Rgb(r / top, g / top, b / top))
            put(i++, c)
        }
    }

    private fun put(i: Int, c: Rgb) {
        val v = floatArrayOf(c.r, c.g, c.b)
        for (k in 0..2) {
            table[i * 3 + k] = v[k].coerceIn(0f, 1f) * 255f
            bytes[i * 4 + k] = Math.round(table[i * 3 + k]).toByte()
        }
        bytes[i * 4 + 3] = -1
    }

    /** Looks up channels in 0..1 and writes 0..255 floats to [out]. */
    fun sample(r: Float, g: Float, b: Float, out: FloatArray) {
        val top = SIZE - 1
        val x = r.coerceIn(0f, 1f) * top; val y = g.coerceIn(0f, 1f) * top; val z = b.coerceIn(0f, 1f) * top
        val ix = minOf(x.toInt(), top - 1); val iy = minOf(y.toInt(), top - 1); val iz = minOf(z.toInt(), top - 1)
        val fx = x - ix; val fy = y - iy; val fz = z - iz
        val p = ((iz * SIZE + iy) * SIZE + ix) * 3
        val dy = SIZE * 3; val dz = SIZE * SIZE * 3
        for (k in 0..2) {
            val q = p + k
            val a = table[q] + fx * (table[q + 3] - table[q])
            val c = table[q + dy] + fx * (table[q + dy + 3] - table[q + dy])
            val d = table[q + dz] + fx * (table[q + dz + 3] - table[q + dz])
            val e = table[q + dy + dz] + fx * (table[q + dy + dz + 3] - table[q + dy + dz])
            val lo = a + fy * (c - a)
            out[k] = lo + fz * (d + fy * (e - d) - lo)
        }
    }

    companion object {
        const val SIZE = 33

        /** The colours of [film], for a scene graded by [look] or matched by [match]. */
        fun of(film: Film, look: Look = Look(), match: ColorMatch = ColorMatch()): Lut = when (film) {
            Film.STANDARD -> look.matrix().let { m ->
                Lut { c ->
                    fun row(i: Int) = m[i] * c.r + m[i + 1] * c.g + m[i + 2] * c.b + m[i + 4] / 255f
                    Rgb(row(0), row(5), row(10))
                }
            }
            Film.REAL -> Lut(match::apply)
            else -> Lut(film::develop)
        }
    }
}
