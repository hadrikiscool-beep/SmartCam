package com.smartcam.engine

import kotlin.math.pow

/** Three 0..1 channels. */
class Rgb(val r: Float, val g: Float, val b: Float)

/**
 * A camera to shoot with. Colour is not one filter on top but the steps light goes through:
 * the exposure and white balance the sensor is told to use, light scattering in the lens and film,
 * the film's response, grain, and what happens to the print afterwards.
 */
enum class Film(
    val label: String,
    val hint: String,
    /** Stops of exposure this camera wants beyond a normal one. The sensor really is exposed this way. */
    val ev: Float = 0f,
    /** Film is made for daylight and cannot adapt, so lamps photograph orange and shade blue. */
    val daylight: Boolean = false,
    /** Rows are output r, g, b. Each row sums to 1, which keeps greys grey. */
    private val mix: FloatArray = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f),
    /** How much greens, and only greens, gain red and lose green: foliage on old film is olive. */
    private val olive: Float = 0f,
    private val saturation: Float = 1f,
    /** 0 is a straight line, 1 a strong S. */
    private val contrast: Float = 0f,
    /** Above 1 darkens that channel's midtones and shadows. */
    private val gamma: Rgb = Rgb(1f, 1f, 1f),
    /** What pure black and pure white come out as. */
    private val black: Rgb = Rgb(0f, 0f, 0f),
    private val white: Rgb = Rgb(1f, 1f, 1f),
    /** Light spilling from bright areas, 0..1, and its colour. */
    val glow: Float = 0f,
    val glowTint: Rgb = Rgb(1f, 1f, 1f),
    val grain: Float = 0f,
    val vignette: Float = 0f,
    /** Red and blue separating towards the corners, as a share of the picture's width. */
    val fringe: Float = 0f,
    val dust: Float = 0f,
    val leak: Float = 0f,
) {
    STANDARD("Standard", "Your phone's own camera"),
    REAL("Real", "Colours as your eyes see them"),

    /** Fitted to a pair of photos of one scene, with and without a well-known film app. */
    SUNDAY(
        "Sunday", "Olive greens, soft whites", daylight = true,
        mix = floatArrayOf(0.90f, 0.12f, -0.02f, -0.10f, 1.19f, -0.09f, -0.10f, -0.10f, 1.20f), olive = 1f, saturation = 0.84f, contrast = 0.70f,
        gamma = Rgb(0.85f, 0.79f, 0.755f), black = Rgb(0f, 0f, 0.005f), white = Rgb(0.89f, 0.885f, 0.875f),
        glow = 0.22f, glowTint = Rgb(0.80f, 0.92f, 1f), grain = 0.30f, vignette = 0.45f,
    ),
    ATTIC(
        "Attic", "Dark, dusty, blue glow", ev = -0.7f, daylight = true,
        mix = floatArrayOf(0.96f, 0.08f, -0.04f, 0f, 1f, 0f, 0f, 0f, 1f), olive = 0.8f, saturation = 1.05f, contrast = 0.60f,
        gamma = Rgb(1.05f, 1.02f, 0.98f), black = Rgb(0.040f, 0.042f, 0.060f), white = Rgb(0.90f, 0.90f, 0.93f),
        glow = 0.80f, glowTint = Rgb(0.50f, 0.68f, 1f), grain = 0.25f, vignette = 0.75f, dust = 1f,
    ),
    GOLDEN(
        "Golden 200", "Warm, sunny holidays", ev = 0.3f, daylight = true,
        mix = floatArrayOf(0.90f, 0.14f, -0.04f, 0.05f, 0.95f, 0f, 0.02f, 0.10f, 0.88f), saturation = 1.12f, contrast = 0.25f,
        gamma = Rgb(0.88f, 0.98f, 1.18f), black = Rgb(0.045f, 0.030f, 0.020f), white = Rgb(1f, 0.97f, 0.88f),
        glow = 0.25f, glowTint = Rgb(1f, 0.85f, 0.6f), grain = 0.4f, vignette = 0.2f,
    ),
    SEASIDE(
        "Seaside", "Airy pastels", ev = 0.5f, daylight = true,
        mix = floatArrayOf(0.94f, 0.04f, 0.02f, 0.02f, 0.94f, 0.04f, 0f, 0.08f, 0.92f), saturation = 0.82f, contrast = 0.05f,
        gamma = Rgb(0.90f, 0.84f, 0.82f), black = Rgb(0.09f, 0.11f, 0.12f), white = Rgb(1f, 0.99f, 0.97f),
        glow = 0.25f, glowTint = Rgb(1f, 0.96f, 0.95f), grain = 0.2f,
    ),
    SLIDE(
        "Slide", "Vivid and deep", daylight = true,
        mix = floatArrayOf(1.06f, 0f, -0.06f, -0.05f, 1.08f, -0.03f, -0.10f, 0.04f, 1.06f), saturation = 1.22f, contrast = 0.65f,
        gamma = Rgb(1.06f, 1f, 1f), grain = 0.12f, vignette = 0.2f,
    ),
    CINEMA(
        "Cinema 800", "Teal nights, red halos",
        mix = floatArrayOf(1.08f, -0.02f, -0.06f, -0.02f, 1.00f, 0.02f, -0.06f, 0.12f, 0.94f), saturation = 1.08f, contrast = 0.60f,
        gamma = Rgb(1.12f, 0.96f, 0.86f), black = Rgb(0.005f, 0.025f, 0.045f), white = Rgb(1f, 0.96f, 0.88f),
        glow = 0.55f, glowTint = Rgb(1f, 0.22f, 0.10f), grain = 0.40f, vignette = 0.3f,
    ),
    PARTY(
        "Party", "Hard, green disposable", daylight = true,
        mix = floatArrayOf(0.96f, 0.06f, -0.02f, 0f, 1f, 0f, 0f, 0.12f, 0.88f), saturation = 1.10f, contrast = 0.60f,
        gamma = Rgb(1.02f, 0.92f, 1.06f), black = Rgb(0.02f, 0.045f, 0.03f), white = Rgb(1f, 1f, 0.92f),
        glow = 0.3f, glowTint = Rgb(1f, 0.95f, 0.85f), grain = 0.6f, vignette = 0.6f, dust = 0.25f, leak = 0.35f,
    ),
    INSTANT(
        "Instant", "Creamy, faded print", ev = 0.3f, daylight = true,
        mix = floatArrayOf(0.94f, 0.06f, 0f, 0.05f, 0.90f, 0.05f, 0.02f, 0.14f, 0.84f), saturation = 0.92f, contrast = 0.45f,
        gamma = Rgb(0.86f, 0.90f, 0.98f), black = Rgb(0.09f, 0.075f, 0.085f), white = Rgb(0.98f, 0.95f, 0.85f),
        glow = 0.3f, glowTint = Rgb(1f, 0.93f, 0.82f), grain = 0.15f, vignette = 0.25f,
    ),
    TOY(
        "Toy", "Plastic lens, light leaks", daylight = true,
        mix = floatArrayOf(1.05f, -0.02f, -0.03f, 0f, 1.04f, -0.04f, 0.04f, 0.06f, 0.90f), saturation = 1.25f, contrast = 0.55f,
        gamma = Rgb(1.08f, 0.95f, 1f), black = Rgb(0.02f, 0.01f, 0.06f), white = Rgb(1f, 0.98f, 0.86f),
        glow = 0.4f, grain = 0.35f, vignette = 0.95f, fringe = 0.0016f, dust = 0.15f, leak = 0.8f,
    ),
    DIGICAM(
        "Digicam", "Early 2000s pocket digital", ev = 0.3f,
        mix = floatArrayOf(1.02f, 0f, -0.02f, -0.02f, 1.02f, 0f, 0f, 0f, 1f), saturation = 1.06f, contrast = 0.40f,
        gamma = Rgb(1.04f, 0.99f, 0.92f), white = Rgb(0.97f, 1f, 1f),
        glow = 0.3f, glowTint = Rgb(0.9f, 0.85f, 1f), grain = 0.3f, fringe = 0.0008f,
    ),
    SILVER(
        "Silver", "Grainy black and white",
        mix = floatArrayOf(0.34f, 0.52f, 0.14f, 0.34f, 0.52f, 0.14f, 0.34f, 0.52f, 0.14f), contrast = 0.50f,
        black = Rgb(0.025f, 0.025f, 0.025f), white = Rgb(0.97f, 0.965f, 0.95f),
        glow = 0.3f, grain = 0.8f, vignette = 0.3f, dust = 0.15f,
    );

    /** Whether this is an old camera, as opposed to the two faithful ones. */
    val vintage get() = this != STANDARD && this != REAL

    /** The film's response: what a colour that reaches it develops into. */
    fun develop(c: Rgb): Rgb {
        if (!vintage) return c
        fun m(i: Int) = mix[i] * c.r + mix[i + 1] * c.g + mix[i + 2] * c.b
        val leaf = olive * maxOf(0f, c.g - maxOf(0.8f * c.r, c.b))
        val r = m(0) + 0.52f * leaf; val g = m(3) - 0.32f * leaf; val b = m(6)
        val l = 0.299f * r + 0.587f * g + 0.114f * b
        fun curve(v: Float, gamma: Float, lo: Float, hi: Float): Float {
            val x = (l + saturation * (v - l)).coerceIn(0f, 1f)
            val s = x + contrast * (x * x * (3 - 2 * x) - x)
            return lo + (hi - lo) * s.pow(gamma)
        }
        return Rgb(curve(r, gamma.r, black.r, white.r), curve(g, gamma.g, black.g, white.g), curve(b, gamma.b, black.b, white.b))
    }
}
