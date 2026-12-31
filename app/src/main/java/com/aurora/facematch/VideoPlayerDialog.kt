package com.aurora.facematch

import android.net.Uri
import android.widget.VideoView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
internal fun PlayClipButton(
    onClick: () -> Unit,
    label: String = "▶ Putar",
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = AuroraPeachBg,
        border = BorderStroke(1.dp, AuroraOrange.copy(alpha = 0.55f)),
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
    ) {
        Text(
            text = label,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Bold,
            color = AuroraOrange,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp)
        )
    }
}

@Composable
internal fun VideoClipPlayerDialog(
    clips: List<VideoClipRef>,
    initialIndex: Int,
    sessionTimestampMs: Long,
    onDismiss: () -> Unit
) {
    if (clips.isEmpty()) return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var currentIndex by remember(clips, initialIndex) {
        mutableIntStateOf(initialIndex.coerceIn(0, clips.lastIndex))
    }
    val clip = clips[currentIndex]
    val fileMeta = remember(clip.filePath) {
        val f = File(clip.filePath)
        val exists = f.exists() && f.length() > 0L
        exists to if (exists) f.length() else 0L
    }
    val fileExists = fileMeta.first
    val fileSizeBytes = fileMeta.second

    var isPlaying by remember(clip.filePath) { mutableStateOf(true) }
    var durationMs by remember(clip.filePath) { mutableIntStateOf(0) }
    var positionMs by remember(clip.filePath) { mutableIntStateOf(0) }
    var videoWidth by remember(clip.filePath) { mutableIntStateOf(0) }
    var videoHeight by remember(clip.filePath) { mutableIntStateOf(0) }
    var isScrubbing by remember(clip.filePath) { mutableStateOf(false) }
    var scrubValue by remember(clip.filePath) { mutableFloatStateOf(0f) }
    var videoAspect by remember(clip.filePath) { mutableFloatStateOf(3f / 4f) }
    var videoViewRef by remember(clip.filePath) { mutableStateOf<VideoView?>(null) }
    var saveMessage by remember(clip.filePath) { mutableStateOf<String?>(null) }
    var saveIsError by remember(clip.filePath) { mutableStateOf(false) }
    var isSaving by remember(clip.filePath) { mutableStateOf(false) }

    LaunchedEffect(clip.filePath, isPlaying, isScrubbing, videoViewRef) {
        val vv = videoViewRef ?: return@LaunchedEffect
        while (fileExists) {
            runCatching {
                if (!isScrubbing) {
                    positionMs = vv.currentPosition.coerceAtLeast(0)
                    val d = vv.duration
                    if (d > 0) durationMs = d
                }
            }
            delay(120)
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = Color.White,
            shadowElevation = 8.dp,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = clip.label,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = Color(0xFF1F1F1F),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = clip.detail.ifBlank { if (clip.passed) "Lulus" else "Gagal" },
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (clip.passed) AuroraGreen else Color(0xFFD32F2F),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "• ${currentIndex + 1}/${clips.size}",
                                fontSize = 11.5.sp,
                                color = Color(0xFF777777)
                            )
                        }
                        if (fileExists && (videoWidth > 0 || fileSizeBytes > 0L)) {
                            val parts = buildList {
                                if (videoWidth > 0 && videoHeight > 0) add("${videoWidth}×${videoHeight}")
                                if (fileSizeBytes > 0L) add(formatFileSize(fileSizeBytes))
                            }
                            Text(
                                text = parts.joinToString(" • "),
                                fontSize = 11.sp,
                                color = Color(0xFF888888),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    Spacer(Modifier.width(8.dp))
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(Color(0xFFF2F2F5))
                            .clickable(onClick = onDismiss),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("✕", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Color(0xFF333333))
                    }
                }

                // Video area (kamera polos sesuai pilihan 1B)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(320.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xFF111114)),
                    contentAlignment = Alignment.Center
                ) {
                    if (fileExists) {
                        key(clip.filePath) {
                            AndroidView(
                                factory = { ctx ->
                                    VideoView(ctx).apply {
                                        setVideoURI(Uri.fromFile(File(clip.filePath)))
                                        setOnPreparedListener { mp ->
                                            mp.isLooping = true
                                            if (mp.videoWidth > 0 && mp.videoHeight > 0) {
                                                videoWidth = mp.videoWidth
                                                videoHeight = mp.videoHeight
                                                videoAspect = (mp.videoWidth.toFloat() / mp.videoHeight.toFloat())
                                                    .coerceIn(0.5f, 1.8f)
                                            }
                                            durationMs = mp.duration.coerceAtLeast(0)
                                            if (isPlaying) start()
                                        }
                                        setOnClickListener {
                                            if (this.isPlaying) {
                                                pause()
                                                isPlaying = false
                                            } else {
                                                start()
                                                isPlaying = true
                                            }
                                        }
                                        videoViewRef = this
                                    }
                                },
                                onRelease = { view ->
                                    runCatching { view.stopPlayback() }
                                },
                                modifier = Modifier
                                    .aspectRatio(videoAspect, matchHeightConstraintsFirst = true)
                            )
                        }
                    } else {
                        Text(
                            text = "File video tidak ditemukan di perangkat.",
                            fontSize = 12.5.sp,
                            color = Color(0xFFCCCCCC),
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(16.dp)
                        )
                    }
                }

                // Playback controls
                if (fileExists) {
                    val safeDuration = durationMs.coerceAtLeast(1)
                    val sliderVal = if (isScrubbing) {
                        scrubValue
                    } else {
                        (positionMs.toFloat() / safeDuration.toFloat()).coerceIn(0f, 1f)
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                val vv = videoViewRef ?: return@OutlinedButton
                                if (isPlaying) {
                                    runCatching { vv.pause() }
                                    isPlaying = false
                                } else {
                                    runCatching { vv.start() }
                                    isPlaying = true
                                }
                            },
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, Color(0xFFDCDCE2)),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            modifier = Modifier.height(36.dp)
                        ) {
                            Text(
                                text = if (isPlaying) "⏸ Jeda" else "▶ Putar",
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFF222222)
                            )
                        }

                        Slider(
                            value = sliderVal,
                            onValueChange = { v ->
                                isScrubbing = true
                                scrubValue = v
                            },
                            onValueChangeFinished = {
                                val target = (scrubValue * safeDuration).toInt()
                                runCatching { videoViewRef?.seekTo(target) }
                                positionMs = target
                                isScrubbing = false
                            },
                            colors = SliderDefaults.colors(
                                thumbColor = AuroraOrange,
                                activeTrackColor = AuroraOrange,
                                inactiveTrackColor = Color(0xFFE5E5EA)
                            ),
                            modifier = Modifier.weight(1f)
                        )

                        Text(
                            text = "${formatVideoSec(positionMs)} / ${formatVideoSec(durationMs)}",
                            fontSize = 11.sp,
                            color = Color(0xFF666666)
                        )
                    }
                }

                if (saveMessage != null) {
                    Text(
                        text = saveMessage!!,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = if (saveIsError) Color(0xFFD32F2F) else AuroraGreen,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                // Bottom navigation & Save to Gallery
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = { if (currentIndex > 0) currentIndex-- },
                        enabled = currentIndex > 0,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, Color(0xFFDCDCE2)),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(42.dp)
                    ) {
                        Text(
                            "‹ Sebelumnya",
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (currentIndex > 0) Color(0xFF222222) else Color(0xFFBBBBBB),
                            maxLines = 1
                        )
                    }

                    Button(
                        onClick = {
                            if (isSaving || !fileExists) return@Button
                            isSaving = true
                            saveMessage = null
                            val name = "aurora_${sessionTimestampMs}_${clip.id}"
                            scope.launch {
                                val res = withContext(Dispatchers.IO) {
                                    VideoClipStore.saveToGallery(context, clip.filePath, name)
                                }
                                isSaving = false
                                res.onSuccess { loc ->
                                    saveIsError = false
                                    saveMessage = "✓ Tersimpan: $loc"
                                }.onFailure { err ->
                                    saveIsError = true
                                    saveMessage = "Gagal menyimpan: ${err.message}"
                                }
                            }
                        },
                        enabled = fileExists && !isSaving,
                        colors = ButtonDefaults.buttonColors(containerColor = AuroraOrange),
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                        modifier = Modifier.height(42.dp)
                    ) {
                        Text(
                            text = if (isSaving) "..." else "Simpan",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White,
                            maxLines = 1
                        )
                    }

                    OutlinedButton(
                        onClick = { if (currentIndex < clips.lastIndex) currentIndex++ },
                        enabled = currentIndex < clips.lastIndex,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, Color(0xFFDCDCE2)),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(42.dp)
                    ) {
                        Text(
                            "Berikutnya ›",
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (currentIndex < clips.lastIndex) Color(0xFF222222) else Color(0xFFBBBBBB),
                            maxLines = 1
                        )
                    }
                }
            }
        }
    }
}

private fun formatVideoSec(ms: Int): String {
    val totalSec = (ms.coerceAtLeast(0) + 500) / 1000
    val m = totalSec / 60
    val s = totalSec % 60
    return "$m:${s.toString().padStart(2, '0')}"
}

private fun formatFileSize(bytes: Long): String {
    return when {
        bytes >= 1_048_576L -> {
            val mb = bytes.toDouble() / 1_048_576.0
            String.format("%.1f MB", mb).replace('.', ',')
        }
        bytes >= 1024L -> "${bytes / 1024L} KB"
        else -> "$bytes B"
    }
}
