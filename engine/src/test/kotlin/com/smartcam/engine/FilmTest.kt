package com.smartcam.engine

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs

class FilmTest {
    private fun ch(c: Int) = listOf(c shr 16 and 255, c shr 8 and 255, c and 255)
    private fun far(a: Int, b: Int) = ch(a).zip(ch(b)).maxOf { (x, y) -> abs(x - y) }
    private fun Film.of(c: Int) = ch(c).let { develop(Rgb(it[0] / 255f, it[1] / 255f, it[2] / 255f)) }

    @Test fun lutMatchesTheFunctionItStandsFor() {
        val out = FloatArray(3)
        for (film in Film.entries) {
            val lut = Lut.of(film, Look(0f, 0.2f, 0.2f, 0.05f))
            for (c in listOf(0x3C78B4, 0x857C22, 0xF0F0F0, 0x101418)) {
                if (!film.vintage) continue
                val (r, g, b) = ch(c); lut.sample(r / 255f, g / 255f, b / 255f, out)
                val want = film.of(c)
                assertEquals(want.r * 255, out[0], 2.5f); assertEquals(want.g * 255, out[1], 2.5f); assertEquals(want.b * 255, out[2], 2.5f)
            }
        }
        val plain = Lut.of(Film.STANDARD); plain.sample(0.3f, 0.6f, 0.9f, out)
        assertEquals(76.5f, out[0], 0.1f); assertEquals(153f, out[1], 0.1f); assertEquals(229.5f, out[2], 0.1f)
    }

    /** Average colours of matching areas in the reference pair Sunday is modelled on. */
    @Test fun sundayBehavesLikeItsReference() {
        val leaf = Film.SUNDAY.of(0x85922F)
        assertTrue("sunlit green turns olive", leaf.r > leaf.g - 0.01f && leaf.g > leaf.b + 0.25f)
        val shade = Film.SUNDAY.of(0x3A3F3C)
        assertTrue("shadows lean teal", shade.b > shade.r)
        val jacket = Film.SUNDAY.of(0x834156)
        assertTrue("pink stays pink", jacket.r > jacket.b + 0.08f && jacket.b > jacket.g)
        val white = Film.SUNDAY.of(0xFFFFFF)
        assertTrue("whites are muted and warm", white.r in 0.85f..0.95f && white.b < white.r)
    }

    @Test fun aNoteIsHonouredAndLeavesOtherColoursAlone() {
        val before = ColorMatch()
        // "That flower came out orange; it is really magenta-red."
        val after = before.with(ColorNote(0xE06030, 0xC83060))
        assertTrue("got %06x".format(after.apply(0xE06030)), far(after.apply(0xE06030), 0xC83060) <= 8)
        assertTrue("neighbours follow", far(after.apply(0xD86838), before.apply(0xD86838)) > 12)
        for (c in listOf(0x3060C0, 0x40A050, 0x808080, 0x202020, 0xE8E8E8))
            assertTrue("%06x moved to %06x".format(before.apply(c), after.apply(c)), far(after.apply(c), before.apply(c)) <= 14)
    }

    @Test fun aGreyNoteRemovesTheTintFromEverything() {
        // White paper under a lamp.
        val m = ColorMatch().with(ColorNote(0xF0D8A8, 0xF0F0F0))
        assertTrue("paper %06x".format(m.apply(0xF0D8A8)), far(m.apply(0xF0D8A8), 0xF0F0F0) <= 8)
        val (r, _, b) = ch(m.apply(0x786C54))
        assertTrue("a darker grey is cleaned too: $r $b", abs(r - b) < 14)
    }

    @Test fun manyNotesStayAccurateAndSurviveStorage() {
        val notes = listOf(0xC03030 to 0xD02840, 0x3050B0 to 0x3060C8, 0x50A040 to 0x409848, 0xD8B040 to 0xE0C030, 0x909090 to 0x8C9094)
        var m = ColorMatch()
        for ((a, b) in notes) m = m.with(ColorNote(a, b))
        for ((a, b) in notes) assertTrue("%06x -> %06x, wanted %06x".format(a, m.apply(a), b), far(m.apply(a), b) <= 12)
        assertEquals(m.notes, ColorMatch.decode(m.encode()).notes)
        assertEquals(0, ColorMatch.decode("junk;zz,1").notes.size)
        // Correcting the same thing again replaces the first try.
        assertEquals(5, m.with(ColorNote(0xC13131, 0xE02020)).notes.size)
        // Smooth: neighbouring colours never jump apart.
        for (i in 0 until 250) assertTrue(far(m.apply(i * 0x010000 + 0x4060), m.apply((i + 1) * 0x010000 + 0x4060)) <= 6)
    }

    @Test fun stripsJoinSeamlessly() {
        val w = 90; val h = 60; val px = IntArray(w * h) { (it * 2654435761L).toInt() and 0xFFFFFF }
        val glow = Darkroom.glowMap(Frame(w, h, px))
        val room = Darkroom(Film.TOY, Lut.of(Film.TOY), w, h, glow, 5)
        val whole = IntArray(w * h).also { room.develop(px, 0, it, 0, h) }
        val parts = IntArray(w * h)
        for (y in 0 until h step 20) {
            val from = maxOf(0, y - room.margin); val to = minOf(h, y + 20 + room.margin)
            val out = IntArray(w * 20)
            room.develop(px.copyOfRange(from * w, to * w), from, out, y, y + 20)
            out.copyInto(parts, y * w)
        }
        assertArrayEquals(whole, parts)
    }

    @Test fun printCarriesDustAndDate() {
        fun ink(film: Film, date: String?) = Print(400, 300, film, date, 1).argb.count { it ushr 24 > 60 }
        assertEquals(0, ink(Film.STANDARD, null))
        assertTrue(ink(Film.STANDARD, "2026.12.29") > 50)
        assertTrue(ink(Film.ATTIC, null) > 100)
        assertArrayEquals(Print(200, 150, Film.TOY, null, 9).argb, Print(200, 150, Film.TOY, null, 9).argb)
    }

    @Test fun exposureBiasIsNotFixedAway() {
        var applied = 0f
        val director = LookDirector { Look(ev = -applied) } // a scene that is perfect at 0
        repeat(30) { director.update(Frame(1, 1, IntArray(1)), -2f, 2f, bias = -1f); applied = director.cameraEv }
        assertEquals(-1f, applied, 0.13f)
    }

    /** gradle :engine:test -Pphoto=a.jpg -Pshots=folder */
    @Test fun developAPhoto() {
        val path = System.getProperty("photo"); assumeTrue("no -Pphoto", path != null)
        val img = ImageIO.read(File(path!!)); val w = img.width; val h = img.height
        val raw = img.getRGB(0, 0, w, h, null, 0, w)
        for (film in Film.entries) {
            // The sensor would really expose differently; here that can only be imitated.
            val px = if (film.ev == 0f) raw else IntArray(raw.size) { expose(raw[it], film.ev) }
            val out = IntArray(px.size)
            val t = System.nanoTime()
            Darkroom(film, Lut.of(film), w, h, if (film.glow > 0) Darkroom.glowMap(Frame(w, h, px)) else null, 3).develop(px, 0, out, 0, h)
            val ms = (System.nanoTime() - t) / 1_000_000
            // What tools/shader_check.js needs to put the same picture through the viewfinder's shaders.
            fun png(name: String, p: IntArray) = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB).let {
                it.setRGB(0, 0, w, h, p, 0, w); ImageIO.write(it, "png", File(System.getProperty("shots"), name))
            }
            png("${film.name}.in.png", px); png("${film.name}.want.png", out)
            File(System.getProperty("shots"), "${film.name}.lut").writeBytes(Lut.of(film).bytes)
            File(System.getProperty("shots"), "${film.name}.json").writeText(
                (Darkroom.uniforms(film) + ("uKernel" to Plane3.KERNEL)).entries.joinToString(",", "{", "}") { (k, v) -> "\"$k\":[${v.joinToString(",")}]" }
            )
            val started = System.nanoTime()
            Print(1200, 1600, film, "2026.10.26", 4)
            println("  print: ${(System.nanoTime() - started) / 1_000_000} ms")
            val print = Print(w, h, film, if (film.vintage) "2026.10.26" else null, 4).argb
            for (i in out.indices) {
                val a = (print[i] ushr 24) / 255f; if (a == 0f) continue
                fun mix(s: Int) = Math.round((print[i] shr s and 255) * a + (out[i] shr s and 255) * (1 - a)) shl s
                out[i] = mix(16) or mix(8) or mix(0)
            }
            println("${film.label}: $ms ms for ${w}x$h")
            png("${film.name}.png", out)
        }
    }

    private fun expose(c: Int, ev: Float): Int {
        val k = Math.pow(2.0, ev / 2.2).toFloat()
        fun g(s: Int) = minOf(255, Math.round((c shr s and 255) * k)) shl s
        return g(16) or g(8) or g(0)
    }
}
