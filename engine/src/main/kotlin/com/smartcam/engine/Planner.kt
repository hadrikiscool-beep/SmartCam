package com.smartcam.engine

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sqrt

/** What the network says about one crop. */
class NetScore(
    /** How professionally framed it looks, in standard deviations from a random crop of the same size. */
    val quality: Float,
    /** Match with each recognisable principle, in standard deviations from the average photo. */
    val principles: FloatArray,
)

interface CropScorer {
    fun score(frame: Frame, crops: List<Crop>): List<NetScore>
}

/** The framing to aim for. */
class Plan(val crop: Crop, val principle: Principle, val score: Int)

/** Searches the crops of a view for the best photo in it. */
class Planner(private val scorer: CropScorer) {

    /** Looks for the best photo anywhere in the current view, at up to 2x closer. */
    fun survey(frame: Frame, principle: Principle, allowZoom: Boolean = true): Plan {
        val crops = ArrayList<Crop>()
        crops += Crop.FULL
        if (allowZoom) for ((size, steps) in listOf(0.85f to 3, 0.7f to 5, 0.6f to 5, 0.5f to 5)) {
            val room = 1f - size
            for (y in 0 until steps) for (x in 0 until steps) {
                crops += Crop(0.5f + room * (x / (steps - 1f) - 0.5f), 0.5f + room * (y / (steps - 1f) - 0.5f), size)
            }
        }
        // Reaching for a corner costs the user effort, so it has to be worth it.
        return choose(frame, principle, crops, effort = 0.6f)
    }

    /** Looks for a small shift that improves an already chosen framing. */
    fun refine(frame: Frame, principle: Principle): Plan {
        val room = 1f - REFINE_SIZE
        val steps = 5
        val crops = List(steps * steps) {
            Crop(0.5f + room * ((it % steps) / (steps - 1f) - 0.5f), 0.5f + room * ((it / steps) / (steps - 1f) - 0.5f), REFINE_SIZE)
        }
        return choose(frame, principle, crops, effort = 2f)
    }

    private fun choose(frame: Frame, wanted: Principle, crops: List<Crop>, effort: Float): Plan {
        val net = scorer.score(frame, crops)
        val maps = SceneMaps(frame)
        val principle = if (wanted == Principle.AUTO) recognise(net) else wanted
        val rule = standardise(FloatArray(crops.size) { CompositionRules.score(principle, maps, crops[it]) })
        // An explicit request outweighs general quality; in Auto the principle is only a nudge.
        val asked = wanted != Principle.AUTO
        val ruleWeight = if (principle == Principle.AUTO) 0f else if (asked) 1f else 0.3f
        val headWeight = if (principle.head < 0) 0f else if (asked) 0.7f else 0.2f
        val total = FloatArray(crops.size) { i ->
            val c = crops[i]
            val reach = (abs(c.cx - 0.5f) + abs(c.cy - 0.5f)) / c.size
            val head = if (principle.head < 0) 0f else net[i].principles[principle.head]
            // A pattern is meant to run off the edges; anything else should not be sliced through.
            val cut = if (principle == Principle.PATTERN) 0f else CompositionRules.cutsSubject(maps, c)
            net[i].quality + ruleWeight * rule[i] + headWeight * head - effort * reach - 1.5f * cut -
                4f * CompositionRules.losesSubject(maps, c) + if (c.size == 1f) STAY else 0f
        }
        val best = total.indices.maxBy { total[it] }
        // Logistic of the quality in standard deviations: an average framing reads 50.
        val shown = 100f / (1f + exp(-1.1f * (net[best].quality + (ruleWeight * rule[best] + headWeight * 0.5f) * 0.5f)))
        return Plan(crops[best], principle, Math.round(shown).coerceIn(1, 99))
    }

    /** In Auto, picks the principle this scene already leans towards, if any stands out. */
    private fun recognise(net: List<NetScore>): Principle {
        val best = Principle.recognisable.maxBy { p -> net.map { it.principles[p.head] }.average() }
        val strength = net.map { it.principles[best.head] }.average()
        return if (strength > 0.8) best else Principle.AUTO
    }

    private fun standardise(v: FloatArray): FloatArray {
        val mean = v.average().toFloat()
        // The floor stops noise in a featureless scene from being blown up into a preference.
        val sd = maxOf(0.05f, sqrt(v.map { (it - mean) * (it - mean) }.average()).toFloat())
        return FloatArray(v.size) { (v[it] - mean) / sd }
    }

    companion object {
        /** The best of many crops looks good partly by luck, so a crop must beat the untouched view by this much. */
        private const val STAY = 1f

        /** After zooming, the view keeps this much slack around the framing so it can still be nudged. */
        const val REFINE_SIZE = 0.88f
    }
}
