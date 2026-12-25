package com.smartcam.engine

/**
 * A composition principle the photographer can ask for.
 * [head] is the matching output of the trained network, or -1 where the
 * principle is purely geometric and only [CompositionRules] judges it.
 */
enum class Principle(val label: String, val hint: String, val head: Int) {
    AUTO("Auto", "Let the engine decide", -1),
    THIRDS("Rule of thirds", "Subject on a third line", -1),
    SYMMETRY("Symmetry", "Mirror both halves", 0),
    NEGATIVE_SPACE("Negative space", "Small subject, lots of room", 1),
    LEADING_LINES("Leading lines", "Lines that pull the eye in", 2),
    EMPHASIS("Emphasis", "One clear subject", 3),
    PATTERN("Pattern", "Fill the frame with rhythm", 4),
    BALANCE("Balance", "Even visual weight", -1),
    GOLDEN_RATIO("Golden ratio", "Subject on a phi line", -1);

    companion object {
        const val HEADS = 5
        /** What Auto may choose between: the principles the network can recognise. */
        val recognisable = entries.filter { it.head >= 0 }
    }
}
