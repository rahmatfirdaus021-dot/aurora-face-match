package com.aurora.facematch

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class VideoClipRef(
    val id: String,
    val label: String,
    val kind: String, // "RGB" or "ACTION"
    val actionName: String = "",
    val actionIndex: Int = -1,
    val passed: Boolean = false,
    val detail: String = "",
    val filePath: String = ""
)

data class VerificationHistoryEntry(
    val id: Long,
    val timestampMs: Long,
    val overallPassed: Boolean,
    val sensitivityLabel: String,
    val lightLabel: String,
    val initialPct: Int,
    val initialCos: Float,
    val flashEnabled: Boolean,
    val flashMode: String = "",
    val flashOrder: String = "",
    val flashPassed: Boolean,
    val flashStepsPassed: Int,
    val flashTotalSteps: Int,
    val flashAvgScore: Float,
    val flashSummary: String,
    val flashDeltaLog: String,
    val actionsPassed: Int,
    val actionsTotal: Int,
    val actionsSummary: String,
    val recheckEnabled: Boolean,
    val recheckPassed: Boolean,
    val recheckPct: Int,
    val recheckCos: Float,
    val videoClips: List<VideoClipRef> = emptyList()
)

object VerificationHistoryStore {
    private const val PREFS_NAME = "aurora_verification_history"
    private const val KEY_ENTRIES = "entries_json"

    fun formatTimestamp(ms: Long): String {
        val fmt = SimpleDateFormat("dd MMM yyyy HH:mm", Locale.getDefault())
        return fmt.format(Date(ms))
    }

    fun load(context: Context): List<VerificationHistoryEntry> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_ENTRIES, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val clipsJson = o.optJSONArray("videoClips")
                    val clips = if (clipsJson != null) {
                        buildList {
                            for (j in 0 until clipsJson.length()) {
                                val co = clipsJson.optJSONObject(j) ?: continue
                                add(
                                    VideoClipRef(
                                        id = co.optString("id", ""),
                                        label = co.optString("label", ""),
                                        kind = co.optString("kind", ""),
                                        actionName = co.optString("actionName", ""),
                                        actionIndex = co.optInt("actionIndex", -1),
                                        passed = co.optBoolean("passed", false),
                                        detail = co.optString("detail", ""),
                                        filePath = co.optString("filePath", "")
                                    )
                                )
                            }
                        }
                    } else {
                        emptyList()
                    }
                    add(
                        VerificationHistoryEntry(
                            id = o.optLong("id", 0L),
                            timestampMs = o.optLong("timestampMs", 0L),
                            overallPassed = o.optBoolean("overallPassed", false),
                            sensitivityLabel = o.optString("sensitivityLabel", "-"),
                            lightLabel = o.optString("lightLabel", "-"),
                            initialPct = o.optInt("initialPct", 0),
                            initialCos = o.optDouble("initialCos", 0.0).toFloat(),
                            flashEnabled = o.optBoolean("flashEnabled", false),
                            flashMode = o.optString("flashMode", ""),
                            flashOrder = o.optString("flashOrder", ""),
                            flashPassed = o.optBoolean("flashPassed", false),
                            flashStepsPassed = o.optInt("flashStepsPassed", 0),
                            flashTotalSteps = o.optInt("flashTotalSteps", 0),
                            flashAvgScore = o.optDouble("flashAvgScore", 0.0).toFloat(),
                            flashSummary = o.optString("flashSummary", "-"),
                            flashDeltaLog = o.optString("flashDeltaLog", ""),
                            actionsPassed = o.optInt("actionsPassed", 0),
                            actionsTotal = o.optInt("actionsTotal", 0),
                            actionsSummary = o.optString("actionsSummary", ""),
                            recheckEnabled = o.optBoolean("recheckEnabled", false),
                            recheckPassed = o.optBoolean("recheckPassed", false),
                            recheckPct = o.optInt("recheckPct", -1),
                            recheckCos = o.optDouble("recheckCos", 0.0).toFloat(),
                            videoClips = clips
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun append(context: Context, entry: VerificationHistoryEntry): List<VerificationHistoryEntry> {
        val updated = listOf(entry) + load(context)
        save(context, updated)
        return updated
    }

    fun deleteById(context: Context, entryId: Long): List<VerificationHistoryEntry> {
        val updated = load(context).filterNot { it.id == entryId }
        save(context, updated)
        VideoClipStore.deleteSession(context, entryId)
        return updated
    }

    fun clear(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().remove(KEY_ENTRIES).apply()
        VideoClipStore.deleteAll(context)
    }

    private fun save(context: Context, entries: List<VerificationHistoryEntry>) {
        val arr = JSONArray()
        for (e in entries) {
            val clipsArr = JSONArray()
            for (c in e.videoClips) {
                clipsArr.put(
                    JSONObject().apply {
                        put("id", c.id)
                        put("label", c.label)
                        put("kind", c.kind)
                        put("actionName", c.actionName)
                        put("actionIndex", c.actionIndex)
                        put("passed", c.passed)
                        put("detail", c.detail)
                        put("filePath", c.filePath)
                    }
                )
            }
            arr.put(
                JSONObject().apply {
                    put("id", e.id)
                    put("timestampMs", e.timestampMs)
                    put("overallPassed", e.overallPassed)
                    put("sensitivityLabel", e.sensitivityLabel)
                    put("lightLabel", e.lightLabel)
                    put("initialPct", e.initialPct)
                    put("initialCos", e.initialCos.toDouble())
                    put("flashEnabled", e.flashEnabled)
                    put("flashMode", e.flashMode)
                    put("flashOrder", e.flashOrder)
                    put("flashPassed", e.flashPassed)
                    put("flashStepsPassed", e.flashStepsPassed)
                    put("flashTotalSteps", e.flashTotalSteps)
                    put("flashAvgScore", e.flashAvgScore.toDouble())
                    put("flashSummary", e.flashSummary)
                    put("flashDeltaLog", e.flashDeltaLog)
                    put("actionsPassed", e.actionsPassed)
                    put("actionsTotal", e.actionsTotal)
                    put("actionsSummary", e.actionsSummary)
                    put("recheckEnabled", e.recheckEnabled)
                    put("recheckPassed", e.recheckPassed)
                    put("recheckPct", e.recheckPct)
                    put("recheckCos", e.recheckCos.toDouble())
                    put("videoClips", clipsArr)
                }
            )
        }
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_ENTRIES, arr.toString()).apply()
    }

    private fun csvEscape(value: String): String {
        val escaped = value.replace("\"", "\"\"")
        return "\"$escaped\""
    }

    fun toCsv(entries: List<VerificationHistoryEntry>): String {
        val sb = StringBuilder()
        sb.appendLine(
            "timestamp,status,sensitivity,light_profile,initial_pct,initial_cos," +
                "flash_enabled,flash_mode,flash_order,flash_passed,flash_steps,flash_avg_score,flash_deltas," +
                "actions_passed,actions_total,actions_detail,recheck_enabled,recheck_passed,recheck_pct,recheck_cos"
        )
        for (e in entries) {
            val row = listOf(
                formatTimestamp(e.timestampMs),
                if (e.overallPassed) "PASS" else "FAIL",
                e.sensitivityLabel,
                e.lightLabel,
                e.initialPct.toString(),
                FaceMath.formatCosine(e.initialCos),
                e.flashEnabled.toString(),
                e.flashMode,
                e.flashOrder,
                e.flashPassed.toString(),
                "${e.flashStepsPassed}/${e.flashTotalSteps}",
                FaceMath.formatOneDecimal(e.flashAvgScore),
                e.flashDeltaLog,
                e.actionsPassed.toString(),
                e.actionsTotal.toString(),
                e.actionsSummary,
                e.recheckEnabled.toString(),
                e.recheckPassed.toString(),
                if (e.recheckPct >= 0) e.recheckPct.toString() else "",
                if (e.recheckPct >= 0) FaceMath.formatCosine(e.recheckCos) else ""
            )
            sb.appendLine(row.joinToString(",") { csvEscape(it) })
        }
        return sb.toString()
    }

    fun copyToClipboard(context: Context, label: String, text: String): Boolean {
        return runCatching {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                ?: return false
            cm.setPrimaryClip(ClipData.newPlainText(label, text))
            true
        }.getOrDefault(false)
    }
}
