package com.example.vs_sc.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal enum class Mark {
    Bluetooth, Clock, Back, Chevron, More, Settings, Stop, Refresh,
    Chart, Info, Layers, Code, File, Copy, Thermometer, Drop, Battery, Run, Pulse, Gauge, Cloud,
    Tag, Person, Heart, Lungs, Bed,
}

@Composable
internal fun Glyph(
    mark: Mark,
    tint: Color = LocalContentColor.current,
    size: Dp = 24.dp,
    description: String? = null,
) {
    val semantics = if (description == null) Modifier else Modifier.semantics { contentDescription = description }
    Canvas(Modifier.size(size).then(semantics)) {
        val unit = this.size.width / 24f
        scale(unit, unit, pivot = Offset.Zero) {
            val stroke = Stroke(1.8f, cap = StrokeCap.Round, join = StrokeJoin.Round)
            fun path(vararg point: Float) {
                val shape = Path().apply {
                    moveTo(point[0], point[1])
                    for (i in 2 until point.size step 2) lineTo(point[i], point[i + 1])
                }
                drawPath(shape, tint, style = stroke)
            }
            fun circle(x: Float, y: Float, radius: Float, solid: Boolean = false) {
                if (solid) drawCircle(tint, radius, Offset(x, y))
                else drawCircle(tint, radius, Offset(x, y), style = stroke)
            }
            fun rect(x: Float, y: Float, width: Float, height: Float, solid: Boolean = false) {
                if (solid) drawRect(tint, Offset(x, y), Size(width, height))
                else drawRoundRect(tint, Offset(x, y), Size(width, height), CornerRadius(1.6f), style = stroke)
            }
            when (mark) {
                Mark.Bed -> {
                    path(3f, 19f, 3f, 6f, 3f, 15f, 21f, 15f, 21f, 19f)
                    path(3f, 11f, 18f, 11f, 21f, 13f, 21f, 15f)
                    rect(5f, 7.5f, 5f, 3.5f)
                }
                Mark.Bluetooth -> path(6f, 6f, 17f, 16f, 11f, 21f, 11f, 3f, 17f, 8f, 6f, 18f)
                Mark.Clock -> { circle(12f, 12f, 9f); path(12f, 6f, 12f, 12f, 16f, 14f) }
                Mark.Back -> { path(12f, 5f, 5f, 12f, 12f, 19f); path(5f, 12f, 20f, 12f) }
                Mark.Chevron -> path(9f, 5f, 16f, 12f, 9f, 19f)
                Mark.More -> for (y in listOf(5f, 12f, 19f)) circle(12f, y, 1.5f, true)
                Mark.Settings -> {
                    circle(12f, 12f, 6.6f); circle(12f, 12f, 2.6f)
                    path(12f, 2f, 12f, 5f); path(12f, 19f, 12f, 22f)
                    path(2f, 12f, 5f, 12f); path(19f, 12f, 22f, 12f)
                    path(5f, 5f, 7f, 7f); path(17f, 17f, 19f, 19f)
                    path(5f, 19f, 7f, 17f); path(17f, 7f, 19f, 5f)
                }
                Mark.Stop -> rect(7f, 7f, 10f, 10f, true)
                Mark.Refresh -> {
                    drawArc(tint, 207f, 150f, false, Offset(4f, 4f), Size(16f, 16f), style = stroke)
                    drawArc(tint, 27f, 150f, false, Offset(4f, 4f), Size(16f, 16f), style = stroke)
                    path(20f, 4f, 20f, 11f, 14f, 11f); path(4f, 20f, 4f, 13f, 10f, 13f)
                }
                Mark.Chart -> {
                    rect(3f, 13f, 3f, 8f, true); rect(8f, 9f, 3f, 12f, true)
                    rect(13f, 4f, 3f, 17f, true); rect(18f, 7f, 3f, 14f, true)
                }
                Mark.Info -> { circle(12f, 12f, 9f); circle(12f, 8f, 1f, true); path(12f, 11f, 12f, 17f) }
                Mark.Layers -> {
                    path(3f, 8f, 12f, 3f, 21f, 8f, 12f, 13f, 3f, 8f)
                    path(3f, 12f, 12f, 17f, 21f, 12f); path(3f, 16f, 12f, 21f, 21f, 16f)
                }
                Mark.Code -> { path(7f, 7f, 2f, 12f, 7f, 17f); path(17f, 7f, 22f, 12f, 17f, 17f); path(14f, 4f, 10f, 20f) }
                Mark.File -> { rect(5f, 3f, 14f, 18f); path(8f, 8f, 16f, 8f); path(8f, 12f, 16f, 12f); path(8f, 16f, 14f, 16f) }
                Mark.Copy -> { rect(8f, 7f, 12f, 14f); path(15f, 3f, 4f, 3f, 4f, 17f) }
                Mark.Thermometer -> {
                    path(9f, 14f, 9f, 5f, 10f, 3f, 14f, 3f, 15f, 5f, 15f, 14f)
                    drawArc(tint, -43f, 266f, false, Offset(7.5f, 12.8f), Size(9f, 9f), style = stroke)
                    path(12f, 8f, 12f, 17f); circle(12f, 17f, 2f, true); path(18f, 6f, 20f, 6f); path(18f, 10f, 20f, 10f)
                }
                Mark.Drop -> {
                    val drop = Path().apply {
                        moveTo(12f, 2f)
                        cubicTo(8f, 8f, 4f, 11f, 4f, 15f)
                        cubicTo(4f, 24f, 20f, 24f, 20f, 15f)
                        cubicTo(20f, 11f, 16f, 8f, 12f, 2f)
                    }
                    drawPath(drop, tint, style = stroke)
                }
                Mark.Battery -> { rect(6f, 5f, 12f, 16f); rect(9f, 2f, 6f, 3f); rect(9f, 11f, 6f, 7f, true) }
                Mark.Run -> {
                    circle(16f, 4f, 2.2f, true); path(7f, 9f, 10f, 6f, 14f, 8f, 18f, 11f, 21f, 8f)
                    path(14f, 8f, 10f, 14f, 15f, 16f, 13f, 21f); path(10f, 14f, 6f, 17f, 2f, 16f)
                }
                Mark.Pulse -> path(2f, 12f, 6f, 12f, 8f, 7f, 11f, 18f, 14f, 4f, 17f, 15f, 19f, 12f, 22f, 12f)
                Mark.Gauge -> { circle(12f, 12f, 9f); path(12f, 12f, 16f, 8f); circle(12f, 12f, 1.7f, true) }
                Mark.Tag -> {
                    path(3f, 12f, 12f, 3f, 21f, 3f, 21f, 12f, 12f, 21f, 3f, 12f)
                    circle(16.5f, 7.5f, 1.3f, true)
                }
                Mark.Person -> {
                    circle(12f, 7f, 4f)
                    drawArc(tint, 180f, 180f, false, Offset(5f, 13f), Size(14f, 13f), style = stroke)
                    path(5f, 19.5f, 5f, 21f, 19f, 21f, 19f, 19.5f)
                }
                Mark.Heart -> {
                    val heart = Path().apply {
                        moveTo(12f, 21f)
                        cubicTo(9f, 18f, 2f, 13f, 2f, 8.5f)
                        cubicTo(2f, 3f, 9f, 1f, 12f, 6f)
                        cubicTo(15f, 1f, 22f, 3f, 22f, 8.5f)
                        cubicTo(22f, 13f, 15f, 18f, 12f, 21f)
                    }
                    drawPath(heart, tint, style = stroke)
                }
                Mark.Lungs -> {
                    path(12f, 3f, 12f, 10f, 8f, 14f)
                    path(12f, 10f, 16f, 14f)
                    val lung = Path().apply {
                        moveTo(9f, 9f)
                        cubicTo(6f, 6f, 2f, 14f, 2f, 19f)
                        cubicTo(2f, 22f, 9f, 21f, 9f, 18f)
                        lineTo(9f, 15f)
                    }
                    drawPath(lung, tint, style = stroke)
                    scale(-1f, 1f, pivot = Offset(12f, 12f)) { drawPath(lung, tint, style = stroke) }
                }
                Mark.Cloud -> {
                    val cloud = Path().apply {
                        moveTo(8f, 19f)
                        lineTo(7f, 19f)
                        cubicTo(1f, 19f, 1f, 11f, 6f, 11f)
                        cubicTo(6f, 3f, 17f, 3f, 18f, 11f)
                        cubicTo(23f, 11f, 23f, 19f, 17f, 19f)
                        lineTo(16f, 19f)
                    }
                    drawPath(cloud, tint, style = stroke)
                    path(8f, 14f, 12f, 10f, 16f, 14f)
                    path(12f, 10f, 12f, 21f)
                }
            }
        }
    }
}

