package com.aurora.facematch

import com.google.mediapipe.tasks.components.containers.NormalizedLandmark
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarkerResult
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class FaceMetrics(
    val yawRatio: Float,
    val pitchRatio: Float,
    val blinkLeft: Float,
    val blinkRight: Float,
    val irisOffsetX: Float,
    val hasIris: Boolean,
    val lookRightScore: Float,
    val lookLeftScore: Float,
    val browUp: Float,
    val jawOpen: Float,
    val lipGapRatio: Float
) {
    val isFacingForward: Boolean
        get() = abs(yawRatio) < 0.14f
}

data class ActionUpdate(
    val progress: Float,
    val completed: Boolean,
    val statusText: String
)

object LivenessDetector {
    fun extractMetrics(
        result: FaceLandmarkerResult,
        landmarks: List<NormalizedLandmark>
    ): FaceMetrics {
        val midCheekX = 0.5f * (landmarks[234].x() + landmarks[454].x())
        val faceW = max(1e-4f, abs(landmarks[454].x() - landmarks[234].x()))
        val yawRatio = (landmarks[1].x() - midCheekX) / faceW

        val midEyeY = 0.5f * (landmarks[33].y() + landmarks[263].y())
        val faceH = max(1e-4f, abs(landmarks[152].y() - landmarks[10].y()))
        val pitchRatio = (landmarks[1].y() - midEyeY) / faceH

        val lipGapRatio = abs(landmarks[14].y() - landmarks[13].y()) / faceH

        val hasIris = landmarks.size >= 474
        val irisOffsetX = if (hasIris) {
            val e1Min = min(landmarks[33].x(), landmarks[133].x())
            val e1Max = max(landmarks[33].x(), landmarks[133].x())
            val e1W = max(1e-4f, e1Max - e1Min)

            val e2Min = min(landmarks[362].x(), landmarks[263].x())
            val e2Max = max(landmarks[362].x(), landmarks[263].x())
            val e2W = max(1e-4f, e2Max - e2Min)

            val c1 = 0.5f * (e1Min + e1Max)
            val c2 = 0.5f * (e2Min + e2Max)
            val i1 = landmarks[468].x()
            val i2 = landmarks[473].x()

            val pos1: Float
            val pos2: Float
            if (abs(i1 - c1) <= abs(i1 - c2)) {
                pos1 = (i1 - e1Min) / e1W
                pos2 = (i2 - e2Min) / e2W
            } else {
                pos1 = (i2 - e1Min) / e1W
                pos2 = (i1 - e2Min) / e2W
            }
            0.5f * (pos1 + pos2)
        } else {
            0.5f
        }

        val bsMap = HashMap<String, Float>()
        val bsList = result.faceBlendshapes().orElse(null)?.firstOrNull()
        if (bsList != null) {
            for (cat in bsList) {
                bsMap[cat.categoryName()] = cat.score()
            }
        }

        val blinkLeft = bsMap["eyeBlinkLeft"] ?: 0f
        val blinkRight = bsMap["eyeBlinkRight"] ?: 0f
        val lookOutL = bsMap["eyeLookOutLeft"] ?: 0f
        val lookInR = bsMap["eyeLookInRight"] ?: 0f
        val lookInL = bsMap["eyeLookInLeft"] ?: 0f
        val lookOutR = bsMap["eyeLookOutRight"] ?: 0f
        val browInner = bsMap["browInnerUp"] ?: 0f
        val browOuterL = bsMap["browOuterUpLeft"] ?: 0f
        val browOuterR = bsMap["browOuterUpRight"] ?: 0f
        val jawOpen = bsMap["jawOpen"] ?: 0f

        return FaceMetrics(
            yawRatio = yawRatio,
            pitchRatio = pitchRatio,
            blinkLeft = blinkLeft,
            blinkRight = blinkRight,
            irisOffsetX = irisOffsetX,
            hasIris = hasIris,
            // Karena frame depan di-mirror (mirrorX = true), arah lirik kanan/kiri memakai irisOffsetX sebagai acuan utama.
            lookRightScore = max(lookOutL, lookInR),
            lookLeftScore = max(lookInL, lookOutR),
            browUp = max(browInner, 0.5f * (browOuterL + browOuterR)),
            jawOpen = jawOpen,
            lipGapRatio = lipGapRatio
        )
    }
}

class ActionTracker(private val action: LivenessAction) {
    private var baselineFrames = 0
    private var yawSum = 0f
    private var pitchSum = 0f
    private var irisSum = 0f
    private var browSum = 0f

    private var baseYaw = 0f
    private var basePitch = 0f
    private var baseIris = 0.5f
    private var baseBrow = 0f

    private var minPitch = Float.MAX_VALUE
    private var maxPitch = -Float.MAX_VALUE
    private var sawEyesOpen = false
    private var sawBlinkClosed = false
    private var holdFrames = 0

    fun reset() {
        baselineFrames = 0
        yawSum = 0f
        pitchSum = 0f
        irisSum = 0f
        browSum = 0f
        baseYaw = 0f
        basePitch = 0f
        baseIris = 0.5f
        baseBrow = 0f
        minPitch = Float.MAX_VALUE
        maxPitch = -Float.MAX_VALUE
        sawEyesOpen = false
        sawBlinkClosed = false
        holdFrames = 0
    }

    fun update(m: FaceMetrics): ActionUpdate {
        if (baselineFrames < 3) {
            yawSum += m.yawRatio
            pitchSum += m.pitchRatio
            irisSum += m.irisOffsetX
            browSum += m.browUp
            baselineFrames++
            if (baselineFrames == 3) {
                baseYaw = yawSum / 3f
                basePitch = pitchSum / 3f
                baseIris = irisSum / 3f
                baseBrow = browSum / 3f
                minPitch = basePitch
                maxPitch = basePitch
            }
            return ActionUpdate(0.05f, false, "Kalibrasi posisi awal...")
        }

        return when (action) {
            LivenessAction.TURN_RIGHT -> {
                val target = 0.14f
                val delta = max(m.yawRatio - baseYaw, m.yawRatio)
                val p = (delta / target).coerceIn(0f, 1f)
                if (delta >= target) holdFrames++ else holdFrames = max(0, holdFrames - 1)
                val done = holdFrames >= 2
                ActionUpdate(p, done, if (done) "Berhasil!" else "Putar kepala lebih ke kanan")
            }

            LivenessAction.TURN_LEFT -> {
                val target = 0.14f
                val delta = max(baseYaw - m.yawRatio, -m.yawRatio)
                val p = (delta / target).coerceIn(0f, 1f)
                if (delta >= target) holdFrames++ else holdFrames = max(0, holdFrames - 1)
                val done = holdFrames >= 2
                ActionUpdate(p, done, if (done) "Berhasil!" else "Putar kepala lebih ke kiri")
            }

            LivenessAction.BLINK -> {
                val avgBlink = 0.5f * (m.blinkLeft + m.blinkRight)
                if (avgBlink < 0.25f) sawEyesOpen = true
                if (sawEyesOpen && m.blinkLeft >= 0.42f && m.blinkRight >= 0.42f) {
                    sawBlinkClosed = true
                }
                val p = when {
                    sawBlinkClosed && avgBlink < 0.30f -> 1f
                    sawBlinkClosed -> 0.85f
                    sawEyesOpen -> (avgBlink / 0.42f).coerceIn(0.15f, 0.75f)
                    else -> 0.05f
                }
                val done = sawBlinkClosed && avgBlink < 0.30f
                val msg = when {
                    done -> "Kedipan terdeteksi!"
                    sawBlinkClosed -> "Buka mata kembali"
                    else -> "Kedipkan kedua mata"
                }
                ActionUpdate(p, done, msg)
            }

            LivenessAction.LOOK_RIGHT -> {
                if (!m.hasIris) {
                    val p = (max(m.lookRightScore, m.lookLeftScore) / 0.42f).coerceIn(0f, 1f)
                    if (p >= 1f) holdFrames++ else holdFrames = max(0, holdFrames - 1)
                    ActionUpdate(p, holdFrames >= 2, if (holdFrames >= 2) "Berhasil!" else "Lirik ke kanan")
                } else {
                    val target = 0.048f
                    val irisProgress = (m.irisOffsetX - baseIris) / target
                    val bsProgress = max(m.lookRightScore, m.lookLeftScore) / 0.50f
                    val p = max(irisProgress, bsProgress * 0.85f).coerceIn(0f, 1f)
                    if (irisProgress >= 1f || bsProgress >= 1f) holdFrames++ else holdFrames = max(0, holdFrames - 1)
                    val done = holdFrames >= 2
                    ActionUpdate(p, done, if (done) "Berhasil!" else "Arahkan bola mata ke kanan")
                }
            }

            LivenessAction.LOOK_LEFT -> {
                if (!m.hasIris) {
                    val p = (max(m.lookLeftScore, m.lookRightScore) / 0.42f).coerceIn(0f, 1f)
                    if (p >= 1f) holdFrames++ else holdFrames = max(0, holdFrames - 1)
                    ActionUpdate(p, holdFrames >= 2, if (holdFrames >= 2) "Berhasil!" else "Lirik ke kiri")
                } else {
                    val target = 0.048f
                    val irisProgress = (baseIris - m.irisOffsetX) / target
                    val bsProgress = max(m.lookLeftScore, m.lookRightScore) / 0.50f
                    val p = max(irisProgress, bsProgress * 0.85f).coerceIn(0f, 1f)
                    if (irisProgress >= 1f || bsProgress >= 1f) holdFrames++ else holdFrames = max(0, holdFrames - 1)
                    val done = holdFrames >= 2
                    ActionUpdate(p, done, if (done) "Berhasil!" else "Arahkan bola mata ke kiri")
                }
            }

            LivenessAction.NOD -> {
                minPitch = min(minPitch, m.pitchRatio)
                maxPitch = max(maxPitch, m.pitchRatio)
                val range = maxPitch - minPitch
                val target = 0.095f
                val p = (range / target).coerceIn(0f, 1f)
                val done = range >= target && abs(m.pitchRatio - basePitch) < 0.07f
                if (range >= target) holdFrames++
                val passed = done || holdFrames >= 3
                ActionUpdate(p, passed, if (passed) "Anggukan terdeteksi!" else "Anggukkan kepala naik-turun")
            }

            LivenessAction.RAISE_BROW -> {
                val delta = m.browUp - baseBrow
                val score = max(delta / 0.16f, m.browUp / 0.45f)
                val p = score.coerceIn(0f, 1f)
                if (score >= 1f) holdFrames++ else holdFrames = max(0, holdFrames - 1)
                val done = holdFrames >= 2
                ActionUpdate(p, done, if (done) "Berhasil!" else "Angkat kedua alis lebih tinggi")
            }

            LivenessAction.OPEN_MOUTH -> {
                val score = max(m.jawOpen / 0.35f, m.lipGapRatio / 0.08f)
                val p = score.coerceIn(0f, 1f)
                if (score >= 1f) holdFrames++ else holdFrames = max(0, holdFrames - 1)
                val done = holdFrames >= 2
                ActionUpdate(p, done, if (done) "Berhasil!" else "Buka mulut lebih lebar")
            }
        }
    }
}
