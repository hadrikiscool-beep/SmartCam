package com.smartcam.engine

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.ByteBuffer
import java.nio.ByteOrder

private fun session(model: ByteArray, threads: Int): OrtSession {
    val options = OrtSession.SessionOptions()
    options.setIntraOpNumThreads(threads)
    return OrtEnvironment.getEnvironment().createSession(model, options)
}

/** The runtime copies any other kind of buffer one number at a time. */
private fun direct(v: FloatArray) =
    ByteBuffer.allocateDirect(v.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(v); rewind() }

private fun floats(meta: Map<String, String>, key: String) =
    requireNotNull(meta[key]) { "model has no $key" }.split(",").map { it.toFloat() }.toFloatArray()

/** The trained composition network. Its calibration tables travel in the model's metadata. */
class OnnxCropScorer(model: ByteArray, threads: Int = 4) : CropScorer, AutoCloseable {
    private val session = session(model, threads)
    private val meta = session.metadata.customMetadata
    private val size = meta.getValue("input_size").toInt()
    private val scales = floats(meta, "scales")
    private val qualityMean = floats(meta, "quality_mean")
    private val qualityStd = floats(meta, "quality_std")
    private val headMean = floats(meta, "head_mean")
    private val headStd = floats(meta, "head_std")

    override fun score(frame: Frame, crops: List<Crop>): List<NetScore> = crops.chunked(BATCH).flatMap { batch ->
        val pixels = 3 * size * size
        val input = FloatArray(batch.size * pixels)
        batch.forEachIndexed { i, c -> frame.sampleCrop(c, size, input, i * pixels) }
        val shape = longArrayOf(batch.size.toLong(), 3, size.toLong(), size.toLong())
        OnnxTensor.createTensor(OrtEnvironment.getEnvironment(), direct(input), shape).use { tensor ->
            session.run(mapOf("image" to tensor)).use { out ->
                @Suppress("UNCHECKED_CAST") val rows = out[0].value as Array<FloatArray>
                rows.mapIndexed { i, row ->
                    // Any crop of a good photo loses something, more so when smaller. Judging each
                    // crop against others of its size removes that bias towards never zooming.
                    val q = (row[0] - at(qualityMean, batch[i].size)) / at(qualityStd, batch[i].size)
                    NetScore(q, FloatArray(Principle.HEADS) { (row[it + 1] - headMean[it]) / headStd[it] })
                }
            }
        }
    }

    /** Linear interpolation in a table indexed by crop size. */
    private fun at(table: FloatArray, s: Float): Float {
        if (s <= scales.first()) return table.first()
        for (i in 1 until scales.size) if (s <= scales[i]) {
            val t = (s - scales[i - 1]) / (scales[i] - scales[i - 1])
            return table[i - 1] + t * (table[i] - table[i - 1])
        }
        return table.last()
    }

    override fun close() = session.close()

    private companion object { const val BATCH = 16 }
}

/** The trained grading network. */
class OnnxLookModel(model: ByteArray, threads: Int = 2) : LookModel, AutoCloseable {
    private val session = session(model, threads)
    private val size = session.metadata.customMetadata.getValue("input_size").toInt()

    override fun suggest(frame: Frame): Look {
        val input = FloatArray(3 * size * size)
        frame.sampleCrop(Crop.FULL, size, input, 0)
        val shape = longArrayOf(1, 3, size.toLong(), size.toLong())
        return OnnxTensor.createTensor(OrtEnvironment.getEnvironment(), direct(input), shape).use { tensor ->
            session.run(mapOf("image" to tensor)).use { out ->
                @Suppress("UNCHECKED_CAST") val v = (out[0].value as Array<FloatArray>)[0]
                Look(v[0], v[1], v[2], v[3])
            }
        }
    }

    override fun close() = session.close()
}
