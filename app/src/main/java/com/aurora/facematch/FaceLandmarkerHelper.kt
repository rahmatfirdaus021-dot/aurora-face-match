package com.aurora.facematch

import android.content.Context
import android.graphics.Bitmap
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarkerResult
import kotlin.math.max
import kotlin.math.min

object FaceLandmarkerHelper {

    data class LiveLandmarker(
        val landmarker: FaceLandmarker,
        val delegateLabel: String
    )

    fun createLive(
        context: Context,
        onResult: (FaceLandmarkerResult) -> Unit,
        onError: (String) -> Unit
    ): LiveLandmarker {
        fun build(delegate: Delegate): FaceLandmarker {
            val base = BaseOptions.builder()
                .setModelAssetPath("face_landmarker.task")
                .setDelegate(delegate)
                .build()
            val options = FaceLandmarker.FaceLandmarkerOptions.builder()
                .setBaseOptions(base)
                .setRunningMode(RunningMode.LIVE_STREAM)
                .setNumFaces(2)
                .setOutputFaceBlendshapes(true)
                .setResultListener { result, _ -> onResult(result) }
                .setErrorListener { err -> onError(err.message ?: "Error MediaPipe") }
                .build()
            return FaceLandmarker.createFromOptions(context, options)
        }

        return try {
            LiveLandmarker(build(Delegate.GPU), "GPU")
        } catch (_: Throwable) {
            // Fallback otomatis ke CPU agar aman di semua HP Android (termasuk PowerVR)
            LiveLandmarker(build(Delegate.CPU), "CPU")
        }
    }

    /** Validasi 1 wajah pada foto galeri & crop kotak wajah agar cocok dengan kamera */
    fun cropFaceFromPhoto(context: Context, photo: Bitmap): Result<Bitmap> {
        return runCatching {
            val base = BaseOptions.builder()
                .setModelAssetPath("face_landmarker.task")
                .setDelegate(Delegate.CPU)
                .build()
            val options = FaceLandmarker.FaceLandmarkerOptions.builder()
                .setBaseOptions(base)
                .setRunningMode(RunningMode.IMAGE)
                .setNumFaces(2)
                .build()

            FaceLandmarker.createFromOptions(context, options).use { detector ->
                val result = detector.detect(BitmapImageBuilder(photo).build())
                val faces = result.faceLandmarks()
                require(faces.isNotEmpty()) { "Tidak ada wajah terdeteksi di foto acuan." }
                require(faces.size == 1) { "Foto acuan wajib hanya berisi 1 wajah." }
                cropByLandmarks(photo, faces[0])
            }
        }
    }

    fun cropByLandmarks(
        src: Bitmap,
        lm: List<com.google.mediapipe.tasks.components.containers.NormalizedLandmark>
    ): Bitmap {
        var minX = 1f
        var maxX = 0f
        var minY = 1f
        var maxY = 0f
        for (p in lm) {
            if (p.x() < minX) minX = p.x()
            if (p.x() > maxX) maxX = p.x()
            if (p.y() < minY) minY = p.y()
            if (p.y() > maxY) maxY = p.y()
        }
        val w = src.width.toFloat()
        val h = src.height.toFloat()
        val cx = 0.5f * (minX + maxX) * w
        val cy = 0.5f * (minY + maxY) * h
        val side = max((maxX - minX) * w, (maxY - minY) * h) * 1.35f
        val clampedSide = side.coerceIn(64f, min(w, h))

        val left = (cx - clampedSide * 0.5f).toInt().coerceIn(0, (src.width - clampedSide.toInt()).coerceAtLeast(0))
        val top = (cy - clampedSide * 0.5f).toInt().coerceIn(0, (src.height - clampedSide.toInt()).coerceAtLeast(0))
        val sizeInt = clampedSide.toInt().coerceIn(1, min(src.width - left, src.height - top))
        return Bitmap.createBitmap(src, left, top, sizeInt, sizeInt)
    }
}
