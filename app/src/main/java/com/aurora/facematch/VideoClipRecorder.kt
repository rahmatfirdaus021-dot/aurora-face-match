package com.aurora.facematch

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class RecordedClipMeta(
    val id: String,
    val label: String,
    val kind: String, // "RGB" or "ACTION"
    val actionName: String,
    val actionIndex: Int,
    val tempFile: File,
    val frameCount: Int
)

/**
 * Merekam klip video MP4 (H.264, tanpa suara & tanpa teks overlay) langsung dari
 * bitmap upright+mirror hasil ImageAnalysis sehingga aman dari konflik UseCase CameraX.
 */
class VideoClipSessionRecorder(
    context: Context,
    val sessionId: Long
) {
    private val appContext = context.applicationContext
    private val pendingDir = File(appContext.cacheDir, "aurora_pending/$sessionId")
    private val executor = Executors.newSingleThreadExecutor()
    private val lastOfferedMs = AtomicLong(0L)
    private val pendingFrames = AtomicInteger(0)

    private var activeEncoder: ActiveClipEncoder? = null
    private val completedClips = mutableListOf<RecordedClipMeta>()

    @Volatile
    private var closed = false

    init {
        runCatching { pendingDir.mkdirs() }
    }

    fun startClip(
        id: String,
        label: String,
        kind: String,
        actionName: String = "",
        actionIndex: Int = -1
    ) {
        if (closed) return
        lastOfferedMs.set(0L)
        executor.execute {
            if (closed) return@execute
            finishActiveLocked()
            val outFile = File(pendingDir, "$id.mp4")
            if (outFile.exists()) outFile.delete()
            activeEncoder = ActiveClipEncoder(
                id = id,
                label = label,
                kind = kind,
                actionName = actionName,
                actionIndex = actionIndex,
                outputFile = outFile
            )
        }
    }

    fun offerFrame(source: Bitmap, timestampMs: Long = SystemClock.uptimeMillis()) {
        if (closed) return
        val prev = lastOfferedMs.get()
        // ~12 fps agar ukuran file kecil & RAM ringan
        if (prev > 0L && timestampMs - prev < 80L) return
        if (pendingFrames.get() >= MAX_QUEUED_FRAMES) return
        if (!lastOfferedMs.compareAndSet(prev, timestampMs)) return

        val scaled = runCatching { scaleForEncoding(source, MAX_DIM) }.getOrNull() ?: return
        pendingFrames.incrementAndGet()
        executor.execute {
            try {
                if (!closed) {
                    activeEncoder?.encodeFrame(scaled, timestampMs)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Gagal encode frame: ${t.message}")
            } finally {
                pendingFrames.decrementAndGet()
                if (scaled !== source && !scaled.isRecycled) {
                    scaled.recycle()
                }
            }
        }
    }

    fun endCurrentClip() {
        if (closed) return
        executor.execute {
            finishActiveLocked()
        }
    }

    /**
     * Selesaikan seluruh encoding, pindahkan klip valid ke penyimpanan permanen,
     * dan kembalikan daftar meta yang siap dihubungkan ke Riwayat.
     * Harus dipanggil di background thread (Dispatchers.IO).
     */
    fun commitToPermanent(): List<RecordedClipMeta> {
        if (closed) return emptyList()
        closed = true
        val targetDir = VideoClipStore.sessionDir(appContext, sessionId)
        val result = mutableListOf<RecordedClipMeta>()
        runCatching {
            executor.execute { finishActiveLocked() }
            executor.shutdown()
            executor.awaitTermination(15L, TimeUnit.SECONDS)

            if (completedClips.isNotEmpty()) {
                targetDir.mkdirs()
                for (clip in completedClips) {
                    if (!clip.tempFile.exists() || clip.tempFile.length() == 0L) continue
                    val dest = File(targetDir, clip.tempFile.name)
                    if (dest.exists()) dest.delete()
                    val moved = clip.tempFile.renameTo(dest)
                    val finalFile = if (moved) {
                        dest
                    } else {
                        clip.tempFile.copyTo(dest, overwrite = true)
                        clip.tempFile.delete()
                        dest
                    }
                    result.add(clip.copy(tempFile = finalFile))
                }
            }
        }.onFailure { err ->
            Log.w(TAG, "Gagal commit video sesi: ${err.message}")
        }
        runCatching { pendingDir.deleteRecursively() }
        return result
    }

    /**
     * Hentikan rekaman & buang seluruh file sementara (mis. saat pengguna menekan Batal).
     */
    fun discard() {
        if (closed) return
        closed = true
        executor.execute {
            activeEncoder?.abort()
            activeEncoder = null
            completedClips.clear()
        }
        executor.shutdown()
        Thread {
            runCatching { executor.awaitTermination(5L, TimeUnit.SECONDS) }
            runCatching { pendingDir.deleteRecursively() }
        }.start()
    }

    private fun finishActiveLocked() {
        val enc = activeEncoder ?: return
        activeEncoder = null
        val meta = runCatching { enc.finish() }
            .onFailure { Log.w(TAG, "Gagal menutup encoder: ${it.message}") }
            .getOrNull()
        if (meta != null) {
            completedClips.add(meta)
        } else {
            runCatching { if (enc.outputFile.exists()) enc.outputFile.delete() }
        }
    }

    private class ActiveClipEncoder(
        private val id: String,
        private val label: String,
        private val kind: String,
        private val actionName: String,
        private val actionIndex: Int,
        val outputFile: File
    ) {
        private var codec: MediaCodec? = null
        private var muxer: MediaMuxer? = null
        private var trackIndex = -1
        private var muxerStarted = false
        private var width = 0
        private var height = 0
        private var startTsMs = 0L
        private var lastPtsUs = -1L
        private var frameCount = 0
        private var lastBitmapCopy: Bitmap? = null
        private var pixelBuffer: IntArray? = null
        private var failed = false

        fun encodeFrame(bitmap: Bitmap, tsMs: Long) {
            if (failed) return
            if (codec == null) {
                if (!initEncoder(bitmap.width, bitmap.height, tsMs)) {
                    failed = true
                    return
                }
            }
            val c = codec ?: return
            val frame = if (bitmap.width == width && bitmap.height == height) {
                bitmap
            } else {
                Bitmap.createScaledBitmap(bitmap, width, height, true)
            }
            try {
                val rawPtsUs = ((tsMs - startTsMs).coerceAtLeast(0L)) * 1000L
                val ptsUs = if (rawPtsUs <= lastPtsUs) lastPtsUs + DEFAULT_FRAME_US else rawPtsUs
                lastPtsUs = ptsUs
                queueBitmap(c, frame, ptsUs)
                drainEncoder(c, endOfStream = false)
                frameCount++

                lastBitmapCopy?.recycle()
                lastBitmapCopy = frame.copy(Bitmap.Config.ARGB_8888, false)
            } finally {
                if (frame !== bitmap && !frame.isRecycled) {
                    frame.recycle()
                }
            }
        }

        fun finish(): RecordedClipMeta? {
            val c = codec
            if (c == null || failed || frameCount == 0) {
                releaseResources()
                return null
            }
            return try {
                // Pastikan durasi MP4 valid bila aksi berlangsung sangat singkat
                val last = lastBitmapCopy
                if (frameCount == 1 && last != null) {
                    val extraPtsUs = lastPtsUs + 220_000L
                    lastPtsUs = extraPtsUs
                    queueBitmap(c, last, extraPtsUs)
                    drainEncoder(c, endOfStream = false)
                    frameCount++
                }
                val eosIdx = c.dequeueInputBuffer(TIMEOUT_US)
                if (eosIdx >= 0) {
                    c.queueInputBuffer(
                        eosIdx,
                        0,
                        0,
                        lastPtsUs + DEFAULT_FRAME_US,
                        MediaCodec.BUFFER_FLAG_END_OF_STREAM
                    )
                }
                drainEncoder(c, endOfStream = true)
                releaseResources()
                if (outputFile.exists() && outputFile.length() > 0L && muxerStarted) {
                    RecordedClipMeta(
                        id = id,
                        label = label,
                        kind = kind,
                        actionName = actionName,
                        actionIndex = actionIndex,
                        tempFile = outputFile,
                        frameCount = frameCount
                    )
                } else {
                    null
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Error finish clip $id: ${t.message}")
                releaseResources()
                null
            }
        }

        fun abort() {
            failed = true
            releaseResources()
            runCatching { if (outputFile.exists()) outputFile.delete() }
        }

        private fun initEncoder(srcW: Int, srcH: Int, tsMs: Long): Boolean {
            return runCatching {
                width = (srcW and 1.inv()).coerceAtLeast(16)
                height = (srcH and 1.inv()).coerceAtLeast(16)
                startTsMs = tsMs

                val format = MediaFormat.createVideoFormat(MIME_TYPE, width, height).apply {
                    setInteger(
                        MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
                    )
                    setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
                    setInteger(MediaFormat.KEY_FRAME_RATE, FRAME_RATE)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                }

                val enc = MediaCodec.createEncoderByType(MIME_TYPE)
                enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                enc.start()

                val mx = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                codec = enc
                muxer = mx
                pixelBuffer = IntArray(width * height)
                true
            }.onFailure { err ->
                Log.w(TAG, "Gagal init MediaCodec: ${err.message}")
                releaseResources()
            }.getOrDefault(false)
        }

        private fun queueBitmap(enc: MediaCodec, bmp: Bitmap, ptsUs: Long) {
            val inIdx = enc.dequeueInputBuffer(TIMEOUT_US)
            if (inIdx < 0) return

            val pixels = pixelBuffer ?: IntArray(width * height).also { pixelBuffer = it }
            bmp.getPixels(pixels, 0, width, 0, 0, width, height)

            val image = enc.getInputImage(inIdx)
            val byteCount: Int
            if (image != null) {
                try {
                    fillYuvImage(image, pixels, width, height)
                    byteCount = width * height * 3 / 2
                } finally {
                    image.close()
                }
            } else {
                val buf = enc.getInputBuffer(inIdx) ?: return
                buf.clear()
                fillNv12Buffer(buf, pixels, width, height)
                byteCount = buf.position()
            }
            enc.queueInputBuffer(inIdx, 0, byteCount, ptsUs, 0)
        }

        private fun drainEncoder(enc: MediaCodec, endOfStream: Boolean) {
            val info = MediaCodec.BufferInfo()
            val mx = muxer ?: return
            var retries = 0
            while (true) {
                val outIdx = enc.dequeueOutputBuffer(info, if (endOfStream) TIMEOUT_US else 0L)
                when {
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (!endOfStream) break
                        retries++
                        if (retries > 25) break
                    }

                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (!muxerStarted) {
                            trackIndex = mx.addTrack(enc.outputFormat)
                            mx.start()
                            muxerStarted = true
                        }
                    }

                    outIdx >= 0 -> {
                        val outBuf = enc.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0 &&
                            (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                        ) {
                            if (!muxerStarted) {
                                trackIndex = mx.addTrack(enc.outputFormat)
                                mx.start()
                                muxerStarted = true
                            }
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            mx.writeSampleData(trackIndex, outBuf, info)
                        }
                        enc.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            break
                        }
                    }
                }
            }
        }

        private fun releaseResources() {
            lastBitmapCopy?.recycle()
            lastBitmapCopy = null
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            codec = null
            if (muxerStarted) {
                runCatching { muxer?.stop() }
            }
            runCatching { muxer?.release() }
            muxer = null
            pixelBuffer = null
        }
    }

    companion object {
        private const val TAG = "VideoClipRecorder"
        private const val MIME_TYPE = MediaFormat.MIMETYPE_VIDEO_AVC
        private const val MAX_DIM = 480
        private const val FRAME_RATE = 12
        private const val BIT_RATE = 900_000
        private const val DEFAULT_FRAME_US = 83_333L
        private const val TIMEOUT_US = 10_000L
        private const val MAX_QUEUED_FRAMES = 5

        private fun scaleForEncoding(src: Bitmap, maxDim: Int): Bitmap {
            val w = src.width
            val h = src.height
            val longest = maxOf(w, h)
            val scale = if (longest > maxDim) maxDim.toFloat() / longest else 1f
            val targetW = ((w * scale).toInt() and 1.inv()).coerceAtLeast(16)
            val targetH = ((h * scale).toInt() and 1.inv()).coerceAtLeast(16)
            return if (targetW == w && targetH == h) {
                src.copy(Bitmap.Config.ARGB_8888, false)
            } else {
                Bitmap.createScaledBitmap(src, targetW, targetH, true)
            }
        }

        private fun fillYuvImage(
            image: android.media.Image,
            pixels: IntArray,
            width: Int,
            height: Int
        ) {
            val yPlane = image.planes[0]
            val uPlane = image.planes[1]
            val vPlane = image.planes[2]

            val yBuf = yPlane.buffer
            val uBuf = uPlane.buffer
            val vBuf = vPlane.buffer

            val yRowStride = yPlane.rowStride
            val yPixStride = yPlane.pixelStride
            val uRowStride = uPlane.rowStride
            val uPixStride = uPlane.pixelStride
            val vRowStride = vPlane.rowStride
            val vPixStride = vPlane.pixelStride

            var idx = 0
            for (y in 0 until height) {
                val yBase = y * yRowStride
                val uvY = y shr 1
                val uBase = uvY * uRowStride
                val vBase = uvY * vRowStride
                for (x in 0 until width) {
                    val argb = pixels[idx++]
                    val r = (argb shr 16) and 0xFF
                    val g = (argb shr 8) and 0xFF
                    val b = argb and 0xFF

                    val luma = (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).coerceIn(16, 235)
                    val yOff = yBase + x * yPixStride
                    if (yOff < yBuf.limit()) {
                        yBuf.put(yOff, luma.toByte())
                    }
                    if ((y and 1) == 0 && (x and 1) == 0) {
                        val uvX = x shr 1
                        val u = (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).coerceIn(16, 240)
                        val v = (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).coerceIn(16, 240)
                        val uOff = uBase + uvX * uPixStride
                        val vOff = vBase + uvX * vPixStride
                        if (uOff < uBuf.limit()) uBuf.put(uOff, u.toByte())
                        if (vOff < vBuf.limit()) vBuf.put(vOff, v.toByte())
                    }
                }
            }
        }

        private fun fillNv12Buffer(
            buf: ByteBuffer,
            pixels: IntArray,
            width: Int,
            height: Int
        ) {
            val frameSize = width * height
            var idx = 0
            for (y in 0 until height) {
                for (x in 0 until width) {
                    val argb = pixels[idx++]
                    val r = (argb shr 16) and 0xFF
                    val g = (argb shr 8) and 0xFF
                    val b = argb and 0xFF
                    val luma = (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).coerceIn(16, 235)
                    if (buf.hasRemaining()) buf.put(luma.toByte())
                }
            }
            var uvPos = frameSize
            for (y in 0 until height step 2) {
                for (x in 0 until width step 2) {
                    val argb = pixels[y * width + x]
                    val r = (argb shr 16) and 0xFF
                    val g = (argb shr 8) and 0xFF
                    val b = argb and 0xFF
                    val u = (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).coerceIn(16, 240)
                    val v = (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).coerceIn(16, 240)
                    if (buf.remaining() >= 2 && uvPos + 1 < buf.limit()) {
                        buf.put(u.toByte())
                        buf.put(v.toByte())
                    }
                    uvPos += 2
                }
            }
        }
    }
}

object VideoClipStore {
    private const val ROOT_FOLDER = "aurora_videos"

    fun rootDir(context: Context): File = File(context.filesDir, ROOT_FOLDER)

    fun sessionDir(context: Context, sessionId: Long): File =
        File(rootDir(context), sessionId.toString())

    fun deleteSession(context: Context, sessionId: Long) {
        runCatching {
            val dir = sessionDir(context, sessionId)
            if (dir.exists()) dir.deleteRecursively()
        }
    }

    fun deleteAll(context: Context) {
        runCatching {
            val root = rootDir(context)
            if (root.exists()) root.deleteRecursively()
            val pending = File(context.cacheDir, "aurora_pending")
            if (pending.exists()) pending.deleteRecursively()
        }
    }

    fun saveToGallery(context: Context, sourcePath: String, displayName: String): Result<String> {
        return runCatching {
            val src = File(sourcePath)
            require(src.exists() && src.length() > 0L) { "File video tidak ditemukan." }
            val safeName = displayName
                .replace(Regex("[^a-zA-Z0-9_-]"), "_")
                .trim('_')
                .ifBlank { "aurora_clip" } + ".mp4"

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, safeName)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(
                        MediaStore.Video.Media.RELATIVE_PATH,
                        "${Environment.DIRECTORY_MOVIES}/AuroraFaceMatch"
                    )
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                    ?: error("Gagal membuat file di Galeri.")
                try {
                    resolver.openOutputStream(uri)?.use { out ->
                        FileInputStream(src).use { input ->
                            input.copyTo(out)
                        }
                    } ?: error("Gagal menulis video ke Galeri.")
                    val ready = ContentValues().apply {
                        put(MediaStore.Video.Media.IS_PENDING, 0)
                    }
                    resolver.update(uri, ready, null, null)
                } catch (t: Throwable) {
                    runCatching { resolver.delete(uri, null, null) }
                    throw t
                }
                "Movies/AuroraFaceMatch/$safeName"
            } else {
                val dir = File(
                    context.getExternalFilesDir(Environment.DIRECTORY_MOVIES),
                    "AuroraFaceMatch"
                ).apply { mkdirs() }
                val dest = File(dir, safeName)
                src.copyTo(dest, overwrite = true)
                dest.absolutePath
            }
        }
    }
}
