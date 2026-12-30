package com.aurora.facematch

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class LightProfile(
    val id: String,
    val label: String,
    val chromaThresh: Float
)

data class RgbSample(
    val r: Float,
    val g: Float,
    val b: Float,
    val y: Float
)

enum class Sensitivity(
    val label: String,
    val minCosine: Float,
    val minPercent: Int
) {
    KETAT("Ketat", 0.70f, 80),
    SEDANG("Sedang", 0.60f, 70),
    LONGGAR("Longgar", 0.50f, 54);

    val ruleLabel: String
        get() = "Min. $minPercent% (cos ≥ ${FaceMath.formatCosine(minCosine)})"
}

enum class ChallengeMode(val label: String) {
    RANDOM("Tes Acak"),
    CUSTOM("Pilih Aksi")
}

enum class FlashMode(val label: String) {
    RANDOM("Acak"),
    AUTO("Otomatis")
}

enum class LivenessAction(
    val title: String,
    val instruction: String
) {
    TURN_RIGHT("Putar Kanan", "Putar kepala perlahan ke kanan"),
    TURN_LEFT("Putar Kiri", "Putar kepala perlahan ke kiri"),
    BLINK("Kedip", "Kedipkan kedua mata dengan jelas"),
    LOOK_LEFT("Lirik Kiri", "Lirikkan kedua mata ke arah kiri"),
    LOOK_RIGHT("Lirik Kanan", "Lirikkan kedua mata ke arah kanan"),
    NOD("Angguk", "Anggukkan kepala naik-turun"),
    RAISE_BROW("Angkat Alis", "Angkat kedua alis ke atas"),
    OPEN_MOUTH("Buka Mulut", "Buka mulut lebar selama sesaat")
}

data class FlashStepRecord(
    val label: String,
    val dr: Int,
    val dg: Int,
    val db: Int,
    val expectedChannel: String = "",
    val chromaScore: Float = 0f,
    val threshold: Float = 0f,
    val passed: Boolean = false,
    val note: String = ""
)

data class FlashAntiSpoofVerdict(
    val passed: Boolean,
    val passedSteps: Int,
    val totalSteps: Int,
    val avgScore: Float,
    val lightProfile: LightProfile,
    val summary: String
)

data class ActionStepRecord(
    val action: LivenessAction,
    val passed: Boolean,
    val durationMs: Long
)

object FaceMath {
    fun formatCosine(value: Float): String {
        if (value.isNaN() || value.isInfinite()) return "0.00"
        val scaled = kotlin.math.round(value * 100f).toInt()
        val sign = if (scaled < 0) "-" else ""
        val absVal = kotlin.math.abs(scaled)
        val whole = absVal / 100
        val frac = (absVal % 100).toString().padStart(2, '0')
        return sign + whole + "." + frac
    }

    fun formatOneDecimal(value: Float): String {
        if (value.isNaN() || value.isInfinite()) return "0.0"
        val scaled = kotlin.math.round(value * 10f).toInt()
        val sign = if (scaled < 0) "-" else ""
        val absVal = kotlin.math.abs(scaled)
        return sign + (absVal / 10) + "." + (absVal % 10)
    }

    fun getLightProfile(y: Float): LightProfile = when {
        y < 85f -> LightProfile("night", "Malam / Redup", 5.5f)
        y > 160f -> LightProfile("day", "Siang / Terang", 1.8f)
        else -> LightProfile("indoor", "Indoor / Normal", 3.5f)
    }

    fun evaluateFlashStep(
        label: String,
        dr: Int,
        dg: Int,
        db: Int,
        profile: LightProfile,
        dy: Float = 0.299f * dr + 0.587f * dg + 0.114f * db
    ): FlashStepRecord {
        val isWhite = label.equals("putih", ignoreCase = true)
        val (channel, score) = when (label.lowercase()) {
            "merah" -> "R" to (dr - 0.5f * (dg + db))
            "kuning" -> "R+G" to (0.5f * (dr + dg) - db)
            "hijau" -> "G" to (dg - 0.5f * (dr + db))
            "biru" -> "B" to (db - 0.5f * (dr + dg))
            "putih" -> "Y" to dy
            else -> "?" to 0f
        }
        val passed = score >= profile.chromaThresh
        val note = when {
            isWhite && passed -> "Kecerahan naik"
            isWhite && score > 0f -> "Kecerahan lemah"
            passed -> "Respons sesuai"
            score > 0f -> "Pantulan lemah"
            else -> "Tidak sesuai"
        }
        return FlashStepRecord(
            label = label,
            dr = dr,
            dg = dg,
            db = db,
            expectedChannel = channel,
            chromaScore = score,
            threshold = profile.chromaThresh,
            passed = passed,
            note = note
        )
    }

    fun evaluateFlashVerdict(
        records: List<FlashStepRecord>,
        profile: LightProfile,
        expectedTotal: Int = 5
    ): FlashAntiSpoofVerdict {
        val passedSteps = records.count { it.passed }
        val avgScore = if (records.isNotEmpty()) {
            records.map { it.chromaScore }.average().toFloat()
        } else {
            0f
        }
        val requiredPasses = (expectedTotal - 1).coerceAtLeast(1)
        val passed = records.size == expectedTotal && passedSteps >= requiredPasses
        val summary = when {
            records.size < expectedTotal -> "Pemindaian Flash terhenti (${records.size}/$expectedTotal warna)"
            passed -> "Lulus anti-spoof ($passedSteps/$expectedTotal warna, skor ${formatOneDecimal(avgScore)})"
            else -> "Pantulan kurang valid ($passedSteps/$expectedTotal warna, ambang ${formatOneDecimal(profile.chromaThresh)})"
        }
        return FlashAntiSpoofVerdict(
            passed = passed,
            passedSteps = passedSteps,
            totalSteps = expectedTotal,
            avgScore = avgScore,
            lightProfile = profile,
            summary = summary
        )
    }

    fun l2Normalize(vec: FloatArray): FloatArray {
        var sumSq = 0.0
        for (v in vec) sumSq += v * v
        val norm = sqrt(sumSq).coerceAtLeast(1e-12)
        return FloatArray(vec.size) { i -> (vec[i] / norm).toFloat() }
    }

    fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        require(a.size == b.size) { "Ukuran vektor tidak sama" }
        var dot = 0.0
        var normA = 0.0
        var normB = 0.0
        for (i in a.indices) {
            dot += a[i] * b[i]
            normA += a[i] * a[i]
            normB += b[i] * b[i]
        }
        val denom = (sqrt(normA) * sqrt(normB)).coerceAtLeast(1e-12)
        return (dot / denom).toFloat()
    }

    fun cosineToPercent(sim: Float): Int {
        // Pemetaan intuitif MobileFaceNet: sim 0.35 -> 30%, 0.60 -> 70%, 0.85 -> 95%
        val pct = when {
            sim >= 0.85f -> 95f + ((sim - 0.85f) / 0.15f) * 4f
            sim >= 0.60f -> 70f + ((sim - 0.60f) / 0.25f) * 25f
            sim >= 0.35f -> 30f + ((sim - 0.35f) / 0.25f) * 40f
            else -> max(0f, (sim / 0.35f) * 30f)
        }
        return pct.toInt().coerceIn(0, 99)
    }

    fun sampleSkinRoi(
        bitmap: Bitmap,
        foreheadX: Float,
        foreheadY: Float,
        leftCheekX: Float,
        leftCheekY: Float,
        rightCheekX: Float,
        rightCheekY: Float,
        boxFrac: Float
    ): RgbSample {
        val w = bitmap.width
        val h = bitmap.height
        val sizePx = max(6, (min(w, h) * boxFrac).toInt())
        val half = sizePx / 2

        val points = listOf(
            foreheadX to foreheadY,
            leftCheekX to leftCheekY,
            rightCheekX to rightCheekY
        )

        var rSum = 0.0
        var gSum = 0.0
        var bSum = 0.0
        var count = 0

        for ((nx, ny) in points) {
            val startX = (nx * w - half).toInt().coerceIn(0, max(0, w - 1))
            val startY = (ny * h - half).toInt().coerceIn(0, max(0, h - 1))
            val endX = (startX + sizePx).coerceIn(startX + 1, w)
            val endY = (startY + sizePx).coerceIn(startY + 1, h)

            var y = startY
            while (y < endY) {
                var x = startX
                while (x < endX) {
                    val p = bitmap.getPixel(x, y)
                    rSum += Color.red(p)
                    gSum += Color.green(p)
                    bSum += Color.blue(p)
                    count++
                    x += 2
                }
                y += 2
            }
        }

        if (count == 0) return RgbSample(0f, 0f, 0f, 0f)
        val r = (rSum / count).toFloat()
        val g = (gSum / count).toFloat()
        val b = (bSum / count).toFloat()
        val yLum = 0.299f * r + 0.587f * g + 0.114f * b
        return RgbSample(r, g, b, yLum)
    }
}
