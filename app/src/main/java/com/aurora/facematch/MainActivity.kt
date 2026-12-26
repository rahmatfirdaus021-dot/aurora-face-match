package com.aurora.facematch

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.hardware.camera2.CaptureRequest
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Size
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.mediapipe.framework.image.BitmapImageBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.round

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                AuroraNativeStarterScreen()
            }
        }
    }
}

private data class FlashColorStep(
    val label: String,
    val color: Color,
    val darkText: Boolean
)

private val FLASH_STEPS = listOf(
    FlashColorStep("Merah", Color(0xFFFF1414), false),
    FlashColorStep("Lime", Color(0xFFC6EA3C), true),
    FlashColorStep("Hijau", Color(0xFF16D938), true),
    FlashColorStep("Biru", Color(0xFF1C3DFF), false)
)

private fun formatCosine(value: Float): String {
    if (value.isNaN() || value.isInfinite()) return "0.00"
    val scaled = round(value * 100f).toInt()
    val sign = if (scaled < 0) "-" else ""
    val absVal = abs(scaled)
    val whole = absVal / 100
    val frac = (absVal % 100).toString().padStart(2, '0')
    return sign + whole + "." + frac
}

@androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
private fun Camera.setRgbFlashLock(locked: Boolean) {
    val control = Camera2CameraControl.from(cameraControl)
    val options = CaptureRequestOptions.Builder()
        .setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, locked)
        .setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, locked)
        .build()
    control.setCaptureRequestOptions(options)
}

private fun decodeScaledBitmap(
    context: Context,
    uri: Uri,
    maxDim: Int = 960
): Bitmap {
    val raw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        val src = ImageDecoder.createSource(context.contentResolver, uri)
        ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val w = info.size.width
            val h = info.size.height
            val scale = maxOf(w, h) / maxDim.toFloat()
            if (scale > 1f) {
                decoder.setTargetSize((w / scale).toInt(), (h / scale).toInt())
            }
        }
    } else {
        context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it)
        } ?: error("Gagal membuka gambar")
    }
    return raw.copy(Bitmap.Config.ARGB_8888, false) ?: error("Gagal menyalin gambar")
}

private fun rotateAndMirror(
    src: Bitmap,
    rotationDeg: Int,
    mirrorX: Boolean
): Bitmap {
    val m = Matrix().apply {
        postRotate(rotationDeg.toFloat())
        if (mirrorX) postScale(-1f, 1f)
    }
    return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
}

@Composable
private fun AuroraNativeStarterScreen() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val mainExecutor = remember { ContextCompat.getMainExecutor(context) }
    val brightnessGuard = remember {
        (context as? Activity)?.let { ScreenBrightnessGuard(it) }
    }

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPermission = granted
    }

    LaunchedEffect(Unit) {
        if (!hasCameraPermission) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    // State tampilan UI
    var delegateText by remember { mutableStateOf("Memuat...") }
    var aiStatus by remember { mutableStateOf("Menyiapkan model offline...") }
    var faceCount by remember { mutableIntStateOf(0) }
    var skinY by remember { mutableFloatStateOf(0f) }
    var rgbText by remember { mutableStateOf("0, 0, 0") }
    var similarityText by remember { mutableStateOf("--") }
    var isMatch by remember { mutableStateOf<Boolean?>(null) }
    var refStatus by remember { mutableStateOf("Belum ada foto acuan") }
    var embedderReady by remember { mutableStateOf(false) }

    // State kamera & Flash RGB
    var activeCamera by remember { mutableStateOf<Camera?>(null) }
    var isFlashing by remember { mutableStateOf(false) }
    var flashIdx by remember { mutableIntStateOf(0) }
    var flashLog by remember { mutableStateOf("Siap uji Flash RGB + Kunci AE/AWB") }

    // Referensi lintas-thread
    val liveBitmapRef = remember { AtomicReference<Bitmap?>(null) }
    val lastFrameTsRef = remember { AtomicLong(0L) }
    val lastEmbedAtRef = remember { AtomicLong(0L) }
    val refEmbeddingRef = remember { AtomicReference<FloatArray?>(null) }
    val embedderRef = remember { AtomicReference<FaceEmbedder?>(null) }
    val isFlashingRef = remember { AtomicBoolean(false) }
    val latestRgbRef = remember { AtomicReference(RgbSample(0f, 0f, 0f, 0f)) }
    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }

    val landmarkerBundle = remember {
        runCatching {
            FaceLandmarkerHelper.createLive(
                context = context,
                onResult = { result ->
                    val faces = result.faceLandmarks()
                    val count = faces.size
                    val frame = liveBitmapRef.get()

                    if (count == 1 && frame != null) {
                        val lm = faces[0]
                        val faceW = abs(lm[454].x() - lm[234].x())
                        val boxFrac = (faceW * 0.22f).coerceIn(0.05f, 0.11f)
                        val sample = FaceMath.sampleSkinRoi(
                            bitmap = frame,
                            foreheadX = lm[151].x(),
                            foreheadY = lm[151].y(),
                            leftCheekX = (lm[50].x() + lm[118].x() + lm[205].x()) / 3f,
                            leftCheekY = (lm[50].y() + lm[118].y() + lm[205].y()) / 3f,
                            rightCheekX = (lm[280].x() + lm[347].x() + lm[425].x()) / 3f,
                            rightCheekY = (lm[280].y() + lm[347].y() + lm[425].y()) / 3f,
                            boxFrac = boxFrac
                        )
                        latestRgbRef.set(sample)
                        val rgbFormatted = sample.r.toInt().toString() + ", " + sample.g.toInt() + ", " + sample.b.toInt()

                        var nextSimText: String? = null
                        var nextMatch: Boolean? = null
                        val ref = refEmbeddingRef.get()
                        val emb = embedderRef.get()
                        val now = SystemClock.uptimeMillis()

                        if (ref != null && emb != null && !isFlashingRef.get() && now - lastEmbedAtRef.get() >= 750L) {
                            lastEmbedAtRef.set(now)
                            try {
                                val crop = FaceLandmarkerHelper.cropByLandmarks(frame, lm)
                                val vec = emb.extractEmbedding(crop)
                                val sim = FaceMath.cosineSimilarity(ref, vec)
                                val pct = FaceMath.cosineToPercent(sim)
                                val cosStr = formatCosine(sim)
                                val cosCenti = kotlin.math.round(sim * 100f).toInt()
                                val cosSign = if (cosCenti < 0) "-" else ""
                                val cosAbs = kotlin.math.abs(cosCenti)
                                similarityText = pct.toString() + "% (cos=" + cosSign + (cosAbs / 100) + "." + (cosAbs % 100).toString().padStart(2, '0') + ")"
                            nextMatch = sim >= 0.60f
                            } catch (_: Throwable) {
                                // Abaikan frame gagal agar stream tetap jalan
                            }
                        }

                        val simSnapshot = nextSimText
                        val matchSnapshot = nextMatch

                        mainExecutor.execute {
                            faceCount = count
                            skinY = sample.y
                            rgbText = rgbFormatted
                            if (simSnapshot != null && matchSnapshot != null) {
                                similarityText = simSnapshot
                                isMatch = matchSnapshot
                            }
                        }
                    } else {
                        mainExecutor.execute {
                            faceCount = count
                        }
                    }
                },
                onError = { msg ->
                    mainExecutor.execute {
                        aiStatus = "Error AI: " + msg
                    }
                }
            )
        }.onFailure { err ->
            aiStatus = "Gagal muat MediaPipe: " + err.message
        }.getOrNull()
    }

    LaunchedEffect(Unit) {
        delegateText = landmarkerBundle?.delegateLabel ?: "ERR"
        runCatching {
            withContext(Dispatchers.Default) {
                FaceEmbedder(context)
            }
        }.onSuccess { instance ->
            embedderRef.set(instance)
            embedderReady = true
            aiStatus = "MediaPipe (" + delegateText + ") + MobileFaceNet siap (Offline)"
        }.onFailure { err ->
            aiStatus = "Gagal muat MobileFaceNet: " + err.message
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            isFlashingRef.set(false)
            brightnessGuard?.restore()
            activeCamera?.setRgbFlashLock(false)
            landmarkerBundle?.landmarker?.close()
            embedderRef.getAndSet(null)?.close()
            analysisExecutor.shutdown()
        }
    }
    val galleryLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            refStatus = "Memvalidasi 1 wajah di foto..."
            val result = withContext(Dispatchers.Default) {
                runCatching {
                    val bmp = decodeScaledBitmap(context, uri)
                    val crop = FaceLandmarkerHelper.cropFaceFromPhoto(context, bmp).getOrThrow()
                    val emb = embedderRef.get() ?: error("Model MobileFaceNet belum siap.")
                    emb.extractEmbedding(crop)
                }
            }
            result.onSuccess { vec ->
                refEmbeddingRef.set(vec)
                refStatus = "Foto acuan siap! (vektor " + vec.size + "-D)"
            }.onFailure { err ->
                refEmbeddingRef.set(null)
                refStatus = "Ditolak: " + err.message
            }
        }
    }

    val currentFlash = if (isFlashing) FLASH_STEPS[flashIdx] else null
    val pageBg = currentFlash?.color ?: Color(0xFFF5F5F5)
    val textPrimary = if (currentFlash?.darkText == false) Color.White else Color(0xFF1F1F1F)
    val textMuted = if (currentFlash?.darkText == false) Color(0xDDFFFFFF) else Color(0xFF666666)
    val lightProf = FaceMath.getLightProfile(if (skinY > 0f) skinY else 120f)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(pageBg)
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = "Aurora Face Match Native",
            fontSize = 19.sp,
            fontWeight = FontWeight.ExtraBold,
            color = textPrimary
        )
        Text(
            text = if (isFlashing) {
                "Flash " + (currentFlash?.label ?: "") + " • AE/AWB Terkunci • Layar 100%"
            } else {
                aiStatus
            },
            fontSize = 12.sp,
            color = textMuted,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 4.dp, bottom = 14.dp)
        )

        val ringColor = when {
            isFlashing -> Color.White
            isMatch == true -> Color(0xFF1DB954)
            isMatch == false -> Color(0xFFE53935)
            faceCount == 1 -> Color(0xFF1DB954)
            else -> Color(0xFFEE4D2D)
        }

        Box(
            modifier = Modifier
                .fillMaxWidth(0.72f)
                .aspectRatio(1f)
                .border(5.dp, ringColor, CircleShape)
                .padding(8.dp)
                .clip(CircleShape)
                .background(Color(0xFF1A1A1A)),
            contentAlignment = Alignment.Center
        ) {
            if (hasCameraPermission) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        val previewView = PreviewView(ctx).apply {
                            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                            scaleType = PreviewView.ScaleType.FILL_CENTER
                        }
                        val future = ProcessCameraProvider.getInstance(ctx)
                        future.addListener({
                            val provider = future.get()
                            val preview = Preview.Builder().build().also {
                                it.surfaceProvider = previewView.surfaceProvider
                            }
                            val resSelector = ResolutionSelector.Builder()
                                .setResolutionStrategy(
                                    ResolutionStrategy(
                                        Size(640, 480),
                                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                                    )
                                ).build()

                            val analysis = ImageAnalysis.Builder()
                                .setResolutionSelector(resSelector)
                                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                                .build()

                            analysis.setAnalyzer(analysisExecutor) { imageProxy ->
                                try {
                                    val helper = landmarkerBundle ?: return@setAnalyzer
                                    val rawBmp = imageProxy.toBitmap()
                                    val upright = rotateAndMirror(
                                        rawBmp,
                                        imageProxy.imageInfo.rotationDegrees,
                                        mirrorX = true
                                    )
                                    liveBitmapRef.set(upright)
                                    val tsNow = SystemClock.uptimeMillis()
                                    val prevTs = lastFrameTsRef.get()
                                    val ts = if (tsNow > prevTs) tsNow else prevTs + 1L
                                    lastFrameTsRef.set(ts)
                                    helper.landmarker.detectAsync(
                                        BitmapImageBuilder(upright).build(),
                                        ts
                                    )
                                } finally {
                                    imageProxy.close()
                                }
                            }

                            provider.unbindAll()
                            activeCamera = provider.bindToLifecycle(
                                lifecycleOwner,
                                CameraSelector.DEFAULT_FRONT_CAMERA,
                                preview,
                                analysis
                            )
                        }, ContextCompat.getMainExecutor(ctx))
                        previewView
                    }
                )
            } else {
                Text(
                    text = "Izin kamera diperlukan",
                    color = Color.White,
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(16.dp)
                )
            }
        }

        Spacer(Modifier.height(16.dp))

        if (!hasCameraPermission) {
            Button(
                onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFEE4D2D)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Izinkan Kamera Depan")
            }
            Spacer(Modifier.height(12.dp))
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = Color.White.copy(alpha = 0.94f)),
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    "Telemetri Native Live",
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp,
                    color = Color(0xFF1F1F1F)
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Wajah terdeteksi", fontSize = 12.sp, color = Color(0xFF666666))
                    Text(faceCount.toString() + " (" + delegateText + ")", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Cahaya Kulit (Y)", fontSize = 12.sp, color = Color(0xFF666666))
                    Text(
                        skinY.toInt().toString() + " • " + lightProf.label,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("RGB ROI (Dahi+Pipi)", fontSize = 12.sp, color = Color(0xFF666666))
                    Text(rgbText, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Kemiripan 1:1", fontSize = 12.sp, color = Color(0xFF666666))
                    Text(
                        similarityText,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.ExtraBold,
                        color = when (isMatch) {
                            true -> Color(0xFF1DB954)
                            false -> Color(0xFFE53935)
                            null -> Color(0xFF1F1F1F)
                        }
                    )
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        Card(
            colors = CardDefaults.cardColors(containerColor = Color.White.copy(alpha = 0.94f)),
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Foto Acuan (Galeri)", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                Text(refStatus, fontSize = 12.sp, color = Color(0xFF666666))
                OutlinedButton(
                    onClick = {
                        galleryLauncher.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = embedderReady
                ) {
                    Text("Pilih Foto Acuan dari Galeri")
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        Button(
            onClick = {
                if (isFlashing) return@Button
                scope.launch {
                    isFlashing = true
                    isFlashingRef.set(true)
                    val base = latestRgbRef.get()
                    brightnessGuard?.boostToMax()
                    activeCamera?.setRgbFlashLock(true)
                    delay(200)
                    try {
                        val deltas = mutableListOf<String>()
                        for (i in FLASH_STEPS.indices) {
                            flashIdx = i
                            delay(600)
                            val cur = latestRgbRef.get()
                            val dr = (cur.r - base.r).toInt()
                            val dg = (cur.g - base.g).toInt()
                            val db = (cur.b - base.b).toInt()
                            deltas += FLASH_STEPS[i].label + ": Δ(" + dr + "," + dg + "," + db + ")"
                        }
                        flashLog = deltas.joinToString("\n")
                    } finally {
                        activeCamera?.setRgbFlashLock(false)
                        brightnessGuard?.restore()
                        isFlashingRef.set(false)
                        isFlashing = false
                    }
                }
            },
            enabled = !isFlashing && activeCamera != null,
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFEE4D2D)),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
        ) {
            Text(
                if (isFlashing) "Sedang Flash RGB..." else "Tes Flash RGB Aurora (AE/AWB Lock)",
                fontWeight = FontWeight.Bold
            )
        }

        Spacer(Modifier.height(10.dp))

        Card(
            colors = CardDefaults.cardColors(containerColor = Color.White.copy(alpha = 0.94f)),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = flashLog,
                fontSize = 11.5.sp,
                color = Color(0xFF333333),
                modifier = Modifier.padding(12.dp)
            )
        }

        Spacer(Modifier.size(20.dp))
    }
}
