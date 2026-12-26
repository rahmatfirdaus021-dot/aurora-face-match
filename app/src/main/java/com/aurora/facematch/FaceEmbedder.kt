package com.aurora.facematch

import android.content.Context
import android.graphics.Bitmap
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import java.io.Closeable

class FaceEmbedder(context: Context) : Closeable {
    private val inputSize = 112

    private val model = CompiledModel.create(
        context.assets,
        "mobilefacenet.tflite",
        CompiledModel.Options(Accelerator.CPU)
    )
    private val inputBuffers = model.createInputBuffers()
    private val outputBuffers = model.createOutputBuffers()

    @Synchronized
    fun extractEmbedding(faceCrop: Bitmap): FloatArray {
        val resized = Bitmap.createScaledBitmap(faceCrop, inputSize, inputSize, true)
        val pixels = IntArray(inputSize * inputSize)
        resized.getPixels(pixels, 0, inputSize, 0, 0, inputSize, inputSize)

        val input = FloatArray(inputSize * inputSize * 3)
        for (i in pixels.indices) {
            val px = pixels[i]
            val r = ((px shr 16) and 0xFF)
            val g = ((px shr 8) and 0xFF)
            val b = (px and 0xFF)
            // Normalisasi standar MobileFaceNet: [-1.0, 1.0]
            input[i * 3] = (r - 128f) / 128f
            input[i * 3 + 1] = (g - 128f) / 128f
            input[i * 3 + 2] = (b - 128f) / 128f
        }

        inputBuffers[0].writeFloat(input)
        model.run(inputBuffers, outputBuffers)
        val raw = outputBuffers[0].readFloat()
        return FaceMath.l2Normalize(raw)
    }

    override fun close() {
        inputBuffers.forEach { it.close() }
        outputBuffers.forEach { it.close() }
        model.close()
    }
}
