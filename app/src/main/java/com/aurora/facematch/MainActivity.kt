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
import android.os.VibrationEffect
import android.os.Vibrator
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
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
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
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                AuroraFaceMatchApp()
            }
        }
    }
}

private enum class AppScreen { SETUP, CAPTURE_REF, VERIFY, RESULT, HISTORY }
private enum class VerifyStage { FACE_MATCH, RGB_FLASH, ACTION, READY_PAUSE, RECHECK }
private enum class NextStageTarget { ACTION, RECHECK, RESULT }

private data class PausePromptState(
    val completedLabel: String,
    val completedPassed: Boolean,
    val nextTarget: NextStageTarget,
    val nextActionIndex: Int = 0,
    val buttonLabel: String,
    val helperText: String
)

private fun triggerHaptic(context: Context, durationMs: Long = 35L, amplitude: Int = 120) {
    runCatching {
        val vibrator = ContextCompat.getSystemService(context, Vibrator::class.java) ?: return
        if (!vibrator.hasVibrator()) return
        val effect = VibrationEffect.createOneShot(durationMs, amplitude.coerceIn(1, 255))
        vibrator.vibrate(effect)
    }
}

private fun triggerHapticPattern(context: Context, timings: LongArray) {
    runCatching {
        val vibrator = ContextCompat.getSystemService(context, Vibrator::class.java) ?: return
        if (!vibrator.hasVibrator()) return
        vibrator.vibrate(VibrationEffect.createWaveform(timings, -1))
    }
}

private data class FlashColorStep(
    val label: String,
    val color: Color,
    val darkText: Boolean
)

private val FLASH_STEPS = listOf(
    FlashColorStep("Merah", Color(0xFFFF1414), false),
    FlashColorStep("Kuning", Color(0xFFFFD600), true),
    FlashColorStep("Hijau", Color(0xFF16D938), true),
    FlashColorStep("Biru", Color(0xFF1C3DFF), false),
    FlashColorStep("Putih", Color(0xFFFFFFFF), true)
)

private val RANDOM_COUNT_OPTIONS = listOf(1, 2, 3, 4, 5, 8)
private val ACTION_DURATION_OPTIONS = listOf(1, 2, 3, 4, 5)
private const val DEFAULT_ACTION_HOLD_SEC = 3
private const val PREFS_NAME = "aurora_face_match_prefs"
private const val PREF_ACTION_HOLD_SEC = "action_hold_sec"
private const val PREF_VIDEO_QUALITY = "video_quality"
private const val ACTION_TIMEOUT_MS = 20_000L
private const val RECHECK_TIMEOUT_MS = 12_000L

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

private fun scaleBitmapMaxDim(src: Bitmap, maxDim: Int): Bitmap {
    val w = src.width
    val h = src.height
    val longest = maxOf(w, h)
    if (longest <= maxDim) return src
    val scale = maxDim.toFloat() / longest.toFloat()
    val targetW = (w * scale).toInt().coerceAtLeast(1)
    val targetH = (h * scale).toInt().coerceAtLeast(1)
    return Bitmap.createScaledBitmap(src, targetW, targetH, true)
}

private data class VerificationConfig(
    val sensitivity: Sensitivity,
    val flashEnabled: Boolean,
    val flashMode: FlashMode = FlashMode.RANDOM,
    val flashOrder: List<String> = FLASH_STEPS.map { it.label },
    val recheckEnabled: Boolean,
    val queue: List<LivenessAction>,
    val actionHoldSec: Int = DEFAULT_ACTION_HOLD_SEC,
    val videoQuality: VideoQuality = VideoQuality.HD_720P
)

private data class PipelineChip(
    val number: Int,
    val label: String,
    val stage: VerifyStage,
    val badgeColor: Color
)

private fun buildPipelineChips(
    flashEnabled: Boolean,
    recheckEnabled: Boolean,
    actionCount: Int
): List<PipelineChip> {
    val list = mutableListOf<PipelineChip>()
    var n = 1
    list += PipelineChip(n++, "Cek & Cocok", VerifyStage.FACE_MATCH, AuroraGreen)
    if (flashEnabled) {
        list += PipelineChip(n++, "RGB Flash", VerifyStage.RGB_FLASH, AuroraOrange)
    }
    list += PipelineChip(n++, "Aksi ($actionCount)", VerifyStage.ACTION, AuroraOrange)
    if (recheckEnabled) {
        list += PipelineChip(n, "Re-check", VerifyStage.RECHECK, AuroraGreen)
    }
    return list
}

@Composable
private fun AuroraFaceMatchApp() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val mainExecutor = remember { ContextCompat.getMainExecutor(context) }
    val brightnessGuard = remember {
        (context as? Activity)?.let { ScreenBrightnessGuard(it) }
    }

    var screen by remember { mutableStateOf(AppScreen.SETUP) }

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var pendingCameraScreen by remember { mutableStateOf<AppScreen?>(null) }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPermission = granted
        if (granted && pendingCameraScreen != null) {
            screen = pendingCameraScreen!!
        }
        pendingCameraScreen = null
    }

    fun openCameraScreen(target: AppScreen) {
        if (hasCameraPermission) {
            screen = target
        } else {
            pendingCameraScreen = target
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    // Pengaturan pengguna (sesuai UI)
    val prefs = remember { context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }
    var sensitivity by remember { mutableStateOf(Sensitivity.SEDANG) }
    var challengeMode by remember { mutableStateOf(ChallengeMode.CUSTOM) }
    var randomCount by remember { mutableIntStateOf(3) }
    val selectedActions = remember { mutableStateListOf(LivenessAction.TURN_RIGHT) }
    var actionHoldSec by remember {
        mutableIntStateOf(
            prefs.getInt(PREF_ACTION_HOLD_SEC, DEFAULT_ACTION_HOLD_SEC).coerceIn(1, 5)
        )
    }
    var videoQuality by remember {
        mutableStateOf(
            VideoQuality.fromName(prefs.getString(PREF_VIDEO_QUALITY, null))
        )
    }
    var flashEnabled by remember { mutableStateOf(true) }
    var flashMode by remember { mutableStateOf(FlashMode.RANDOM) }
    var recheckEnabled by remember { mutableStateOf(true) }

    // State model & foto acuan
    var delegateText by remember { mutableStateOf("...") }
    var aiStatus by remember { mutableStateOf("Menyiapkan model offline...") }
    var embedderReady by remember { mutableStateOf(false) }
    var refThumbnail by remember { mutableStateOf<Bitmap?>(null) }
    var refTitle by remember { mutableStateOf("Belum ada foto acuan") }
    var refSubtitle by remember {
        mutableStateOf("Pilih foto dari galeri atau ambil foto langsung yang menghadap ke depan.")
    }
    var refHasError by remember { mutableStateOf(false) }
    var refBusy by remember { mutableStateOf(false) }

    // State live kamera & verifikasi
    var activeCamera by remember { mutableStateOf<Camera?>(null) }
    var liveFaceCount by remember { mutableIntStateOf(0) }
    var liveSkinY by remember { mutableFloatStateOf(0f) }
    var liveSimilarityPct by remember { mutableStateOf<Int?>(null) }
    var liveCosine by remember { mutableStateOf<Float?>(null) }
    var livePrompt by remember { mutableStateOf("Arahkan 1 wajah ke dalam lingkaran") }

    var verifyConfig by remember {
        mutableStateOf(
            VerificationConfig(
                sensitivity = Sensitivity.SEDANG,
                flashEnabled = true,
                flashMode = FlashMode.RANDOM,
                flashOrder = FLASH_STEPS.map { it.label },
                recheckEnabled = true,
                queue = listOf(LivenessAction.TURN_RIGHT),
                actionHoldSec = actionHoldSec,
                videoQuality = videoQuality
            )
        )
    }
    var verifyStage by remember { mutableStateOf(VerifyStage.FACE_MATCH) }
    var pausePrompt by remember { mutableStateOf<PausePromptState?>(null) }
    var flashIdx by remember { mutableIntStateOf(0) }
    var actionIndex by remember { mutableIntStateOf(0) }
    var actionProgress by remember { mutableFloatStateOf(0f) }
    var actionStatus by remember { mutableStateOf("") }
    var actionTimeLeftSec by remember { mutableIntStateOf((ACTION_TIMEOUT_MS / 1000L).toInt()) }
    var actionRecordingHold by remember { mutableStateOf(false) }
    var actionHoldLeftSec by remember { mutableIntStateOf(actionHoldSec) }
    var actionHoldProgress by remember { mutableFloatStateOf(1f) }
    var recheckTimeLeftSec by remember { mutableIntStateOf((RECHECK_TIMEOUT_MS / 1000L).toInt()) }
    var sessionTick by remember { mutableIntStateOf(0) }

    // Hasil verifikasi untuk layar RESULT
    var initialMatchPct by remember { mutableStateOf<Int?>(null) }
    var initialMatchCos by remember { mutableStateOf<Float?>(null) }
    val flashRecords = remember { mutableStateListOf<FlashStepRecord>() }
    val actionRecords = remember { mutableStateListOf<ActionStepRecord>() }
    var sessionVideoClips by remember { mutableStateOf<List<VideoClipRef>>(emptyList()) }
    var recheckPassed by remember { mutableStateOf<Boolean?>(null) }
    var recheckPct by remember { mutableStateOf<Int?>(null) }
    var recheckCos by remember { mutableStateOf<Float?>(null) }
    var sessionLightLabel by remember { mutableStateOf("-") }
    var sessionLightProfile by remember { mutableStateOf(FaceMath.getLightProfile(120f)) }
    var flashVerdict by remember { mutableStateOf<FlashAntiSpoofVerdict?>(null) }
    var sessionTimestampMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var lastHistoryEntry by remember { mutableStateOf<VerificationHistoryEntry?>(null) }
    var historyEntries by remember { mutableStateOf(VerificationHistoryStore.load(context)) }
    var returnToResultFromHistory by remember { mutableStateOf(false) }

    // Referensi lintas-thread
    val screenRef = remember { AtomicReference(AppScreen.SETUP) }
    val stageRef = remember { AtomicReference(VerifyStage.FACE_MATCH) }
    val configRef = remember { AtomicReference(verifyConfig) }
    val actionIndexRef = remember { AtomicLong(0L) }
    val actionStartRef = remember { AtomicLong(0L) }
    val actionDetectedAtRef = remember { AtomicLong(0L) }
    val actionDetectElapsedRef = remember { AtomicLong(0L) }
    val trackerRef = remember { AtomicReference<ActionTracker?>(null) }
    val actionLockedRef = remember { AtomicLong(0L) } // 1 = pasca-deteksi (rekam hold N detik), 2 = selesai/timeout
    val matchStreakRef = remember { AtomicLong(0L) }
    val liveBitmapRef = remember { AtomicReference<Bitmap?>(null) }
    val lastFrameTsRef = remember { AtomicLong(0L) }
    val lastEmbedAtRef = remember { AtomicLong(0L) }
    val refEmbeddingRef = remember { AtomicReference<FloatArray?>(null) }
    val embedderRef = remember { AtomicReference<FaceEmbedder?>(null) }
    val latestRgbRef = remember { AtomicReference(RgbSample(0f, 0f, 0f, 0f)) }
    val videoRecorderRef = remember { AtomicReference<VideoClipSessionRecorder?>(null) }
    val finishingRef = remember { AtomicLong(0L) }
    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }

    LaunchedEffect(screen) { screenRef.set(screen) }
    LaunchedEffect(verifyStage) { stageRef.set(verifyStage) }
    LaunchedEffect(verifyConfig) { configRef.set(verifyConfig) }

    fun finishSession() {
        if (!finishingRef.compareAndSet(0L, 1L)) return
        brightnessGuard?.restore()
        runCatching { activeCamera?.setRgbFlashLock(false) }

        val recorder = videoRecorderRef.getAndSet(null)
        val nowMs = recorder?.sessionId ?: System.currentTimeMillis()
        sessionTimestampMs = nowMs
        val cfg = configRef.get()
        val flashList = flashRecords.toList()
        val actionList = actionRecords.toList()
        val expectedFlashCount = cfg.flashOrder.ifEmpty { FLASH_STEPS.map { it.label } }.size
        val computedFlashVerdict = if (cfg.flashEnabled) {
            FaceMath.evaluateFlashVerdict(flashList, sessionLightProfile, expectedFlashCount)
        } else {
            null
        }
        flashVerdict = computedFlashVerdict

        val allActionsPassed = actionList.size == cfg.queue.size && actionList.all { it.passed }
        val flashOk = !cfg.flashEnabled || computedFlashVerdict?.passed == true
        val recheckOk = !cfg.recheckEnabled || recheckPassed == true
        val overallPassed = initialMatchPct != null && flashOk && allActionsPassed && recheckOk

        scope.launch {
            val committedClips = if (recorder != null) {
                withContext(Dispatchers.IO) {
                    recorder.commitToPermanent()
                }
            } else {
                emptyList()
            }
            val mappedClips = committedClips.map { meta ->
                if (meta.kind == "RGB") {
                    val passed = computedFlashVerdict?.passed == true
                    val passedCount = computedFlashVerdict?.passedSteps ?: 0
                    val detail = "$passedCount/$expectedFlashCount warna • ${if (passed) "Lulus" else "Gagal"}"
                    VideoClipRef(
                        id = meta.id,
                        label = meta.label,
                        kind = meta.kind,
                        passed = passed,
                        detail = detail,
                        filePath = meta.tempFile.absolutePath
                    )
                } else {
                    val rec = actionList.getOrNull(meta.actionIndex)
                    val passed = rec?.passed == true
                    val sec = if (rec != null) ((rec.durationMs / 100L) / 10f).toString() else "0.0"
                    val detail = if (passed) "Lulus (${sec}s)" else "Timeout (${sec}s)"
                    VideoClipRef(
                        id = meta.id,
                        label = meta.label,
                        kind = meta.kind,
                        actionName = meta.actionName,
                        actionIndex = meta.actionIndex,
                        passed = passed,
                        detail = detail,
                        filePath = meta.tempFile.absolutePath
                    )
                }
            }
            sessionVideoClips = mappedClips

            val entry = VerificationHistoryEntry(
                id = nowMs,
                timestampMs = nowMs,
                overallPassed = overallPassed,
                sensitivityLabel = cfg.sensitivity.label,
                lightLabel = sessionLightLabel,
                initialPct = initialMatchPct ?: 0,
                initialCos = initialMatchCos ?: 0f,
                flashEnabled = cfg.flashEnabled,
                flashMode = if (cfg.flashEnabled) cfg.flashMode.label else "",
                flashOrder = if (cfg.flashEnabled) cfg.flashOrder.joinToString(">") else "",
                flashPassed = computedFlashVerdict?.passed ?: true,
                flashStepsPassed = computedFlashVerdict?.passedSteps ?: 0,
                flashTotalSteps = if (cfg.flashEnabled) expectedFlashCount else 0,
                flashAvgScore = computedFlashVerdict?.avgScore ?: 0f,
                flashSummary = computedFlashVerdict?.summary ?: "Nonaktif",
                flashDeltaLog = flashList.joinToString("; ") {
                    "${it.label}:${if (it.passed) "OK" else "LOW"}(${it.dr},${it.dg},${it.db})"
                },
                actionsPassed = actionList.count { it.passed },
                actionsTotal = cfg.queue.size,
                actionsSummary = actionList.joinToString("; ") { rec ->
                    val sec = ((rec.durationMs / 100L) / 10f).toString()
                    "${rec.action.title}:${if (rec.passed) "OK" else "FAIL"}(${sec}s)"
                },
                recheckEnabled = cfg.recheckEnabled,
                recheckPassed = recheckPassed == true,
                recheckPct = recheckPct ?: -1,
                recheckCos = recheckCos ?: 0f,
                videoClips = mappedClips
            )
            lastHistoryEntry = entry
            historyEntries = VerificationHistoryStore.append(context, entry)

            if (overallPassed) {
                triggerHapticPattern(context, longArrayOf(0L, 45L, 70L, 85L))
            } else {
                triggerHapticPattern(context, longArrayOf(0L, 120L, 60L, 120L))
            }
            screen = AppScreen.RESULT
            finishingRef.set(0L)
        }
    }

    fun enterPauseStage(
        completedLabel: String,
        completedPassed: Boolean,
        nextTarget: NextStageTarget,
        nextActionIndex: Int = 0,
        buttonLabel: String,
        helperText: String
    ) {
        videoRecorderRef.get()?.endCurrentClip()
        actionRecordingHold = false
        actionLockedRef.set(0L)
        actionDetectedAtRef.set(0L)
        actionDetectElapsedRef.set(0L)
        pausePrompt = PausePromptState(
            completedLabel = completedLabel,
            completedPassed = completedPassed,
            nextTarget = nextTarget,
            nextActionIndex = nextActionIndex,
            buttonLabel = buttonLabel,
            helperText = helperText
        )
        stageRef.set(VerifyStage.READY_PAUSE)
        verifyStage = VerifyStage.READY_PAUSE
    }

    fun startActionStep(index: Int) {
        val cfg = configRef.get()
        val act = cfg.queue.getOrNull(index) ?: return
        actionIndexRef.set(index.toLong())
        actionIndex = index
        trackerRef.set(ActionTracker(act))
        actionStartRef.set(SystemClock.uptimeMillis())
        actionDetectedAtRef.set(0L)
        actionDetectElapsedRef.set(0L)
        actionProgress = 0f
        actionStatus = act.instruction
        actionTimeLeftSec = (ACTION_TIMEOUT_MS / 1000L).toInt()
        actionRecordingHold = false
        actionHoldLeftSec = cfg.actionHoldSec
        actionHoldProgress = 1f
        actionLockedRef.set(0L)
        videoRecorderRef.get()?.startClip(
            id = "action_$index",
            label = act.title,
            kind = "ACTION",
            actionName = act.name,
            actionIndex = index
        )
        stageRef.set(VerifyStage.ACTION)
        verifyStage = VerifyStage.ACTION
    }

    fun onContinueFromPause() {
        val prompt = pausePrompt ?: return
        pausePrompt = null
        triggerHaptic(context, durationMs = 25L, amplitude = 100)
        when (prompt.nextTarget) {
            NextStageTarget.ACTION -> startActionStep(prompt.nextActionIndex)
            NextStageTarget.RECHECK -> {
                matchStreakRef.set(0L)
                lastEmbedAtRef.set(0L)
                recheckTimeLeftSec = (RECHECK_TIMEOUT_MS / 1000L).toInt()
                livePrompt = "Hadapkan wajah ke depan untuk cek ulang"
                stageRef.set(VerifyStage.RECHECK)
                verifyStage = VerifyStage.RECHECK
            }
            NextStageTarget.RESULT -> finishSession()
        }
    }

    fun advanceAfterAction(passed: Boolean, elapsedMs: Long) {
        videoRecorderRef.get()?.endCurrentClip()
        val cfg = configRef.get()
        val idx = actionIndexRef.get().toInt()
        val act = cfg.queue.getOrNull(idx) ?: return
        actionRecords.add(ActionStepRecord(act, passed, elapsedMs))
        val completedLabel = if (passed) "${act.title} selesai" else "${act.title} waktu habis"
        val nextIdx = idx + 1
        if (nextIdx < cfg.queue.size) {
            val nextAct = cfg.queue[nextIdx]
            enterPauseStage(
                completedLabel = completedLabel,
                completedPassed = passed,
                nextTarget = NextStageTarget.ACTION,
                nextActionIndex = nextIdx,
                buttonLabel = "Lanjutkan ke ${nextAct.title}",
                helperText = "Rekaman ${act.title} sudah dihentikan & terpisah. Siapkan wajah, lalu tekan Lanjutkan."
            )
        } else if (cfg.recheckEnabled) {
            enterPauseStage(
                completedLabel = completedLabel,
                completedPassed = passed,
                nextTarget = NextStageTarget.RECHECK,
                buttonLabel = "Lanjutkan ke Cek Ulang",
                helperText = "Semua rekaman aksi sudah dihentikan & terpisah. Tekan Lanjutkan untuk cek ulang wajah."
            )
        } else {
            enterPauseStage(
                completedLabel = completedLabel,
                completedPassed = passed,
                nextTarget = NextStageTarget.RESULT,
                buttonLabel = "Lihat Hasil",
                helperText = "Semua rekaman aksi sudah dihentikan & terpisah. Tekan Lihat Hasil untuk membuka ringkasan & video."
            )
        }
    }

    fun startVerification() {
        if (refEmbeddingRef.get() == null || !embedderReady) return
        val queue = if (challengeMode == ChallengeMode.RANDOM) {
            LivenessAction.entries.shuffled().take(randomCount.coerceIn(1, LivenessAction.entries.size))
        } else {
            LivenessAction.entries.filter { it in selectedActions }
        }
        if (queue.isEmpty()) return

        val flashOrder = if (flashMode == FlashMode.RANDOM) {
            FLASH_STEPS.map { it.label }.shuffled()
        } else {
            FLASH_STEPS.map { it.label }
        }

        val chosenHoldSec = actionHoldSec.coerceIn(1, 5)
        val chosenQuality = videoQuality

        videoRecorderRef.getAndSet(null)?.discard()
        val sessionId = System.currentTimeMillis()
        videoRecorderRef.set(VideoClipSessionRecorder(context, sessionId, chosenQuality))
        finishingRef.set(0L)

        verifyConfig = VerificationConfig(
            sensitivity = sensitivity,
            flashEnabled = flashEnabled,
            flashMode = flashMode,
            flashOrder = flashOrder,
            recheckEnabled = recheckEnabled,
            queue = queue,
            actionHoldSec = chosenHoldSec,
            videoQuality = chosenQuality
        )
        configRef.set(verifyConfig)
        initialMatchPct = null
        initialMatchCos = null
        flashVerdict = null
        flashRecords.clear()
        actionRecords.clear()
        sessionVideoClips = emptyList()
        recheckPassed = null
        recheckPct = null
        recheckCos = null
        liveSimilarityPct = null
        liveCosine = null
        livePrompt = "Arahkan 1 wajah menghadap ke depan"
        pausePrompt = null
        matchStreakRef.set(0L)
        lastEmbedAtRef.set(0L)
        actionIndexRef.set(0L)
        actionIndex = 0
        actionProgress = 0f
        actionStatus = queue.first().instruction
        actionRecordingHold = false
        actionHoldLeftSec = chosenHoldSec
        actionHoldProgress = 1f
        actionDetectedAtRef.set(0L)
        actionDetectElapsedRef.set(0L)
        actionLockedRef.set(0L)
        trackerRef.set(ActionTracker(queue.first()))
        flashIdx = FLASH_STEPS.indexOfFirst { it.label == flashOrder.first() }.coerceAtLeast(0)
        stageRef.set(VerifyStage.FACE_MATCH)
        verifyStage = VerifyStage.FACE_MATCH
        sessionTick++
        openCameraScreen(AppScreen.VERIFY)
    }

    val landmarkerBundle = remember {
        runCatching {
            FaceLandmarkerHelper.createLive(
                context = context,
                onResult = { result ->
                    val currentScreen = screenRef.get()
                    if (currentScreen != AppScreen.CAPTURE_REF && currentScreen != AppScreen.VERIFY) {
                        return@createLive
                    }
                    val faces = result.faceLandmarks()
                    val count = faces.size
                    val frame = liveBitmapRef.get()

                    if (count != 1 || frame == null) {
                        matchStreakRef.set(0L)
                        mainExecutor.execute {
                            liveFaceCount = count
                            if (currentScreen == AppScreen.CAPTURE_REF) {
                                livePrompt = if (count == 0) {
                                    "Wajah belum terlihat"
                                } else {
                                    "Terdeteksi $count wajah — harus 1 wajah"
                                }
                            } else if (stageRef.get() == VerifyStage.FACE_MATCH || stageRef.get() == VerifyStage.RECHECK) {
                                livePrompt = if (count == 0) {
                                    "Arahkan wajah ke dalam lingkaran"
                                } else {
                                    "Pastikan hanya 1 wajah di kamera"
                                }
                            }
                        }
                        return@createLive
                    }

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
                    val metrics = LivenessDetector.extractMetrics(result, lm)

                    if (currentScreen == AppScreen.CAPTURE_REF) {
                        mainExecutor.execute {
                            liveFaceCount = 1
                            liveSkinY = sample.y
                            livePrompt = if (metrics.isFacingForward) {
                                "Wajah siap difoto — tekan tombol di bawah"
                            } else {
                                "Hadapkan wajah lurus ke depan"
                            }
                        }
                        return@createLive
                    }

                    val stage = stageRef.get()
                    val cfg = configRef.get()
                    val ref = refEmbeddingRef.get()
                    val emb = embedderRef.get()
                    val now = SystemClock.uptimeMillis()

                    when (stage) {
                        VerifyStage.FACE_MATCH -> {
                            var simUpdate: Float? = null
                            var pctUpdate: Int? = null
                            var shouldAdvance = false
                            if (!metrics.isFacingForward) {
                                matchStreakRef.set(0L)
                            } else if (ref != null && emb != null && now - lastEmbedAtRef.get() >= 450L) {
                                lastEmbedAtRef.set(now)
                                try {
                                    val crop = FaceLandmarkerHelper.cropByLandmarks(frame, lm)
                                    val vec = emb.extractEmbedding(crop)
                                    val sim = FaceMath.cosineSimilarity(ref, vec)
                                    simUpdate = sim
                                    pctUpdate = FaceMath.cosineToPercent(sim)
                                    if (sim >= cfg.sensitivity.minCosine) {
                                        val s = matchStreakRef.incrementAndGet()
                                        if (s >= 2L) shouldAdvance = true
                                    } else {
                                        matchStreakRef.set(0L)
                                    }
                                } catch (_: Throwable) {
                                }
                            }
                            mainExecutor.execute {
                                liveFaceCount = 1
                                liveSkinY = sample.y
                                if (simUpdate != null && pctUpdate != null) {
                                    liveCosine = simUpdate
                                    liveSimilarityPct = pctUpdate
                                }
                                livePrompt = when {
                                    !metrics.isFacingForward -> "Hadapkan wajah lurus ke depan"
                                    simUpdate != null && simUpdate >= cfg.sensitivity.minCosine -> "Wajah cocok! Tahan sebentar..."
                                    simUpdate != null -> "Kemiripan ${pctUpdate}% (butuh ${cfg.sensitivity.minPercent}%)"
                                    else -> "Mencocokkan wajah dengan foto acuan..."
                                }
                                if (shouldAdvance && stageRef.get() == VerifyStage.FACE_MATCH) {
                                    initialMatchPct = liveSimilarityPct
                                    initialMatchCos = liveCosine
                                    val prof = FaceMath.getLightProfile(
                                        if (sample.y > 0f) sample.y else 120f
                                    )
                                    sessionLightProfile = prof
                                    sessionLightLabel = prof.label
                                    triggerHaptic(context, durationMs = 40L, amplitude = 130)
                                    if (cfg.flashEnabled) {
                                        stageRef.set(VerifyStage.RGB_FLASH)
                                        verifyStage = VerifyStage.RGB_FLASH
                                    } else {
                                        val firstAct = cfg.queue.first()
                                        enterPauseStage(
                                            completedLabel = "Wajah cocok dengan foto acuan",
                                            completedPassed = true,
                                            nextTarget = NextStageTarget.ACTION,
                                            nextActionIndex = 0,
                                            buttonLabel = "Lanjutkan ke ${firstAct.title}",
                                            helperText = "Posisikan wajah nyaman di dalam lingkaran, lalu tekan Lanjutkan untuk mulai merekam aksi."
                                        )
                                    }
                                }
                            }
                        }

                        VerifyStage.RGB_FLASH -> {
                            mainExecutor.execute {
                                liveFaceCount = 1
                                liveSkinY = sample.y
                            }
                        }

                        VerifyStage.READY_PAUSE -> {
                            mainExecutor.execute {
                                liveFaceCount = 1
                                liveSkinY = sample.y
                            }
                        }

                        VerifyStage.ACTION -> {
                            if (actionLockedRef.get() != 0L) return@createLive
                            val tracker = trackerRef.get() ?: return@createLive
                            val upd = tracker.update(metrics)
                            val elapsed = (now - actionStartRef.get()).coerceAtLeast(0L)
                            val justDetected = upd.completed && actionLockedRef.compareAndSet(0L, 1L)
                            if (justDetected) {
                                actionDetectedAtRef.set(SystemClock.uptimeMillis())
                                actionDetectElapsedRef.set(elapsed)
                            }
                            mainExecutor.execute {
                                liveFaceCount = 1
                                liveSkinY = sample.y
                                if (justDetected && stageRef.get() == VerifyStage.ACTION) {
                                    actionProgress = 1f
                                    actionRecordingHold = true
                                    actionHoldLeftSec = cfg.actionHoldSec
                                    actionHoldProgress = 1f
                                    actionStatus = "Gerakan terdeteksi! Menyelesaikan rekaman..."
                                    triggerHaptic(context, durationMs = 45L, amplitude = 150)
                                } else if (actionLockedRef.get() == 0L) {
                                    actionProgress = upd.progress
                                    actionStatus = upd.statusText
                                }
                            }
                        }

                        VerifyStage.RECHECK -> {
                            var simUpdate: Float? = null
                            var pctUpdate: Int? = null
                            var passedNow = false
                            if (metrics.isFacingForward && ref != null && emb != null && now - lastEmbedAtRef.get() >= 450L) {
                                lastEmbedAtRef.set(now)
                                try {
                                    val crop = FaceLandmarkerHelper.cropByLandmarks(frame, lm)
                                    val vec = emb.extractEmbedding(crop)
                                    val sim = FaceMath.cosineSimilarity(ref, vec)
                                    simUpdate = sim
                                    pctUpdate = FaceMath.cosineToPercent(sim)
                                    if (sim >= cfg.sensitivity.minCosine) {
                                        val s = matchStreakRef.incrementAndGet()
                                        if (s >= 2L) passedNow = true
                                    } else {
                                        matchStreakRef.set(0L)
                                    }
                                } catch (_: Throwable) {
                                }
                            }
                            mainExecutor.execute {
                                liveFaceCount = 1
                                liveSkinY = sample.y
                                if (simUpdate != null && pctUpdate != null) {
                                    recheckCos = simUpdate
                                    recheckPct = pctUpdate
                                    liveCosine = simUpdate
                                    liveSimilarityPct = pctUpdate
                                }
                                livePrompt = when {
                                    !metrics.isFacingForward -> "Hadapkan wajah kembali ke depan"
                                    passedNow -> "Identitas terkonfirmasi!"
                                    simUpdate != null && simUpdate >= cfg.sensitivity.minCosine -> "Cocok! Menutup verifikasi..."
                                    simUpdate != null -> "Cek ulang: ${pctUpdate}% (butuh ${cfg.sensitivity.minPercent}%)"
                                    else -> "Memastikan wajah masih orang yang sama..."
                                }
                                if (passedNow && stageRef.get() == VerifyStage.RECHECK) {
                                    recheckPassed = true
                                    finishSession()
                                }
                            }
                        }
                    }
                },
                onError = { msg ->
                    mainExecutor.execute {
                        aiStatus = "Error AI: $msg"
                    }
                }
            )
        }.onFailure { err ->
            aiStatus = "Gagal muat MediaPipe: ${err.message}"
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
            aiStatus = "Offline siap • MediaPipe ($delegateText) + MobileFaceNet"
        }.onFailure { err ->
            aiStatus = "Gagal muat MobileFaceNet: ${err.message}"
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            brightnessGuard?.restore()
            videoRecorderRef.getAndSet(null)?.discard()
            runCatching { landmarkerBundle?.landmarker?.close() }
            runCatching { embedderRef.get()?.close() }
            analysisExecutor.shutdown()
        }
    }

    // Jalankan sekuens Flash RGB Aurora saat masuk tahap RGB_FLASH
    LaunchedEffect(screen, verifyStage, sessionTick) {
        if (screen != AppScreen.VERIFY || verifyStage != VerifyStage.RGB_FLASH) return@LaunchedEffect
        val cfg = verifyConfig
        val order = cfg.flashOrder.ifEmpty { FLASH_STEPS.map { it.label } }
        val base = latestRgbRef.get()
        flashRecords.clear()
        videoRecorderRef.get()?.startClip(
            id = "rgb_flash",
            label = "Flash RGB (${cfg.flashMode.label})",
            kind = "RGB"
        )
        brightnessGuard?.boostToMax()
        runCatching { activeCamera?.setRgbFlashLock(true) }
        triggerHaptic(context, durationMs = 25L, amplitude = 90)
        delay(220)
        try {
            for (label in order) {
                val idx = FLASH_STEPS.indexOfFirst { it.label == label }.coerceAtLeast(0)
                flashIdx = idx
                delay(550)
                val cur = latestRgbRef.get()
                flashRecords.add(
                    FaceMath.evaluateFlashStep(
                        label = FLASH_STEPS[idx].label,
                        dr = (cur.r - base.r).toInt(),
                        dg = (cur.g - base.g).toInt(),
                        db = (cur.b - base.b).toInt(),
                        profile = sessionLightProfile,
                        dy = cur.y - base.y
                    )
                )
            }
        } finally {
            videoRecorderRef.get()?.endCurrentClip()
            runCatching { activeCamera?.setRgbFlashLock(false) }
            brightnessGuard?.restore()
        }
        triggerHaptic(context, durationMs = 30L, amplitude = 110)
        if (screen == AppScreen.VERIFY && verifyStage == VerifyStage.RGB_FLASH) {
            val firstAct = verifyConfig.queue.first()
            enterPauseStage(
                completedLabel = "Flash RGB selesai",
                completedPassed = true,
                nextTarget = NextStageTarget.ACTION,
                nextActionIndex = 0,
                buttonLabel = "Lanjutkan ke ${firstAct.title}",
                helperText = "Rekaman Flash RGB sudah dihentikan & terpisah. Siapkan wajah, lalu tekan Lanjutkan untuk mulai merekam aksi."
            )
        }
    }

    // Timer batas waktu deteksi (20s) dan durasi rekam pasca-deteksi (1-5s)
    LaunchedEffect(screen, verifyStage, actionIndex, sessionTick) {
        if (screen != AppScreen.VERIFY || verifyStage != VerifyStage.ACTION) return@LaunchedEffect
        val start = SystemClock.uptimeMillis()
        actionStartRef.set(start)
        val holdTotalMs = (verifyConfig.actionHoldSec.coerceIn(1, 5)) * 1000L
        while (screen == AppScreen.VERIFY && verifyStage == VerifyStage.ACTION) {
            val lockState = actionLockedRef.get()
            if (lockState == 1L) {
                val detAt = actionDetectedAtRef.get()
                if (detAt > 0L) {
                    val heldMs = (SystemClock.uptimeMillis() - detAt).coerceAtLeast(0L)
                    val remMs = (holdTotalMs - heldMs).coerceAtLeast(0L)
                    actionHoldProgress = (remMs.toFloat() / holdTotalMs.toFloat()).coerceIn(0f, 1f)
                    actionHoldLeftSec = ((remMs + 999L) / 1000L).toInt().coerceAtLeast(0)
                    if (heldMs >= holdTotalMs && actionLockedRef.compareAndSet(1L, 2L)) {
                        advanceAfterAction(
                            passed = true,
                            elapsedMs = actionDetectElapsedRef.get() + heldMs
                        )
                        break
                    }
                }
            } else if (lockState == 0L) {
                val elapsed = SystemClock.uptimeMillis() - start
                val left = ((ACTION_TIMEOUT_MS - elapsed) / 1000L).coerceAtLeast(0L).toInt()
                actionTimeLeftSec = left
                if (elapsed >= ACTION_TIMEOUT_MS && actionLockedRef.compareAndSet(0L, 2L)) {
                    advanceAfterAction(passed = false, elapsedMs = elapsed)
                    break
                }
            }
            delay(50)
        }
    }

    // Timer batas waktu re-check anti-tukar wajah
    LaunchedEffect(screen, verifyStage, sessionTick) {
        if (screen != AppScreen.VERIFY || verifyStage != VerifyStage.RECHECK) return@LaunchedEffect
        val start = SystemClock.uptimeMillis()
        while (screen == AppScreen.VERIFY && verifyStage == VerifyStage.RECHECK) {
            val elapsed = SystemClock.uptimeMillis() - start
            recheckTimeLeftSec = ((RECHECK_TIMEOUT_MS - elapsed) / 1000L).coerceAtLeast(0L).toInt()
            if (elapsed >= RECHECK_TIMEOUT_MS) {
                recheckPassed = false
                finishSession()
                break
            }
            delay(200)
        }
    }

    fun applyReferenceBitmap(sourceBitmap: Bitmap) {
        if (!embedderReady) return
        scope.launch {
            refBusy = true
            refHasError = false
            refTitle = "Memvalidasi 1 wajah di foto..."
            refSubtitle = "Tunggu sebentar, model sedang mengekstrak fitur wajah."
            val result = withContext(Dispatchers.Default) {
                runCatching {
                    val crop = FaceLandmarkerHelper.cropFaceFromPhoto(context, sourceBitmap).getOrThrow()
                    val emb = embedderRef.get() ?: error("Model MobileFaceNet belum siap.")
                    val vec = emb.extractEmbedding(crop)
                    Pair(crop, vec)
                }
            }
            refBusy = false
            result.onSuccess { (crop, vec) ->
                refEmbeddingRef.set(vec)
                refThumbnail = crop
                refHasError = false
                refTitle = "Foto acuan siap!"
                refSubtitle = "Vektor wajah ${vec.size}-D tersimpan offline di perangkat."
            }.onFailure { err ->
                refEmbeddingRef.set(null)
                refThumbnail = null
                refHasError = true
                refTitle = "Foto ditolak"
                refSubtitle = err.message ?: "Pastikan foto berisi tepat 1 wajah jelas."
            }
        }
    }

    val galleryLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val bmpRes = withContext(Dispatchers.Default) {
                runCatching { decodeScaledBitmap(context, uri) }
            }
            bmpRes.onSuccess { applyReferenceBitmap(it) }
                .onFailure { err ->
                    refHasError = true
                    refTitle = "Gagal membaca foto"
                    refSubtitle = err.message ?: "File gambar tidak didukung."
                }
        }
    }

    when (screen) {
        AppScreen.SETUP -> {
            val currentActionCount = if (challengeMode == ChallengeMode.RANDOM) {
                randomCount
            } else {
                selectedActions.size
            }
            val canStart = embedderReady &&
                !refBusy &&
                refThumbnail != null &&
                currentActionCount > 0

            SetupScreen(
                aiStatus = aiStatus,
                embedderReady = embedderReady,
                refBusy = refBusy,
                refThumbnail = refThumbnail,
                refTitle = refTitle,
                refSubtitle = refSubtitle,
                refHasError = refHasError,
                sensitivity = sensitivity,
                onSensitivityChange = { sensitivity = it },
                challengeMode = challengeMode,
                onChallengeModeChange = { challengeMode = it },
                randomCount = randomCount,
                onRandomCountChange = { randomCount = it },
                selectedActions = selectedActions,
                onToggleAction = { act ->
                    if (act in selectedActions) selectedActions.remove(act) else selectedActions.add(act)
                },
                onSelectAllActions = {
                    selectedActions.clear()
                    selectedActions.addAll(LivenessAction.entries)
                },
                onClearActions = { selectedActions.clear() },
                actionHoldSec = actionHoldSec,
                onActionHoldSecChange = { sec ->
                    val clamped = sec.coerceIn(1, 5)
                    actionHoldSec = clamped
                    prefs.edit().putInt(PREF_ACTION_HOLD_SEC, clamped).apply()
                },
                videoQuality = videoQuality,
                onVideoQualityChange = { q ->
                    videoQuality = q
                    prefs.edit().putString(PREF_VIDEO_QUALITY, q.name).apply()
                },
                flashEnabled = flashEnabled,
                onFlashEnabledChange = { flashEnabled = it },
                flashMode = flashMode,
                onFlashModeChange = { flashMode = it },
                recheckEnabled = recheckEnabled,
                onRecheckEnabledChange = { recheckEnabled = it },
                canStart = canStart,
                onPickGallery = {
                    galleryLauncher.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                    )
                },
                onCaptureDirect = {
                    livePrompt = "Arahkan 1 wajah menghadap ke depan"
                    openCameraScreen(AppScreen.CAPTURE_REF)
                },
                historyCount = historyEntries.size,
                onOpenHistory = {
                    returnToResultFromHistory = false
                    screen = AppScreen.HISTORY
                },
                onStartVerify = { startVerification() }
            )
        }

        AppScreen.CAPTURE_REF -> {
            CaptureReferenceScreen(
                lifecycleOwner = lifecycleOwner,
                analysisExecutor = analysisExecutor,
                landmarkerBundle = landmarkerBundle,
                liveBitmapRef = liveBitmapRef,
                lastFrameTsRef = lastFrameTsRef,
                liveFaceCount = liveFaceCount,
                livePrompt = livePrompt,
                onCameraReady = { activeCamera = it },
                onCapture = {
                    val snap = liveBitmapRef.get()?.let { it.copy(Bitmap.Config.ARGB_8888, false) }
                    if (snap != null) {
                        triggerHaptic(context, durationMs = 40L, amplitude = 140)
                        screen = AppScreen.SETUP
                        applyReferenceBitmap(snap)
                    }
                },
                onBack = { screen = AppScreen.SETUP }
            )
        }

        AppScreen.VERIFY -> {
            VerifyScreen(
                lifecycleOwner = lifecycleOwner,
                analysisExecutor = analysisExecutor,
                landmarkerBundle = landmarkerBundle,
                liveBitmapRef = liveBitmapRef,
                lastFrameTsRef = lastFrameTsRef,
                stageRef = stageRef,
                videoRecorderRef = videoRecorderRef,
                config = verifyConfig,
                stage = verifyStage,
                pausePrompt = pausePrompt,
                flashIdx = flashIdx,
                actionIndex = actionIndex,
                actionProgress = actionProgress,
                actionStatus = actionStatus,
                actionTimeLeftSec = actionTimeLeftSec,
                actionRecordingHold = actionRecordingHold,
                actionHoldLeftSec = actionHoldLeftSec,
                actionHoldProgress = actionHoldProgress,
                recheckTimeLeftSec = recheckTimeLeftSec,
                liveFaceCount = liveFaceCount,
                liveSkinY = liveSkinY,
                liveSimilarityPct = liveSimilarityPct,
                liveCosine = liveCosine,
                livePrompt = livePrompt,
                onCameraReady = { activeCamera = it },
                onContinue = { onContinueFromPause() },
                onCancel = {
                    brightnessGuard?.restore()
                    videoRecorderRef.getAndSet(null)?.discard()
                    runCatching { activeCamera?.setRgbFlashLock(false) }
                    pausePrompt = null
                    screen = AppScreen.SETUP
                }
            )
        }

        AppScreen.RESULT -> {
            ResultScreen(
                config = verifyConfig,
                initialMatchPct = initialMatchPct,
                initialMatchCos = initialMatchCos,
                flashRecords = flashRecords,
                flashVerdict = flashVerdict,
                sessionLightLabel = sessionLightLabel,
                sessionTimestampMs = sessionTimestampMs,
                lastHistoryEntry = lastHistoryEntry,
                actionRecords = actionRecords,
                videoClips = sessionVideoClips,
                recheckPassed = recheckPassed,
                recheckPct = recheckPct,
                recheckCos = recheckCos,
                onOpenHistory = {
                    returnToResultFromHistory = true
                    screen = AppScreen.HISTORY
                },
                onRetry = { startVerification() },
                onBackSetup = { screen = AppScreen.SETUP }
            )
        }

        AppScreen.HISTORY -> {
            HistoryScreen(
                entries = historyEntries,
                onDeleteEntry = { entryId ->
                    historyEntries = VerificationHistoryStore.deleteById(context, entryId)
                    if (lastHistoryEntry?.id == entryId) {
                        lastHistoryEntry = null
                        sessionVideoClips = emptyList()
                    }
                },
                onClearHistory = {
                    VerificationHistoryStore.clear(context)
                    historyEntries = emptyList()
                    lastHistoryEntry = null
                    sessionVideoClips = emptyList()
                },
                onBack = {
                    screen = if (returnToResultFromHistory) AppScreen.RESULT else AppScreen.SETUP
                }
            )
        }
    }
}

@Composable
private fun SetupScreen(
    aiStatus: String,
    embedderReady: Boolean,
    refBusy: Boolean,
    refThumbnail: Bitmap?,
    refTitle: String,
    refSubtitle: String,
    refHasError: Boolean,
    sensitivity: Sensitivity,
    onSensitivityChange: (Sensitivity) -> Unit,
    challengeMode: ChallengeMode,
    onChallengeModeChange: (ChallengeMode) -> Unit,
    randomCount: Int,
    onRandomCountChange: (Int) -> Unit,
    selectedActions: List<LivenessAction>,
    onToggleAction: (LivenessAction) -> Unit,
    onSelectAllActions: () -> Unit,
    onClearActions: () -> Unit,
    actionHoldSec: Int,
    onActionHoldSecChange: (Int) -> Unit,
    videoQuality: VideoQuality,
    onVideoQualityChange: (VideoQuality) -> Unit,
    flashEnabled: Boolean,
    onFlashEnabledChange: (Boolean) -> Unit,
    flashMode: FlashMode,
    onFlashModeChange: (FlashMode) -> Unit,
    recheckEnabled: Boolean,
    onRecheckEnabledChange: (Boolean) -> Unit,
    canStart: Boolean,
    onPickGallery: () -> Unit,
    onCaptureDirect: () -> Unit,
    historyCount: Int,
    onOpenHistory: () -> Unit,
    onStartVerify: () -> Unit
) {
    val actionCount = if (challengeMode == ChallengeMode.RANDOM) randomCount else selectedActions.size
    val chips = buildPipelineChips(flashEnabled, recheckEnabled, actionCount)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFFF5F5F7))
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Card 1: Foto Acuan & Sensitivitas Pencocokan
        Card(
            colors = CardDefaults.cardColors(containerColor = Color.White),
            shape = RoundedCornerShape(18.dp),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(if (refHasError) Color(0xFFFFF3F3) else Color(0xFFF8F8FA))
                        .border(
                            1.dp,
                            if (refThumbnail != null) AuroraGreen.copy(alpha = 0.5f)
                            else if (refHasError) Color(0xFFE53935).copy(alpha = 0.4f)
                            else Color(0xFFE5E5EA),
                            RoundedCornerShape(14.dp)
                        )
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(64.dp)
                            .clip(CircleShape)
                            .background(Color.White)
                            .border(1.dp, Color(0xFFECECEF), CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        if (refThumbnail != null) {
                            Image(
                                bitmap = refThumbnail.asImageBitmap(),
                                contentDescription = "Foto acuan",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize()
                            )
                        } else {
                            ReferenceFaceAvatar(modifier = Modifier.size(58.dp))
                        }
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = refTitle,
                            fontSize = 14.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = when {
                                refThumbnail != null -> AuroraGreen
                                refHasError -> Color(0xFFD32F2F)
                                else -> Color(0xFF1F1F1F)
                            }
                        )
                        Spacer(Modifier.height(3.dp))
                        Text(
                            text = refSubtitle,
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                            color = Color(0xFF666666)
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = onPickGallery,
                        enabled = embedderReady && !refBusy,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, Color(0xFFDCDCE2)),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        GalleryLineIcon(color = AuroraOrange, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "Pilih dari Galeri",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFF222222),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    Button(
                        onClick = onCaptureDirect,
                        enabled = embedderReady && !refBusy,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = AuroraPeachBg,
                            contentColor = AuroraOrange
                        ),
                        border = BorderStroke(1.dp, AuroraOrange.copy(alpha = 0.35f)),
                        elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        CameraLineIcon(color = AuroraOrange, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "Foto Langsung",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = AuroraOrange,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                // Sensitivitas Pencocokan
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Sensitivitas Pencocokan",
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFF222222)
                        )
                        Text(
                            sensitivity.ruleLabel,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = AuroraOrange
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Sensitivity.entries.forEach { opt ->
                            val selected = opt == sensitivity
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (selected) AuroraPeachBg else Color.White,
                                border = BorderStroke(
                                    width = if (selected) 1.5.dp else 1.dp,
                                    color = if (selected) AuroraOrange else Color(0xFFE2E2E7)
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable { onSensitivityChange(opt) }
                            ) {
                                Text(
                                    text = opt.label,
                                    fontSize = 12.5.sp,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                    color = if (selected) AuroraOrange else Color(0xFF333333),
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.padding(vertical = 9.dp)
                                )
                            }
                        }
                    }
                }
            }
        }

        // Card 2: Ringkasan alur tahapan
        PipelineBar(chips = chips, activeStage = null)

        // Card 3: Tab Tes Acak / Pilih Aksi + grid 8 aksi
        Card(
            colors = CardDefaults.cardColors(containerColor = Color.White),
            shape = RoundedCornerShape(18.dp),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFFF2F2F5))
                        .padding(4.dp)
                ) {
                    ChallengeMode.entries.forEach { mode ->
                        val active = mode == challengeMode
                        Surface(
                            shape = RoundedCornerShape(9.dp),
                            color = if (active) Color.White else Color.Transparent,
                            shadowElevation = if (active) 1.dp else 0.dp,
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(9.dp))
                                .clickable { onChallengeModeChange(mode) }
                        ) {
                            Text(
                                text = mode.label,
                                fontSize = 13.sp,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                color = if (active) Color(0xFF1F1F1F) else Color(0xFF666666),
                                textAlign = TextAlign.Center,
                                modifier = Modifier.padding(vertical = 9.dp)
                            )
                        }
                    }
                }

                if (challengeMode == ChallengeMode.RANDOM) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            "Jumlah Aksi Acak",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF1F1F1F)
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            RANDOM_COUNT_OPTIONS.forEach { n ->
                                val active = n == randomCount
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (active) AuroraPeachBg else Color(0xFFF8F8FA),
                                    border = BorderStroke(
                                        if (active) 1.5.dp else 1.dp,
                                        if (active) AuroraOrange else Color(0xFFE2E2E7)
                                    ),
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable { onRandomCountChange(n) }
                                ) {
                                    Text(
                                        text = n.toString(),
                                        fontSize = 13.sp,
                                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                        color = if (active) AuroraOrange else Color(0xFF333333),
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier.padding(vertical = 9.dp)
                                    )
                                }
                            }
                        }
                        Text(
                            "Saat verifikasi dimulai, sistem mengacak $randomCount tantangan dari 8 aksi liveness (putar kepala, kedip, lirik, angguk, angkat alis, buka mulut).",
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                            color = Color(0xFF666666)
                        )
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Pilih Aksi (${selectedActions.size}/${LivenessAction.entries.size})",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF1F1F1F)
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "Semua",
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = AuroraOrange,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable { onSelectAllActions() }
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                            Text(" | ", fontSize = 12.sp, color = Color(0xFFCCCCCC))
                            Text(
                                "Hapus",
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.Medium,
                                color = Color(0xFF666666),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable { onClearActions() }
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }

                    // Grid 2 kolom × 4 baris
                    val rows = LivenessAction.entries.chunked(2)
                    Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
                        rows.forEach { pair ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(9.dp)
                            ) {
                                pair.forEach { act ->
                                    val selected = act in selectedActions
                                    ActionTile(
                                        action = act,
                                        selected = selected,
                                        onClick = { onToggleAction(act) },
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(2.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(Color(0xFFEEEEF2))
                )
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Durasi Rekam per Aksi",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF1F1F1F)
                        )
                        Text(
                            "${actionHoldSec} detik",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = AuroraOrange
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        ACTION_DURATION_OPTIONS.forEach { sec ->
                            val active = sec == actionHoldSec
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (active) AuroraPeachBg else Color(0xFFF8F8FA),
                                border = BorderStroke(
                                    if (active) 1.5.dp else 1.dp,
                                    if (active) AuroraOrange else Color(0xFFE2E2E7)
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable { onActionHoldSecChange(sec) }
                            ) {
                                Text(
                                    text = "${sec}s",
                                    fontSize = 13.sp,
                                    fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                    color = if (active) AuroraOrange else Color(0xFF333333),
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.padding(vertical = 8.dp)
                                )
                            }
                        }
                    }
                    Text(
                        "Setelah gerakan terdeteksi, video tetap direkam polos selama $actionHoldSec detik, lalu berhenti dan menunggu tombol Lanjutkan.",
                        fontSize = 11.5.sp,
                        lineHeight = 15.sp,
                        color = Color(0xFF666666)
                    )
                }
            }
        }

        // Card 4: Toggle Flash RGB Aurora
        Card(
            colors = CardDefaults.cardColors(containerColor = Color.White),
            shape = RoundedCornerShape(18.dp),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            RainbowDotIcon(modifier = Modifier.size(14.dp))
                            Spacer(Modifier.width(7.dp))
                            Text(
                                "Flash RGB Aurora",
                                fontSize = 13.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFF1F1F1F)
                            )
                        }
                        Spacer(Modifier.height(3.dp))
                        Text(
                            text = if (flashMode == FlashMode.RANDOM) {
                                "Acak: Merah, Kuning, Hijau, Biru, Putih."
                            } else {
                                "Otomatis: Merah → Kuning → Hijau → Biru → Putih."
                            },
                            fontSize = 11.5.sp,
                            color = Color(0xFF666666)
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Switch(
                        checked = flashEnabled,
                        onCheckedChange = onFlashEnabledChange,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.White,
                            checkedTrackColor = AuroraOrange,
                            uncheckedThumbColor = Color.White,
                            uncheckedTrackColor = Color(0xFFD5D5DC),
                            uncheckedBorderColor = Color.Transparent
                        )
                    )
                }

                if (flashEnabled) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(11.dp))
                            .background(Color(0xFFF2F2F5))
                            .padding(3.dp)
                    ) {
                        FlashMode.entries.forEach { mode ->
                            val active = mode == flashMode
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = if (active) Color.White else Color.Transparent,
                                shadowElevation = if (active) 1.dp else 0.dp,
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { onFlashModeChange(mode) }
                            ) {
                                Text(
                                    text = "Mode ${mode.label}",
                                    fontSize = 12.sp,
                                    fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                    color = if (active) AuroraOrange else Color(0xFF666666),
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.padding(vertical = 8.dp)
                                )
                            }
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FLASH_STEPS.forEach { step ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(10.dp)
                                        .clip(CircleShape)
                                        .background(step.color)
                                        .border(
                                            width = if (step.label == "Putih") 1.dp else 0.dp,
                                            color = if (step.label == "Putih") Color(0xFFCCCCCC) else Color.Transparent,
                                            shape = CircleShape
                                        )
                                )
                                Text(
                                    text = step.label,
                                    fontSize = 10.5.sp,
                                    color = Color(0xFF666666)
                                )
                            }
                        }
                    }
                }
            }
        }

        // Card 5: Toggle Cek Ulang Anti-Tukar Wajah
        Card(
            colors = CardDefaults.cardColors(containerColor = Color.White),
            shape = RoundedCornerShape(18.dp),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "Cek Ulang Anti-Tukar Wajah",
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF1F1F1F)
                    )
                    Spacer(Modifier.height(3.dp))
                    Text(
                        "Pastikan orang di tahap akhir tetap sama dengan foto acuan.",
                        fontSize = 11.5.sp,
                        color = Color(0xFF666666)
                    )
                }
                Spacer(Modifier.width(8.dp))
                Switch(
                    checked = recheckEnabled,
                    onCheckedChange = onRecheckEnabledChange,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color.White,
                        checkedTrackColor = AuroraGreen,
                        uncheckedThumbColor = Color.White,
                        uncheckedTrackColor = Color(0xFFD5D5DC),
                        uncheckedBorderColor = Color.Transparent
                    )
                )
            }
        }

        // Card 6: Kualitas Video Hasil Rekaman
        Card(
            colors = CardDefaults.cardColors(containerColor = Color.White),
            shape = RoundedCornerShape(18.dp),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(9.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Kualitas Video",
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF1F1F1F)
                    )
                    Text(
                        "${videoQuality.shortLabel} • ${videoQuality.fps} fps",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = AuroraOrange
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(11.dp))
                        .background(Color(0xFFF2F2F5))
                        .padding(3.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    VideoQuality.entries.forEach { q ->
                        val active = q == videoQuality
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = if (active) Color.White else Color.Transparent,
                            shadowElevation = if (active) 1.dp else 0.dp,
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { onVideoQualityChange(q) }
                        ) {
                            Text(
                                text = q.shortLabel,
                                fontSize = 12.5.sp,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                color = if (active) AuroraOrange else Color(0xFF555555),
                                textAlign = TextAlign.Center,
                                modifier = Modifier.padding(vertical = 8.dp)
                            )
                        }
                    }
                }
                Text(
                    text = when (videoQuality) {
                        VideoQuality.SD_480P -> "Hemat ruang & paling ringan (24 fps, ~1,5 Mbps). Rekaman polos tanpa hitungan."
                        VideoQuality.HD_720P -> "Seimbang, tajam & mulus (24 fps, ~3,5 Mbps). Disarankan untuk sebagian besar HP."
                        VideoQuality.FHD_1080P -> "Paling tajam (30 fps, ~6 Mbps). Ukuran file lebih besar; mengikuti batas kamera depan HP."
                    },
                    fontSize = 11.5.sp,
                    lineHeight = 15.sp,
                    color = Color(0xFF666666)
                )
            }
        }

        // Tombol utama Mulai Verifikasi
        Button(
            onClick = onStartVerify,
            enabled = canStart,
            colors = ButtonDefaults.buttonColors(
                containerColor = AuroraOrange,
                disabledContainerColor = Color(0xFFFFC1B3)
            ),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp)
        ) {
            Text(
                text = "Mulai Verifikasi",
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                color = Color.White
            )
        }

        OutlinedButton(
            onClick = onOpenHistory,
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, Color(0xFFDCDCE2)),
            modifier = Modifier
                .fillMaxWidth()
                .height(44.dp)
        ) {
            Text(
                text = if (historyCount > 0) "Riwayat Verifikasi ($historyCount)" else "Riwayat Verifikasi",
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = Color(0xFF333333)
            )
        }

        Text(
            text = when {
                !embedderReady -> aiStatus
                refThumbnail == null -> "Pilih atau ambil foto acuan terlebih dahulu • $aiStatus"
                actionCount == 0 -> "Pilih minimal 1 aksi liveness untuk memulai"
                else -> aiStatus
            },
            fontSize = 11.sp,
            color = Color(0xFF777777),
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 6.dp)
        )
    }
}

@Composable
private fun ActionTile(
    action: LivenessAction,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (selected) AuroraPeachBg else Color.White,
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = if (selected) AuroraOrange else Color(0xFFE5E5EA)
        ),
        modifier = modifier
            .height(58.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FaceActionIcon(action = action, modifier = Modifier.size(38.dp))
            Spacer(Modifier.width(7.dp))
            Text(
                text = action.title,
                fontSize = 12.sp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
                color = if (selected) AuroraOrange else Color(0xFF222222),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun PipelineBar(
    chips: List<PipelineChip>,
    activeStage: VerifyStage?
) {
    Surface(
        color = Color.White,
        shape = RoundedCornerShape(14.dp),
        shadowElevation = 1.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            chips.forEachIndexed { idx, chip ->
                val activeIdx = chips.indexOfFirst { it.stage == activeStage }
                val isCurrent = activeStage != null && chip.stage == activeStage
                val isDone = activeStage != null && activeIdx > idx
                val badgeBg = when {
                    isDone -> AuroraGreen
                    isCurrent -> chip.badgeColor
                    activeStage != null -> Color(0xFFE5E5EA)
                    else -> chip.badgeColor.copy(alpha = 0.14f)
                }
                val badgeText = when {
                    isDone || isCurrent -> Color.White
                    activeStage != null -> Color(0xFF777777)
                    else -> chip.badgeColor
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(20.dp)
                            .clip(CircleShape)
                            .background(badgeBg),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (isDone) "✓" else chip.number.toString(),
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = badgeText
                        )
                    }
                    Spacer(Modifier.width(5.dp))
                    Text(
                        text = chip.label,
                        fontSize = 11.5.sp,
                        fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
                        color = when {
                            isCurrent -> Color(0xFF1F1F1F)
                            isDone -> AuroraGreen
                            else -> Color(0xFF555555)
                        }
                    )
                    if (idx < chips.lastIndex) {
                        Text(
                            text = "  →",
                            fontSize = 11.sp,
                            color = Color(0xFFBBBBCC)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FrontCameraPreview(
    lifecycleOwner: androidx.lifecycle.LifecycleOwner,
    analysisExecutor: java.util.concurrent.ExecutorService,
    landmarkerBundle: FaceLandmarkerHelper.LiveLandmarker?,
    liveBitmapRef: AtomicReference<Bitmap?>,
    lastFrameTsRef: AtomicLong,
    videoQuality: VideoQuality = VideoQuality.SD_480P,
    onCameraReady: (Camera) -> Unit,
    onFrame: ((Bitmap, Long) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    DisposableEffect(Unit) {
        val future = ProcessCameraProvider.getInstance(context)
        onDispose {
            runCatching { future.get().unbindAll() }
        }
    }
    AndroidView(
        modifier = modifier,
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
                            Size(videoQuality.analysisWidth, videoQuality.analysisHeight),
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
                        if (rawBmp !== upright && !rawBmp.isRecycled) {
                            rawBmp.recycle()
                        }
                        liveBitmapRef.set(upright)
                        val tsNow = SystemClock.uptimeMillis()
                        val prevTs = lastFrameTsRef.get()
                        val ts = if (tsNow > prevTs) tsNow else prevTs + 1L
                        lastFrameTsRef.set(ts)
                        onFrame?.invoke(upright, ts)
                        // Jalankan MediaPipe pada resolusi ringkas agar frame kamera 720p/1080p tidak melambat
                        val detectBmp = scaleBitmapMaxDim(upright, 640)
                        helper.landmarker.detectAsync(
                            BitmapImageBuilder(detectBmp).build(),
                            ts
                        )
                    } finally {
                        imageProxy.close()
                    }
                }

                provider.unbindAll()
                val cam = provider.bindToLifecycle(
                    lifecycleOwner,
                    CameraSelector.DEFAULT_FRONT_CAMERA,
                    preview,
                    analysis
                )
                onCameraReady(cam)
            }, ContextCompat.getMainExecutor(ctx))
            previewView
        }
    )
}

@Composable
private fun CaptureReferenceScreen(
    lifecycleOwner: androidx.lifecycle.LifecycleOwner,
    analysisExecutor: java.util.concurrent.ExecutorService,
    landmarkerBundle: FaceLandmarkerHelper.LiveLandmarker?,
    liveBitmapRef: AtomicReference<Bitmap?>,
    lastFrameTsRef: AtomicLong,
    liveFaceCount: Int,
    livePrompt: String,
    onCameraReady: (Camera) -> Unit,
    onCapture: () -> Unit,
    onBack: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFFF5F5F7))
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                "‹ Kembali",
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = AuroraOrange,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(onClick = onBack)
                    .padding(horizontal = 6.dp, vertical = 4.dp)
            )
            Text(
                "Foto Acuan Langsung",
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                color = Color(0xFF1F1F1F)
            )
            Spacer(Modifier.width(64.dp))
        }

        Spacer(Modifier.height(28.dp))

        Box(
            modifier = Modifier
                .fillMaxWidth(0.78f)
                .aspectRatio(1f)
                .border(5.dp, if (liveFaceCount == 1) AuroraGreen else AuroraOrange, CircleShape)
                .padding(8.dp)
                .clip(CircleShape)
                .background(Color(0xFF1A1A1A))
        ) {
            FrontCameraPreview(
                lifecycleOwner = lifecycleOwner,
                analysisExecutor = analysisExecutor,
                landmarkerBundle = landmarkerBundle,
                liveBitmapRef = liveBitmapRef,
                lastFrameTsRef = lastFrameTsRef,
                onCameraReady = onCameraReady,
                modifier = Modifier.fillMaxSize()
            )
        }

        Spacer(Modifier.height(20.dp))

        Surface(
            shape = RoundedCornerShape(14.dp),
            color = Color.White,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = livePrompt,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = if (liveFaceCount == 1) AuroraGreen else Color(0xFF444444),
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(14.dp)
            )
        }

        Spacer(Modifier.weight(1f))

        Button(
            onClick = onCapture,
            enabled = liveFaceCount == 1,
            colors = ButtonDefaults.buttonColors(
                containerColor = AuroraOrange,
                disabledContainerColor = Color(0xFFFFC1B3)
            ),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp)
        ) {
            Text("Ambil Foto Acuan", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Color.White)
        }
    }
}

@Composable
private fun VerifyScreen(
    lifecycleOwner: androidx.lifecycle.LifecycleOwner,
    analysisExecutor: java.util.concurrent.ExecutorService,
    landmarkerBundle: FaceLandmarkerHelper.LiveLandmarker?,
    liveBitmapRef: AtomicReference<Bitmap?>,
    lastFrameTsRef: AtomicLong,
    stageRef: AtomicReference<VerifyStage>,
    videoRecorderRef: AtomicReference<VideoClipSessionRecorder?>,
    config: VerificationConfig,
    stage: VerifyStage,
    pausePrompt: PausePromptState?,
    flashIdx: Int,
    actionIndex: Int,
    actionProgress: Float,
    actionStatus: String,
    actionTimeLeftSec: Int,
    actionRecordingHold: Boolean,
    actionHoldLeftSec: Int,
    actionHoldProgress: Float,
    recheckTimeLeftSec: Int,
    liveFaceCount: Int,
    liveSkinY: Float,
    liveSimilarityPct: Int?,
    liveCosine: Float?,
    livePrompt: String,
    onCameraReady: (Camera) -> Unit,
    onContinue: () -> Unit,
    onCancel: () -> Unit
) {
    val currentFlash = if (stage == VerifyStage.RGB_FLASH) FLASH_STEPS[flashIdx] else null
    val pageBg = currentFlash?.color ?: Color(0xFFF5F5F7)
    val textPrimary = if (currentFlash?.darkText == false) Color.White else Color(0xFF1F1F1F)
    val textMuted = if (currentFlash?.darkText == false) Color(0xDDFFFFFF) else Color(0xFF666666)
    val chips = buildPipelineChips(config.flashEnabled, config.recheckEnabled, config.queue.size)
    val currentAction = config.queue.getOrNull(actionIndex)
    val activeChipStage = if (stage == VerifyStage.READY_PAUSE) {
        if (pausePrompt?.nextTarget == NextStageTarget.RECHECK) VerifyStage.RECHECK else VerifyStage.ACTION
    } else {
        stage
    }

    val targetRingColor = when {
        stage == VerifyStage.RGB_FLASH && currentFlash?.label == "Putih" -> Color(0xFFD0D0D8)
        stage == VerifyStage.RGB_FLASH -> Color.White
        stage == VerifyStage.READY_PAUSE && pausePrompt?.completedPassed == true -> AuroraGreen
        stage == VerifyStage.READY_PAUSE -> Color(0xFFD32F2F)
        actionRecordingHold -> AuroraGreen
        liveFaceCount == 1 && (stage == VerifyStage.ACTION) -> AuroraOrange
        liveFaceCount == 1 && liveCosine != null && liveCosine >= config.sensitivity.minCosine -> AuroraGreen
        else -> AuroraOrange
    }
    val ringColor by animateColorAsState(
        targetValue = targetRingColor,
        animationSpec = tween(durationMillis = 220),
        label = "ringColor"
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(pageBg)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 14.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                "✕ Batal",
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (currentFlash?.darkText == false) Color.White else AuroraOrange,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(onClick = onCancel)
                    .padding(horizontal = 6.dp, vertical = 4.dp)
            )
            Text(
                when (stage) {
                    VerifyStage.FACE_MATCH -> "Cek & Cocokkan Wajah"
                    VerifyStage.RGB_FLASH -> "Flash RGB • ${currentFlash?.label ?: ""}"
                    VerifyStage.ACTION -> "Aksi ${actionIndex + 1}/${config.queue.size}"
                    VerifyStage.READY_PAUSE -> "Siap Lanjut"
                    VerifyStage.RECHECK -> "Cek Ulang Anti-Tukar"
                },
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                color = textPrimary
            )
            Text(
                when (stage) {
                    VerifyStage.ACTION -> if (actionRecordingHold) "${actionHoldLeftSec}s" else "${actionTimeLeftSec}s"
                    VerifyStage.RECHECK -> "${recheckTimeLeftSec}s"
                    else -> ""
                },
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                color = if (stage == VerifyStage.ACTION && actionRecordingHold) AuroraGreen else textMuted,
                modifier = Modifier.width(42.dp),
                textAlign = TextAlign.End
            )
        }

        Spacer(Modifier.height(10.dp))

        if (stage != VerifyStage.RGB_FLASH) {
            PipelineBar(chips = chips, activeStage = activeChipStage)
            Spacer(Modifier.height(16.dp))
        } else {
            Spacer(Modifier.height(12.dp))
            Text(
                "Mode ${config.flashMode.label} • AE/AWB terkunci • Layar 100%",
                fontSize = 12.sp,
                color = textMuted,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(18.dp))
        }

        Box(
            modifier = Modifier
                .fillMaxWidth(0.74f)
                .aspectRatio(1f)
                .border(6.dp, ringColor, CircleShape)
                .padding(8.dp)
                .clip(CircleShape)
                .background(Color(0xFF1A1A1A))
        ) {
            FrontCameraPreview(
                lifecycleOwner = lifecycleOwner,
                analysisExecutor = analysisExecutor,
                landmarkerBundle = landmarkerBundle,
                liveBitmapRef = liveBitmapRef,
                lastFrameTsRef = lastFrameTsRef,
                videoQuality = config.videoQuality,
                onCameraReady = onCameraReady,
                onFrame = { bmp, ts ->
                    val curStage = stageRef.get()
                    if (curStage == VerifyStage.RGB_FLASH || curStage == VerifyStage.ACTION) {
                        videoRecorderRef.get()?.offerFrame(bmp, ts)
                    }
                },
                modifier = Modifier.fillMaxSize()
            )
        }

        Spacer(Modifier.height(18.dp))

        when {
            stage == VerifyStage.READY_PAUSE && pausePrompt != null -> {
                val ok = pausePrompt.completedPassed
                val badgeBg = if (ok) AuroraGreenBg else Color(0xFFFFF1F0)
                val badgeColor = if (ok) AuroraGreen else Color(0xFFD32F2F)
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color.White),
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Surface(
                            shape = CircleShape,
                            color = badgeBg,
                            border = BorderStroke(1.5.dp, badgeColor),
                            modifier = Modifier.size(48.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    text = if (ok) "✓" else "!",
                                    fontSize = 22.sp,
                                    fontWeight = FontWeight.ExtraBold,
                                    color = badgeColor
                                )
                            }
                        }
                        Text(
                            text = pausePrompt.completedLabel,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = badgeColor,
                            textAlign = TextAlign.Center
                        )
                        Text(
                            text = pausePrompt.helperText,
                            fontSize = 12.5.sp,
                            lineHeight = 17.sp,
                            color = Color(0xFF555555),
                            textAlign = TextAlign.Center
                        )
                        Button(
                            onClick = onContinue,
                            colors = ButtonDefaults.buttonColors(containerColor = AuroraOrange),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(46.dp)
                        ) {
                            Text(
                                text = pausePrompt.buttonLabel,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )
                        }
                    }
                }
            }

            stage == VerifyStage.ACTION && currentAction != null -> {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color.White),
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        FaceActionIcon(action = currentAction, modifier = Modifier.size(64.dp))
                        Text(
                            currentAction.title,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = if (actionRecordingHold) AuroraGreen else Color(0xFF1F1F1F)
                        )
                        if (actionRecordingHold) {
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = AuroraGreenBg,
                                border = BorderStroke(1.dp, AuroraGreen.copy(alpha = 0.55f))
                            ) {
                                Text(
                                    text = "● Merekam sisa ${actionHoldLeftSec}s",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = AuroraGreen,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                )
                            }
                        } else {
                            Text(
                                actionStatus.ifBlank { currentAction.instruction },
                                fontSize = 13.sp,
                                color = Color(0xFF555555),
                                textAlign = TextAlign.Center
                            )
                        }
                        val targetBar = if (actionRecordingHold) actionHoldProgress else actionProgress
                        val smoothProgress by animateFloatAsState(
                            targetValue = targetBar.coerceIn(0f, 1f),
                            animationSpec = tween(durationMillis = 100),
                            label = "actionProgress"
                        )
                        LinearProgressIndicator(
                            progress = { smoothProgress },
                            color = if (actionRecordingHold) AuroraGreen else AuroraOrange,
                            trackColor = Color(0xFFEEEEF2),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(8.dp)
                                .clip(RoundedCornerShape(4.dp))
                        )
                        Text(
                            text = if (actionRecordingHold) {
                                "Hitungan hanya tampil di layar, tidak ikut ke dalam video."
                            } else {
                                "Durasi rekam pasca-deteksi: ${config.actionHoldSec} detik • ${config.videoQuality.shortLabel}"
                            },
                            fontSize = 11.sp,
                            color = Color(0xFF777777),
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }

            else -> {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color.White.copy(alpha = 0.94f)),
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = if (stage == VerifyStage.RGB_FLASH) {
                                "Memindai pantulan warna ${currentFlash?.label ?: ""}..."
                            } else {
                                livePrompt
                            },
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF1F1F1F),
                            textAlign = TextAlign.Center
                        )
                        if (liveSimilarityPct != null && liveCosine != null) {
                            Text(
                                text = "Kemiripan: ${liveSimilarityPct}% (cos=${FaceMath.formatCosine(liveCosine)}) • Target ${config.sensitivity.minPercent}%",
                                fontSize = 12.sp,
                                color = if (liveCosine >= config.sensitivity.minCosine) AuroraGreen else Color(0xFF666666)
                            )
                        }
                        Text(
                            text = "Cahaya kulit (Y): ${liveSkinY.toInt()} • ${FaceMath.getLightProfile(if (liveSkinY > 0f) liveSkinY else 120f).label}",
                            fontSize = 11.5.sp,
                            color = Color(0xFF777777)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ResultScreen(
    config: VerificationConfig,
    initialMatchPct: Int?,
    initialMatchCos: Float?,
    flashRecords: List<FlashStepRecord>,
    flashVerdict: FlashAntiSpoofVerdict?,
    sessionLightLabel: String,
    sessionTimestampMs: Long,
    lastHistoryEntry: VerificationHistoryEntry?,
    actionRecords: List<ActionStepRecord>,
    videoClips: List<VideoClipRef>,
    recheckPassed: Boolean?,
    recheckPct: Int?,
    recheckCos: Float?,
    onOpenHistory: () -> Unit,
    onRetry: () -> Unit,
    onBackSetup: () -> Unit
) {
    val context = LocalContext.current
    var csvCopied by remember { mutableStateOf(false) }
    var activeClipIndex by remember { mutableStateOf<Int?>(null) }

    val flashOrderList = config.flashOrder.ifEmpty { FLASH_STEPS.map { it.label } }
    val allActionsPassed = actionRecords.size == config.queue.size && actionRecords.all { it.passed }
    val flashOk = !config.flashEnabled || flashVerdict?.passed == true
    val recheckOk = !config.recheckEnabled || recheckPassed == true
    val overallPassed = initialMatchPct != null && flashOk && allActionsPassed && recheckOk

    val accent = if (overallPassed) AuroraGreen else Color(0xFFD32F2F)
    val accentBg = if (overallPassed) AuroraGreenBg else Color(0xFFFFF1F0)
    val failReason = when {
        initialMatchPct == null -> "Pencocokan wajah awal belum selesai."
        config.flashEnabled && !flashOk -> flashVerdict?.summary ?: "Flash RGB anti-spoof belum lulus."
        !allActionsPassed -> "Beberapa tantangan aksi belum selesai."
        config.recheckEnabled && !recheckOk -> "Cek ulang anti-tukar wajah tidak cocok."
        else -> "Semua tahapan wajah cocok, anti-spoof & liveness lolos."
    }

    if (activeClipIndex != null && videoClips.isNotEmpty()) {
        VideoClipPlayerDialog(
            clips = videoClips,
            initialIndex = activeClipIndex!!,
            sessionTimestampMs = sessionTimestampMs,
            onDismiss = { activeClipIndex = null }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFFF5F5F7))
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Header Verdict Card
        Card(
            colors = CardDefaults.cardColors(containerColor = accentBg),
            shape = RoundedCornerShape(20.dp),
            border = BorderStroke(1.5.dp, accent),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    modifier = Modifier
                        .size(54.dp)
                        .clip(CircleShape)
                        .background(accent),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (overallPassed) "✓" else "✕",
                        fontSize = 26.sp,
                        fontWeight = FontWeight.ExtraBold,
                        color = Color.White
                    )
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    if (overallPassed) "VERIFIKASI BERHASIL" else "VERIFIKASI GAGAL",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.ExtraBold,
                    color = accent
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    failReason,
                    fontSize = 12.5.sp,
                    color = Color(0xFF444444),
                    textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    InfoPill(VerificationHistoryStore.formatTimestamp(sessionTimestampMs))
                    InfoPill(config.sensitivity.label)
                    InfoPill(sessionLightLabel)
                }
            }
        }

        // 3-Column Quick Scorecard
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            MetricCard(
                title = "Cocok Awal",
                value = if (initialMatchPct != null) "${initialMatchPct}%" else "--",
                ok = initialMatchPct != null,
                modifier = Modifier.weight(1f)
            )
            MetricCard(
                title = "Flash RGB",
                value = if (!config.flashEnabled) "Off" else "${flashVerdict?.passedSteps ?: 0}/${flashOrderList.size}",
                ok = flashOk,
                modifier = Modifier.weight(1f)
            )
            MetricCard(
                title = "Aksi Lulus",
                value = "${actionRecords.count { it.passed }}/${config.queue.size}",
                ok = allActionsPassed,
                modifier = Modifier.weight(1f)
            )
        }

        // Detail Flash RGB Anti-Spoof
        if (config.flashEnabled) {
            val rgbClipIdx = videoClips.indexOfFirst { it.kind == "RGB" }
            Card(
                colors = CardDefaults.cardColors(containerColor = Color.White),
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                            RainbowDotIcon(modifier = Modifier.size(14.dp))
                            Spacer(Modifier.width(7.dp))
                            Text(
                                "Flash RGB (${config.flashMode.label})",
                                fontSize = 13.5.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (rgbClipIdx >= 0) {
                                PlayClipButton(onClick = { activeClipIndex = rgbClipIdx })
                            }
                            Text(
                                text = if (flashVerdict?.passed == true) "✓ Lulus" else "✕ Gagal",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (flashVerdict?.passed == true) AuroraGreen else Color(0xFFD32F2F)
                            )
                        }
                    }
                    Text(
                        text = flashVerdict?.summary ?: "Tidak ada data Flash RGB.",
                        fontSize = 11.5.sp,
                        color = Color(0xFF666666)
                    )
                    Text(
                        text = "Urutan: ${flashOrderList.joinToString(" → ")}",
                        fontSize = 11.sp,
                        color = Color(0xFF777777)
                    )
                    if (flashRecords.isNotEmpty()) {
                        val rows = flashRecords.chunked(2)
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            rows.forEach { pair ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    pair.forEach { rec ->
                                        val swatch = FLASH_STEPS.firstOrNull { it.label == rec.label }?.color
                                            ?: Color.Gray
                                        FlashStepMiniCard(
                                            record = rec,
                                            swatch = swatch,
                                            modifier = Modifier.weight(1f)
                                        )
                                    }
                                    if (pair.size == 1) {
                                        Spacer(Modifier.weight(1f))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Detail Tantangan Aksi & Cek Ulang
        Card(
            colors = CardDefaults.cardColors(containerColor = Color.White),
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(9.dp)
            ) {
                Text("Detail Tantangan Aksi", fontSize = 13.5.sp, fontWeight = FontWeight.Bold)
                actionRecords.forEachIndexed { idx, rec ->
                    val sec = ((rec.durationMs / 100L) / 10f).toString()
                    val clipIdx = videoClips.indexOfFirst { it.kind == "ACTION" && it.actionIndex == idx }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = rec.action.title,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Color(0xFF222222)
                            )
                            Text(
                                text = if (rec.passed) "✓ Lulus (${sec}s)" else "✕ Timeout (${sec}s)",
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (rec.passed) AuroraGreen else Color(0xFFD32F2F)
                            )
                        }
                        if (clipIdx >= 0) {
                            Spacer(Modifier.width(8.dp))
                            PlayClipButton(onClick = { activeClipIndex = clipIdx })
                        }
                    }
                }

                if (config.recheckEnabled) {
                    Spacer(Modifier.height(2.dp))
                    ResultRow(
                        label = "Cek Ulang Anti-Tukar",
                        value = when {
                            recheckPassed == true && recheckPct != null && recheckCos != null ->
                                "✓ ${recheckPct}% (cos=${FaceMath.formatCosine(recheckCos)})"
                            recheckPct != null && recheckCos != null ->
                                "✕ ${recheckPct}% (cos=${FaceMath.formatCosine(recheckCos)})"
                            else -> "✕ Timeout / Tidak cocok"
                        },
                        ok = recheckPassed == true
                    )
                }
            }
        }

        Button(
            onClick = onRetry,
            colors = ButtonDefaults.buttonColors(containerColor = AuroraOrange),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
        ) {
            Text("Ulangi Verifikasi", fontWeight = FontWeight.Bold, color = Color.White)
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = {
                    val entry = lastHistoryEntry ?: return@OutlinedButton
                    val csv = VerificationHistoryStore.toCsv(listOf(entry))
                    csvCopied = VerificationHistoryStore.copyToClipboard(context, "Aurora CSV", csv)
                },
                enabled = lastHistoryEntry != null,
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, Color(0xFFDCDCE2)),
                modifier = Modifier
                    .weight(1f)
                    .height(44.dp)
            ) {
                Text(
                    if (csvCopied) "✓ CSV Disalin" else "Salin Log CSV",
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (csvCopied) AuroraGreen else Color(0xFF222222)
                )
            }
            OutlinedButton(
                onClick = onOpenHistory,
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, Color(0xFFDCDCE2)),
                modifier = Modifier
                    .weight(1f)
                    .height(44.dp)
            ) {
                Text(
                    "Lihat Riwayat",
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFF222222)
                )
            }
        }

        OutlinedButton(
            onClick = onBackSetup,
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, Color(0xFFDCDCE2)),
            modifier = Modifier
                .fillMaxWidth()
                .height(46.dp)
        ) {
            Text("Kembali ke Pengaturan", fontWeight = FontWeight.SemiBold, color = Color(0xFF222222))
        }
    }
}

@Composable
private fun InfoPill(text: String) {
    Surface(
        color = Color.White.copy(alpha = 0.85f),
        shape = RoundedCornerShape(20.dp),
        border = BorderStroke(1.dp, Color(0xFFE0E0E5))
    ) {
        Text(
            text = text,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.Medium,
            color = Color(0xFF444444),
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
        )
    }
}

@Composable
private fun MetricCard(
    title: String,
    value: String,
    ok: Boolean,
    modifier: Modifier = Modifier
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = Color.White),
        shape = RoundedCornerShape(14.dp),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 12.dp, horizontal = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = value,
                fontSize = 16.sp,
                fontWeight = FontWeight.ExtraBold,
                color = if (ok) AuroraGreen else Color(0xFFD32F2F)
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = title,
                fontSize = 11.sp,
                color = Color(0xFF666666)
            )
        }
    }
}

@Composable
private fun FlashStepMiniCard(
    record: FlashStepRecord,
    swatch: Color,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (record.passed) AuroraGreenBg.copy(alpha = 0.65f) else Color(0xFFFFF5F5),
        border = BorderStroke(
            1.dp,
            if (record.passed) AuroraGreen.copy(alpha = 0.45f) else Color(0xFFE53935).copy(alpha = 0.35f)
        ),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(swatch)
                            .border(
                                width = if (record.label.equals("Putih", ignoreCase = true)) 1.dp else 0.dp,
                                color = if (record.label.equals("Putih", ignoreCase = true)) Color(0xFFCCCCCC) else Color.Transparent,
                                shape = CircleShape
                            )
                    )
                    Spacer(Modifier.width(5.dp))
                    Text(record.label, fontSize = 11.5.sp, fontWeight = FontWeight.Bold, color = Color(0xFF222222))
                }
                Text(
                    text = if (record.passed) "✓" else "✕",
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (record.passed) AuroraGreen else Color(0xFFD32F2F)
                )
            }
            Text(
                text = "Δ(${record.dr}, ${record.dg}, ${record.db})",
                fontSize = 10.5.sp,
                color = Color(0xFF555555)
            )
            Text(
                text = if (record.expectedChannel == "Y") {
                    "ΔY ${FaceMath.formatOneDecimal(record.chromaScore)} / ≥${FaceMath.formatOneDecimal(record.threshold)}"
                } else {
                    "Skor ${FaceMath.formatOneDecimal(record.chromaScore)} / ≥${FaceMath.formatOneDecimal(record.threshold)}"
                },
                fontSize = 10.sp,
                color = if (record.passed) AuroraGreen else Color(0xFFD32F2F)
            )
        }
    }
}

@Composable
private fun HistoryScreen(
    entries: List<VerificationHistoryEntry>,
    onDeleteEntry: (Long) -> Unit,
    onClearHistory: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    var csvCopied by remember { mutableStateOf(false) }
    var playingEntry by remember { mutableStateOf<VerificationHistoryEntry?>(null) }
    val passCount = entries.count { it.overallPassed }
    val failCount = entries.size - passCount

    val activePlayEntry = playingEntry
    if (activePlayEntry != null && activePlayEntry.videoClips.isNotEmpty()) {
        VideoClipPlayerDialog(
            clips = activePlayEntry.videoClips,
            initialIndex = 0,
            sessionTimestampMs = activePlayEntry.timestampMs,
            onDismiss = { playingEntry = null }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFFF5F5F7))
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "‹ Kembali",
                fontSize = 14.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = AuroraOrange,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(onClick = onBack)
                    .padding(horizontal = 6.dp, vertical = 4.dp)
            )
            Text(
                "Riwayat Verifikasi",
                fontSize = 15.5.sp,
                fontWeight = FontWeight.Bold,
                color = Color(0xFF1F1F1F)
            )
            Spacer(Modifier.width(64.dp))
        }

        // Ringkasan Total / Lulus / Gagal
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            MetricCard(title = "Total", value = entries.size.toString(), ok = true, modifier = Modifier.weight(1f))
            MetricCard(title = "Lulus", value = passCount.toString(), ok = true, modifier = Modifier.weight(1f))
            MetricCard(title = "Gagal", value = failCount.toString(), ok = failCount == 0, modifier = Modifier.weight(1f))
        }

        if (entries.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = {
                        val csv = VerificationHistoryStore.toCsv(entries)
                        csvCopied = VerificationHistoryStore.copyToClipboard(context, "Aurora History CSV", csv)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = AuroraOrange),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(44.dp)
                ) {
                    Text(
                        if (csvCopied) "✓ CSV Disalin!" else "Salin Semua CSV",
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                }
                OutlinedButton(
                    onClick = onClearHistory,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, Color(0xFFE53935).copy(alpha = 0.5f)),
                    modifier = Modifier.height(44.dp)
                ) {
                    Text(
                        "Hapus Semua",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color(0xFFD32F2F)
                    )
                }
            }

            entries.forEach { entry ->
                HistoryEntryCard(
                    entry = entry,
                    onPlayVideos = { playingEntry = entry },
                    onDelete = { onDeleteEntry(entry.id) }
                )
            }
        } else {
            Card(
                colors = CardDefaults.cardColors(containerColor = Color.White),
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "Belum ada riwayat verifikasi tersimpan di perangkat ini.",
                    fontSize = 13.sp,
                    color = Color(0xFF666666),
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(24.dp)
                )
            }
        }
    }
}

@Composable
private fun HistoryEntryCard(
    entry: VerificationHistoryEntry,
    onPlayVideos: () -> Unit,
    onDelete: () -> Unit
) {
    val badgeColor = if (entry.overallPassed) AuroraGreen else Color(0xFFD32F2F)
    Card(
        colors = CardDefaults.cardColors(containerColor = Color.White),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(13.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    VerificationHistoryStore.formatTimestamp(entry.timestampMs),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFF222222)
                )
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = badgeColor.copy(alpha = 0.14f)
                ) {
                    Text(
                        text = if (entry.overallPassed) "✓ LULUS" else "✕ GAGAL",
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.ExtraBold,
                        color = badgeColor,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
            }
            Text(
                text = "Cocok ${entry.initialPct}% (${FaceMath.formatCosine(entry.initialCos)}) • ${entry.sensitivityLabel} • ${entry.lightLabel}",
                fontSize = 11.5.sp,
                color = Color(0xFF555555)
            )
            if (entry.flashEnabled) {
                val modeText = if (entry.flashMode.isNotBlank()) " (${entry.flashMode})" else ""
                Text(
                    text = "Flash RGB$modeText: ${entry.flashStepsPassed}/${entry.flashTotalSteps} warna • ${if (entry.flashPassed) "Lulus" else "Gagal"} (skor ${FaceMath.formatOneDecimal(entry.flashAvgScore)})",
                    fontSize = 11.sp,
                    color = if (entry.flashPassed) AuroraGreen else Color(0xFFD32F2F)
                )
                if (entry.flashOrder.isNotBlank()) {
                    Text(
                        text = "Urutan: ${entry.flashOrder.replace(">", " → ")}",
                        fontSize = 10.5.sp,
                        color = Color(0xFF777777),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Text(
                text = "Aksi ${entry.actionsPassed}/${entry.actionsTotal}: ${entry.actionsSummary}",
                fontSize = 11.sp,
                color = Color(0xFF666666),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (entry.videoClips.isNotEmpty()) {
                    PlayClipButton(
                        label = "▶ Putar Video (${entry.videoClips.size})",
                        onClick = onPlayVideos
                    )
                } else {
                    Text(
                        text = "Tanpa video",
                        fontSize = 10.5.sp,
                        color = Color(0xFF999999)
                    )
                }

                Text(
                    text = "Hapus",
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFFD32F2F),
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(onClick = onDelete)
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }
        }
    }
}

@Composable
private fun ResultRow(label: String, value: String, ok: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, fontSize = 12.sp, color = Color(0xFF555555))
        Text(
            value,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            color = if (ok) AuroraGreen else Color(0xFFD32F2F)
        )
    }
}
