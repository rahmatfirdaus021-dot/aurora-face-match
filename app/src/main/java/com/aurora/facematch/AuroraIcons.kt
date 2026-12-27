package com.aurora.facematch

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke

internal val AuroraOrange = Color(0xFFEE4D2D)
internal val AuroraPeachBg = Color(0xFFFFF1ED)
internal val AuroraGreen = Color(0xFF1DB954)
internal val AuroraGreenBg = Color(0xFFEAF9EF)

@Composable
fun ReferenceFaceAvatar(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val pad = w * 0.08f
        val cornerLen = w * 0.16f
        val stroke = Stroke(width = w * 0.042f, cap = StrokeCap.Round, join = StrokeJoin.Round)

        // Sudut bingkai scan merah-oranye
        val corners = listOf(
            // kiri atas
            Triple(Offset(pad, pad + cornerLen), Offset(pad, pad), Offset(pad + cornerLen, pad)),
            // kanan atas
            Triple(Offset(w - pad - cornerLen, pad), Offset(w - pad, pad), Offset(w - pad, pad + cornerLen)),
            // kiri bawah
            Triple(Offset(pad, h - pad - cornerLen), Offset(pad, h - pad), Offset(pad + cornerLen, h - pad)),
            // kanan bawah
            Triple(Offset(w - pad - cornerLen, h - pad), Offset(w - pad, h - pad), Offset(w - pad, h - pad - cornerLen))
        )
        for ((a, b, c) in corners) {
            val p = Path().apply {
                moveTo(a.x, a.y)
                lineTo(b.x, b.y)
                lineTo(c.x, c.y)
            }
            drawPath(p, AuroraOrange, style = stroke)
        }

        drawCuteFace(
            cx = w * 0.50f,
            cy = h * 0.54f,
            radius = w * 0.28f,
            action = null
        )
    }
}

@Composable
fun FaceActionIcon(
    action: LivenessAction,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val radius = w * 0.27f
        val cx = when (action) {
            LivenessAction.TURN_RIGHT, LivenessAction.LOOK_RIGHT -> w * 0.44f
            LivenessAction.TURN_LEFT, LivenessAction.LOOK_LEFT -> w * 0.56f
            LivenessAction.NOD -> w * 0.44f
            else -> w * 0.50f
        }
        val cy = h * 0.54f

        drawCircle(
            color = Color(0xFFF6F6F7),
            radius = w * 0.46f,
            center = Offset(w * 0.5f, h * 0.5f)
        )

        drawCuteFace(cx = cx, cy = cy, radius = radius, action = action)

        // Panah instruksi oranye
        when (action) {
            LivenessAction.TURN_RIGHT, LivenessAction.LOOK_RIGHT -> {
                drawArrowRight(
                    tail = Offset(cx + radius * 0.72f, cy + radius * 0.02f),
                    head = Offset(w * 0.89f, cy + radius * 0.02f),
                    thickness = w * 0.075f
                )
            }

            LivenessAction.TURN_LEFT, LivenessAction.LOOK_LEFT -> {
                drawArrowLeft(
                    tail = Offset(cx - radius * 0.72f, cy + radius * 0.02f),
                    head = Offset(w * 0.11f, cy + radius * 0.02f),
                    thickness = w * 0.075f
                )
            }

            LivenessAction.NOD -> {
                val ax = w * 0.82f
                drawArrowUp(
                    tail = Offset(ax, cy - radius * 0.22f),
                    head = Offset(ax, h * 0.14f),
                    thickness = w * 0.068f
                )
                drawArrowDown(
                    tail = Offset(ax, cy + radius * 0.22f),
                    head = Offset(ax, h * 0.86f),
                    thickness = w * 0.068f
                )
            }

            LivenessAction.RAISE_BROW -> {
                drawArrowUp(
                    tail = Offset(cx - radius * 0.42f, cy - radius * 0.56f),
                    head = Offset(cx - radius * 0.42f, cy - radius * 1.18f),
                    thickness = w * 0.055f
                )
                drawArrowUp(
                    tail = Offset(cx + radius * 0.42f, cy - radius * 0.56f),
                    head = Offset(cx + radius * 0.42f, cy - radius * 1.18f),
                    thickness = w * 0.055f
                )
            }

            else -> Unit
        }
    }
}

private fun DrawScope.drawCuteFace(
    cx: Float,
    cy: Float,
    radius: Float,
    action: LivenessAction?
) {
    val skin = Color(0xFFFFCFA8)
    val hair = Color(0xFF6B4226)
    val eyeColor = Color(0xFF2B211B)
    val cheek = Color(0xFFF6A58A)
    val mouthColor = Color(0xFF8C2D19)

    val shiftX = when (action) {
        LivenessAction.TURN_RIGHT -> radius * 0.24f
        LivenessAction.TURN_LEFT -> -radius * 0.24f
        else -> 0f
    }
    val pupilShiftX = when (action) {
        LivenessAction.LOOK_RIGHT -> radius * 0.13f
        LivenessAction.LOOK_LEFT -> -radius * 0.13f
        else -> 0f
    }

    // Telinga
    drawCircle(color = skin, radius = radius * 0.24f, center = Offset(cx - radius * 0.96f, cy + radius * 0.06f))
    drawCircle(color = skin, radius = radius * 0.24f, center = Offset(cx + radius * 0.96f, cy + radius * 0.06f))

    // Rambut belakang / atas
    drawOval(
        color = hair,
        topLeft = Offset(cx - radius * 0.98f, cy - radius * 1.14f),
        size = Size(radius * 1.96f, radius * 1.15f)
    )

    // Wajah utama
    drawOval(
        color = skin,
        topLeft = Offset(cx - radius, cy - radius * 0.88f),
        size = Size(radius * 2f, radius * 1.92f)
    )

    // Poni rambut melengkung
    val bangs = Path().apply {
        moveTo(cx - radius * 0.96f, cy - radius * 0.16f)
        cubicTo(
            cx - radius * 0.72f, cy - radius * 0.88f,
            cx + radius * 0.72f, cy - radius * 0.88f,
            cx + radius * 0.96f, cy - radius * 0.16f
        )
        lineTo(cx + radius * 0.96f, cy - radius * 0.65f)
        cubicTo(
            cx + radius * 0.45f, cy - radius * 1.18f,
            cx - radius * 0.45f, cy - radius * 1.18f,
            cx - radius * 0.96f, cy - radius * 0.65f
        )
        close()
    }
    drawPath(bangs, hair)

    // Pipi merona
    drawCircle(
        color = cheek.copy(alpha = 0.55f),
        radius = radius * 0.16f,
        center = Offset(cx + shiftX - radius * 0.56f, cy + radius * 0.24f)
    )
    drawCircle(
        color = cheek.copy(alpha = 0.55f),
        radius = radius * 0.16f,
        center = Offset(cx + shiftX + radius * 0.56f, cy + radius * 0.24f)
    )

    val eyeY = cy - radius * 0.04f
    val eyeOffsetX = radius * 0.36f
    val strokeThin = Stroke(width = radius * 0.12f, cap = StrokeCap.Round, join = StrokeJoin.Round)

    // Alis untuk aksi angkat alis
    if (action == LivenessAction.RAISE_BROW) {
        val browL = Path().apply {
            moveTo(cx + shiftX - eyeOffsetX - radius * 0.18f, eyeY - radius * 0.32f)
            quadraticTo(
                cx + shiftX - eyeOffsetX, eyeY - radius * 0.54f,
                cx + shiftX - eyeOffsetX + radius * 0.18f, eyeY - radius * 0.34f
            )
        }
        val browR = Path().apply {
            moveTo(cx + shiftX + eyeOffsetX - radius * 0.18f, eyeY - radius * 0.34f)
            quadraticTo(
                cx + shiftX + eyeOffsetX, eyeY - radius * 0.54f,
                cx + shiftX + eyeOffsetX + radius * 0.18f, eyeY - radius * 0.32f
            )
        }
        drawPath(browL, hair, style = strokeThin)
        drawPath(browR, hair, style = strokeThin)
    }

    // Mata
    if (action == LivenessAction.BLINK) {
        val leftClosed = Path().apply {
            moveTo(cx - eyeOffsetX - radius * 0.19f, eyeY + radius * 0.02f)
            quadraticTo(
                cx - eyeOffsetX, eyeY - radius * 0.22f,
                cx - eyeOffsetX + radius * 0.19f, eyeY + radius * 0.02f
            )
        }
        val rightClosed = Path().apply {
            moveTo(cx + eyeOffsetX - radius * 0.19f, eyeY + radius * 0.02f)
            quadraticTo(
                cx + eyeOffsetX, eyeY - radius * 0.22f,
                cx + eyeOffsetX + radius * 0.19f, eyeY + radius * 0.02f
            )
        }
        drawPath(leftClosed, eyeColor, style = strokeThin)
        drawPath(rightClosed, eyeColor, style = strokeThin)
    } else if (action == LivenessAction.LOOK_LEFT || action == LivenessAction.LOOK_RIGHT) {
        // Sklera putih + pupil bergeser
        drawCircle(Color.White, radius * 0.19f, Offset(cx - eyeOffsetX, eyeY))
        drawCircle(Color.White, radius * 0.19f, Offset(cx + eyeOffsetX, eyeY))
        drawCircle(eyeColor, radius * 0.10f, Offset(cx - eyeOffsetX + pupilShiftX, eyeY))
        drawCircle(eyeColor, radius * 0.10f, Offset(cx + eyeOffsetX + pupilShiftX, eyeY))
    } else {
        drawCircle(eyeColor, radius * 0.11f, Offset(cx + shiftX - eyeOffsetX, eyeY))
        drawCircle(eyeColor, radius * 0.11f, Offset(cx + shiftX + eyeOffsetX, eyeY))
    }

    // Mulut
    val mouthY = cy + radius * 0.42f
    if (action == LivenessAction.OPEN_MOUTH) {
        drawOval(
            color = mouthColor,
            topLeft = Offset(cx + shiftX - radius * 0.22f, mouthY - radius * 0.14f),
            size = Size(radius * 0.44f, radius * 0.46f)
        )
        drawOval(
            color = Color(0xFFE57373),
            topLeft = Offset(cx + shiftX - radius * 0.14f, mouthY + radius * 0.12f),
            size = Size(radius * 0.28f, radius * 0.16f)
        )
    } else {
        val smile = Path().apply {
            moveTo(cx + shiftX - radius * 0.22f, mouthY)
            quadraticTo(
                cx + shiftX, mouthY + radius * 0.22f,
                cx + shiftX + radius * 0.22f, mouthY
            )
        }
        drawPath(smile, mouthColor, style = Stroke(width = radius * 0.10f, cap = StrokeCap.Round))
    }
}

private fun DrawScope.drawArrowRight(tail: Offset, head: Offset, thickness: Float) {
    val lineEnd = Offset(head.x - thickness * 1.15f, head.y)
    drawLine(AuroraOrange, tail, lineEnd, strokeWidth = thickness * 0.62f, cap = StrokeCap.Round)
    val tri = Path().apply {
        moveTo(head.x, head.y)
        lineTo(head.x - thickness * 1.45f, head.y - thickness * 1.05f)
        lineTo(head.x - thickness * 1.45f, head.y + thickness * 1.05f)
        close()
    }
    drawPath(tri, AuroraOrange)
}

private fun DrawScope.drawArrowLeft(tail: Offset, head: Offset, thickness: Float) {
    val lineEnd = Offset(head.x + thickness * 1.15f, head.y)
    drawLine(AuroraOrange, tail, lineEnd, strokeWidth = thickness * 0.62f, cap = StrokeCap.Round)
    val tri = Path().apply {
        moveTo(head.x, head.y)
        lineTo(head.x + thickness * 1.45f, head.y - thickness * 1.05f)
        lineTo(head.x + thickness * 1.45f, head.y + thickness * 1.05f)
        close()
    }
    drawPath(tri, AuroraOrange)
}

private fun DrawScope.drawArrowUp(tail: Offset, head: Offset, thickness: Float) {
    val lineEnd = Offset(head.x, head.y + thickness * 1.15f)
    drawLine(AuroraOrange, tail, lineEnd, strokeWidth = thickness * 0.62f, cap = StrokeCap.Round)
    val tri = Path().apply {
        moveTo(head.x, head.y)
        lineTo(head.x - thickness * 1.05f, head.y + thickness * 1.45f)
        lineTo(head.x + thickness * 1.05f, head.y + thickness * 1.45f)
        close()
    }
    drawPath(tri, AuroraOrange)
}

private fun DrawScope.drawArrowDown(tail: Offset, head: Offset, thickness: Float) {
    val lineEnd = Offset(head.x, head.y - thickness * 1.15f)
    drawLine(AuroraOrange, tail, lineEnd, strokeWidth = thickness * 0.62f, cap = StrokeCap.Round)
    val tri = Path().apply {
        moveTo(head.x, head.y)
        lineTo(head.x - thickness * 1.05f, head.y - thickness * 1.45f)
        lineTo(head.x + thickness * 1.05f, head.y - thickness * 1.45f)
        close()
    }
    drawPath(tri, AuroraOrange)
}

@Composable
fun GalleryLineIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val s = Stroke(width = w * 0.095f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        drawRoundRect(
            color = color,
            topLeft = Offset(w * 0.08f, h * 0.14f),
            size = Size(w * 0.84f, h * 0.72f),
            cornerRadius = CornerRadius(w * 0.14f, w * 0.14f),
            style = s
        )
        drawCircle(color = color, radius = w * 0.09f, center = Offset(w * 0.32f, h * 0.38f))
        val mtn = Path().apply {
            moveTo(w * 0.16f, h * 0.76f)
            lineTo(w * 0.44f, h * 0.50f)
            lineTo(w * 0.62f, h * 0.66f)
            lineTo(w * 0.74f, h * 0.54f)
            lineTo(w * 0.86f, h * 0.76f)
        }
        drawPath(mtn, color, style = s)
    }
}

@Composable
fun CameraLineIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val s = Stroke(width = w * 0.095f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val body = Path().apply {
            moveTo(w * 0.12f, h * 0.32f)
            lineTo(w * 0.30f, h * 0.32f)
            lineTo(w * 0.37f, h * 0.19f)
            lineTo(w * 0.63f, h * 0.19f)
            lineTo(w * 0.70f, h * 0.32f)
            lineTo(w * 0.88f, h * 0.32f)
            lineTo(w * 0.88f, h * 0.82f)
            lineTo(w * 0.12f, h * 0.82f)
            close()
        }
        drawPath(body, color, style = s)
        drawCircle(color = color, radius = w * 0.16f, center = Offset(w * 0.5f, h * 0.56f), style = s)
    }
}

@Composable
fun RainbowDotIcon(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val brush = Brush.sweepGradient(
            listOf(
                Color(0xFFFF1414),
                Color(0xFFC6EA3C),
                Color(0xFF16D938),
                Color(0xFF1C3DFF),
                Color(0xFFFF1414)
            )
        )
        drawCircle(brush = brush)
    }
}
