package com.aurora.facematch

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

enum class VideoQuality(
    val label: String,
    val shortLabel: String,
    val maxDim: Int,
    val fps: Int,
    val bitRate: Int,
    val analysisWidth: Int,
    val analysisHeight: Int
) {
    SD_480P(
        label = "480p",
        shortLabel = "480p",
        maxDim = 640,
        fps = 24,
        bitRate = 1_500_000,
        analysisWidth = 640,
        analysisHeight = 480
    ),
    HD_720P(
        label = "720p (HD)",
        shortLabel = "720p",
        maxDim = 1280,
        fps = 24,
        bitRate = 3_500_000,
        analysisWidth = 1280,
        analysisHeight = 720
    ),
    FHD_1080P(
        label = "1080p (Full HD)",
        shortLabel = "1080p",
        maxDim = 1920,
        fps = 30,
        bitRate = 6_000_000,
        analysisWidth = 1920,
        analysisHeight = 1080
    );

    companion object {
        fun fromName(name: String?): VideoQuality =
            entries.firstOrNull { it.name == name } ?: HD_720P
    }
}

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
 * Merekam klip video MP4 (H.264, polos tanpa suara & tanpa teks overlay) langsung dari
 * bitmap upright+mirror hasil ImageAnalysis sehingga aman dari konflik UseCase CameraX.
 *
 * Menggunakan MediaCodec Input Surface (EGL14 + GLES20 + eglPresentationTimeANDROID) agar
 * encoding 720p/1080p tetap mulus tanpa loop piksel CPU, dengan fallback otomatis ke buffer YUV.
 */
class VideoClipSessionRecorder(
    context: Context,
    val sessionId: Long,
    val quality: VideoQuality = VideoQuality.HD_720P
) {
    private val appContext = context.applicationContext
    private val pendingDir = File(appContext.cacheDir, "aurora_pending/$sessionId")
    private val executor = Executors.newSingleThreadExecutor()
    private val lastOfferedMs = AtomicLong(0L)
    private val pendingFrames = AtomicInteger(0)
    private val clipTokenGen = AtomicLong(0L)
    private val activeClipToken = AtomicLong(0L)
    private val minFrameIntervalMs = (1000L / quality.fps - 5L).coerceAtLeast(20L)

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
        val token = clipTokenGen.incrementAndGet()
        activeClipToken.set(token)
        lastOfferedMs.set(0L)
        executor.execute {
            if (closed) return@execute
            finishActiveLocked()
            if (activeClipToken.get() != token) return@execute
            val outFile = File(pendingDir, "$id.mp4")
            if (outFile.exists()) outFile.delete()
            activeEncoder = ActiveClipEncoder(
                clipToken = token,
                id = id,
                label = label,
                kind = kind,
                actionName = actionName,
                actionIndex = actionIndex,
                quality = quality,
                outputFile = outFile
            )
        }
    }

    fun offerFrame(source: Bitmap, timestampMs: Long = SystemClock.uptimeMillis()) {
        if (closed) return
        val token = activeClipToken.get()
        if (token == 0L) return

        val prev = lastOfferedMs.get()
        if (prev > 0L && timestampMs - prev < minFrameIntervalMs) return
        if (pendingFrames.get() >= MAX_QUEUED_FRAMES) return
        if (!lastOfferedMs.compareAndSet(prev, timestampMs)) return

        val scaled = runCatching { scaleForEncoding(source, quality.maxDim) }.getOrNull() ?: return
        pendingFrames.incrementAndGet()
        executor.execute {
            try {
                if (activeEncoder?.clipToken == token) {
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
        // Langsung nonaktifkan token secara sinkron agar frame berikutnya tidak ikut masuk klip lama
        activeClipToken.set(0L)
        lastOfferedMs.set(0L)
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
        activeClipToken.set(0L)
        val targetDir = VideoClipStore.sessionDir(appContext, sessionId)
        val result = mutableListOf<RecordedClipMeta>()
        runCatching {
            executor.execute { finishActiveLocked() }
            executor.shutdown()
            executor.awaitTermination(20L, TimeUnit.SECONDS)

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
        activeClipToken.set(0L)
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
        val clipToken: Long,
        private val id: String,
        private val label: String,
        private val kind: String,
        private val actionName: String,
        private val actionIndex: Int,
        private val quality: VideoQuality,
        val outputFile: File
    ) {
        private val defaultFrameUs = (1_000_000L / quality.fps).coerceAtLeast(16_667L)

        private var codec: MediaCodec? = null
        private var muxer: MediaMuxer? = null
        private var inputSurface: EglBitmapSurface? = null
        private var useSurface = false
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
                val ptsUs = if (rawPtsUs <= lastPtsUs) lastPtsUs + defaultFrameUs else rawPtsUs
                lastPtsUs = ptsUs

                val surface = inputSurface
                if (useSurface && surface != null) {
                    drainEncoder(c, endOfStream = false)
                    surface.drawBitmap(frame, ptsUs * 1000L)
                    drainEncoder(c, endOfStream = false)
                    frameCount++
                } else {
                    queueBitmapYuv(c, frame, ptsUs)
                    drainEncoder(c, endOfStream = false)
                    frameCount++
                    lastBitmapCopy?.recycle()
                    lastBitmapCopy = frame.copy(Bitmap.Config.ARGB_8888, false)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Gagal encode frame ($id, surface=$useSurface): ${t.message}")
                if (useSurface && frameCount == 0) {
                    // Coba fallback ke YUV jika encoder Surface gagal di frame pertama
                    releaseResources()
                    startTsMs = tsMs
                    lastPtsUs = -1L
                    if (initBufferEncoder(bitmap.width, bitmap.height, tsMs)) {
                        encodeFrame(bitmap, tsMs)
                        return
                    }
                }
                failed = true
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
                if (frameCount == 1) {
                    val extraPtsUs = lastPtsUs + 220_000L
                    lastPtsUs = extraPtsUs
                    val surface = inputSurface
                    if (useSurface && surface != null) {
                        drainEncoder(c, endOfStream = false)
                        surface.redrawLast(extraPtsUs * 1000L)
                        drainEncoder(c, endOfStream = false)
                        frameCount++
                    } else {
                        val last = lastBitmapCopy
                        if (last != null && !last.isRecycled) {
                            queueBitmapYuv(c, last, extraPtsUs)
                            drainEncoder(c, endOfStream = false)
                            frameCount++
                        }
                    }
                }

                if (useSurface) {
                    c.signalEndOfInputStream()
                } else {
                    val eosIdx = c.dequeueInputBuffer(TIMEOUT_US)
                    if (eosIdx >= 0) {
                        c.queueInputBuffer(
                            eosIdx,
                            0,
                            0,
                            lastPtsUs + defaultFrameUs,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM
                        )
                    }
                }
                drainEncoder(c, endOfStream = true)
                val hadMuxerStarted = muxerStarted
                releaseResources()
                val fileLen = if (outputFile.exists()) outputFile.length() else 0L
                if (fileLen > 0L && hadMuxerStarted) {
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
                    Log.w(TAG, "Clip $id dibuang (frames=$frameCount, muxerStarted=$hadMuxerStarted, size=$fileLen)")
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
            if (initSurfaceEncoder(srcW, srcH, tsMs)) {
                Log.i(TAG, "Clip $id memakai Surface EGL ${width}x${height} @ ${quality.fps}fps")
                return true
            }
            Log.i(TAG, "Clip $id fallback ke buffer YUV")
            return initBufferEncoder(srcW, srcH, tsMs)
        }

        private fun initSurfaceEncoder(srcW: Int, srcH: Int, tsMs: Long): Boolean {
            return runCatching {
                val alignedW = (srcW and 1.inv()).coerceAtLeast(16)
                val alignedH = (srcH and 1.inv()).coerceAtLeast(16)
                width = alignedW
                height = alignedH
                startTsMs = tsMs

                val format = MediaFormat.createVideoFormat(MIME_TYPE, width, height).apply {
                    setInteger(
                        MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                    )
                    setInteger(MediaFormat.KEY_BIT_RATE, quality.bitRate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, quality.fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                        setInteger(
                            MediaFormat.KEY_BITRATE_MODE,
                            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                        )
                    }
                }

                val enc = MediaCodec.createEncoderByType(MIME_TYPE)
                enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val codecSurface = enc.createInputSurface()
                val eglSurface = EglBitmapSurface(codecSurface, width, height)
                enc.start()

                val mx = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                codec = enc
                muxer = mx
                inputSurface = eglSurface
                useSurface = true
                true
            }.onFailure { err ->
                Log.w(TAG, "Gagal init MediaCodec Surface: ${err.message}")
                releaseResources()
            }.getOrDefault(false)
        }

        private fun initBufferEncoder(srcW: Int, srcH: Int, tsMs: Long): Boolean {
            return runCatching {
                // Jika perangkat tidak mendukung Surface, batasi sisi terpanjang 960px agar CPU YUV tidak macet
                val maxFallbackDim = quality.maxDim.coerceAtMost(960)
                val longest = maxOf(srcW, srcH)
                val scale = if (longest > maxFallbackDim) maxFallbackDim.toFloat() / longest else 1f
                width = ((srcW * scale).toInt() and 15.inv()).coerceAtLeast(16)
                height = ((srcH * scale).toInt() and 15.inv()).coerceAtLeast(16)
                startTsMs = tsMs

                val fallbackBitRate = if (maxFallbackDim < quality.maxDim) {
                    (quality.bitRate * 0.65f).toInt().coerceAtLeast(1_200_000)
                } else {
                    quality.bitRate
                }

                val format = MediaFormat.createVideoFormat(MIME_TYPE, width, height).apply {
                    setInteger(
                        MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
                    )
                    setInteger(MediaFormat.KEY_BIT_RATE, fallbackBitRate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, quality.fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                }

                val enc = MediaCodec.createEncoderByType(MIME_TYPE)
                enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                enc.start()

                val mx = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                codec = enc
                muxer = mx
                inputSurface = null
                useSurface = false
                pixelBuffer = IntArray(width * height)
                true
            }.onFailure { err ->
                Log.w(TAG, "Gagal init MediaCodec YUV: ${err.message}")
                releaseResources()
            }.getOrDefault(false)
        }

        private fun queueBitmapYuv(enc: MediaCodec, bmp: Bitmap, ptsUs: Long) {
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
                        if (retries > 60) break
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
            runCatching { inputSurface?.release() }
            inputSurface = null
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            codec = null
            if (muxerStarted) {
                runCatching { muxer?.stop() }
            }
            runCatching { muxer?.release() }
            muxer = null
            trackIndex = -1
            muxerStarted = false
            useSurface = false
            pixelBuffer = null
        }
    }

    /**
     * Pipeline OpenGL ES 2.0 + EGL14 ringan untuk menggambar Bitmap kamera langsung ke
     * input Surface MediaCodec dengan presentation timestamp presisi (eglPresentationTimeANDROID).
     */
    private class EglBitmapSurface(
        private val surface: android.view.Surface,
        private val width: Int,
        private val height: Int
    ) {
        private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        private var program = 0
        private var textureId = 0
        private var posHandle = -1
        private var texHandle = -1
        private var samplerHandle = -1

        private val vertexBuffer: FloatBuffer = ByteBuffer
            .allocateDirect(QUAD_VERTICES.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(QUAD_VERTICES)
                position(0)
            }

        private val texCoordBuffer: FloatBuffer = ByteBuffer
            .allocateDirect(QUAD_TEX_COORDS.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(QUAD_TEX_COORDS)
                position(0)
            }

        init {
            try {
                setupEgl()
                setupGl()
            } catch (t: Throwable) {
                release()
                throw t
            }
        }

        private fun setupEgl() {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "eglGetDisplay gagal" }

            val version = IntArray(2)
            check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
                "eglInitialize gagal"
            }

            val attribList = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            check(EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0) && numConfigs[0] > 0) {
                "eglChooseConfig gagal"
            }
            val config = configs[0] ?: error("EGLConfig null")

            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            eglContext = EGL14.eglCreateContext(eglDisplay, config, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            check(eglContext != EGL14.EGL_NO_CONTEXT) { "eglCreateContext gagal" }

            val surfAttribs = intArrayOf(EGL14.EGL_NONE)
            eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, config, surface, surfAttribs, 0)
            check(eglSurface != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface gagal" }

            check(EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                "eglMakeCurrent gagal"
            }
        }

        private fun setupGl() {
            val vs = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
            val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
            program = GLES20.glCreateProgram()
            check(program != 0) { "glCreateProgram gagal" }
            GLES20.glAttachShader(program, vs)
            GLES20.glAttachShader(program, fs)
            GLES20.glLinkProgram(program)
            val linkStatus = IntArray(1)
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linkStatus, 0)
            GLES20.glDeleteShader(vs)
            GLES20.glDeleteShader(fs)
            check(linkStatus[0] == GLES20.GL_TRUE) {
                "glLinkProgram gagal: ${GLES20.glGetProgramInfoLog(program)}"
            }

            posHandle = GLES20.glGetAttribLocation(program, "aPosition")
            texHandle = GLES20.glGetAttribLocation(program, "aTexCoord")
            samplerHandle = GLES20.glGetUniformLocation(program, "uTexture")

            val texIds = IntArray(1)
            GLES20.glGenTextures(1, texIds, 0)
            textureId = texIds[0]
            check(textureId != 0) { "glGenTextures gagal" }
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        }

        fun drawBitmap(bitmap: Bitmap, ptsNs: Long) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
            drawCurrentTexture(ptsNs)
        }

        fun redrawLast(ptsNs: Long) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
            drawCurrentTexture(ptsNs)
        }

        private fun drawCurrentTexture(ptsNs: Long) {
            GLES20.glViewport(0, 0, width, height)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

            GLES20.glUseProgram(program)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
            GLES20.glUniform1i(samplerHandle, 0)

            vertexBuffer.position(0)
            GLES20.glEnableVertexAttribArray(posHandle)
            GLES20.glVertexAttribPointer(posHandle, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)

            texCoordBuffer.position(0)
            GLES20.glEnableVertexAttribArray(texHandle)
            GLES20.glVertexAttribPointer(texHandle, 2, GLES20.GL_FLOAT, false, 0, texCoordBuffer)

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            GLES20.glDisableVertexAttribArray(posHandle)
            GLES20.glDisableVertexAttribArray(texHandle)

            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, ptsNs)
            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
        }

        fun release() {
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                runCatching {
                    EGL14.eglMakeCurrent(
                        eglDisplay,
                        eglSurface,
                        eglSurface,
                        eglContext
                    )
                    if (textureId != 0) {
                        GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
                        textureId = 0
                    }
                    if (program != 0) {
                        GLES20.glDeleteProgram(program)
                        program = 0
                    }
                }
                runCatching {
                    EGL14.eglMakeCurrent(
                        eglDisplay,
                        EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_CONTEXT
                    )
                }
                if (eglSurface != EGL14.EGL_NO_SURFACE) {
                    runCatching { EGL14.eglDestroySurface(eglDisplay, eglSurface) }
                    eglSurface = EGL14.EGL_NO_SURFACE
                }
                if (eglContext != EGL14.EGL_NO_CONTEXT) {
                    runCatching { EGL14.eglDestroyContext(eglDisplay, eglContext) }
                    eglContext = EGL14.EGL_NO_CONTEXT
                }
                runCatching { EGL14.eglReleaseThread() }
                eglDisplay = EGL14.EGL_NO_DISPLAY
            }
            runCatching { surface.release() }
        }

        private fun compileShader(type: Int, src: String): Int {
            val shader = GLES20.glCreateShader(type)
            check(shader != 0) { "glCreateShader gagal" }
            GLES20.glShaderSource(shader, src)
            GLES20.glCompileShader(shader)
            val compiled = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
            check(compiled[0] == GLES20.GL_TRUE) {
                val info = GLES20.glGetShaderInfoLog(shader)
                GLES20.glDeleteShader(shader)
                "Shader compile gagal: $info"
            }
            return shader
        }

        companion object {
            private const val EGL_RECORDABLE_ANDROID = 0x3142
            private val QUAD_VERTICES = floatArrayOf(
                -1f, -1f,
                1f, -1f,
                -1f, 1f,
                1f, 1f
            )
            // Bitmap Android berorigin kiri-atas, sedangkan tekstur OpenGL kiri-bawah
            private val QUAD_TEX_COORDS = floatArrayOf(
                0f, 1f,
                1f, 1f,
                0f, 0f,
                1f, 0f
            )
            private const val VERTEX_SHADER = """
                attribute vec4 aPosition;
                attribute vec2 aTexCoord;
                varying vec2 vTexCoord;
                void main() {
                    gl_Position = aPosition;
                    vTexCoord = aTexCoord;
                }
            """
            private const val FRAGMENT_SHADER = """
                precision mediump float;
                varying vec2 vTexCoord;
                uniform sampler2D uTexture;
                void main() {
                    gl_FragColor = texture2D(uTexture, vTexCoord);
                }
            """
        }
    }

    companion object {
        private const val TAG = "VideoClipRecorder"
        private const val MIME_TYPE = MediaFormat.MIMETYPE_VIDEO_AVC
        private const val TIMEOUT_US = 10_000L
        private const val MAX_QUEUED_FRAMES = 6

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
