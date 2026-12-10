package com.example.vs_sc.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.vs_sc.data.protocol.FieldStatus
import com.example.vs_sc.data.protocol.FieldTrace
import com.example.vs_sc.data.protocol.Sm02Decoder
import com.example.vs_sc.domain.TargetSession

private val blue = Color(0xFF006BC7)
private val green = Color(0xFF08783F)
private val purple = Color(0xFF6547CB)
private val rose = Color(0xFFC33766)
private val amber = Color(0xFF845008)
private val blueTile = Color(0xFFE8F2FF)
private val greenTile = Color(0xFFE8F6EF)
private val purpleTile = Color(0xFFF0EDFC)
private val roseTile = Color(0xFFFAEDF3)
private const val NO_READING = "暂无有效数据"

@Composable
internal fun Sm02LiveDashboard(target: TargetSession, scanning: Boolean) {
    val latest = target.live
    val current = target.liveTelemetry?.takeIf { scanning && it.id == latest?.id }
    val fields = remember(current) { current?.result?.fields.orEmpty().associateBy { it.name } }
    val quality = fields["BCG 信号质量"]
    val threshold = Sm02Decoder.DEFAULT_QUALITY_THRESHOLD
    val lowQuality = quality?.value?.toIntOrNull()?.let { it < threshold } == true
    val mode = fields["工作模式"]?.value
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(Modifier.fillMaxSize().background(Color(0xFFF2F7FD))) {
        val stacked = maxWidth < 335.dp || LocalDensity.current.fontScale > 1.25f
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item("reception") { ReceptionStrip(target, scanning, current != null, stacked) }
            item("device") {
                DashboardSection("设备状态", Mark.Layers) {
                    MetricLayout(stacked) {
                        DashboardTile("电量", fields["电量"], Mark.Battery, green, greenTile, it)
                        DashboardTile("产品类型", fields["产品类型"], Mark.Tag, blue, blueTile, it)
                        DashboardTile("在离位状态", fields["在离位状态"], Mark.Person, purple, purpleTile, it)
                    }
                    fields["电压"]?.let {
                        DashboardTile("电压", it, Mark.Gauge, blue, blueTile, Modifier.fillMaxWidth())
                    }
                }
            }
            item("bcg") {
                DashboardSection("BCG 指标", Mark.Pulse) {
                    MetricLayout(stacked) { cell ->
                        HeartRateTile(fields["心率"], mode, cell)
                        Column(cell, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            DashboardTile(
                                "BCG 信号质量", quality, Mark.Chart, if (lowQuality) amber else green,
                                if (lowQuality) Color(0xFFFFF2DC) else greenTile,
                                Modifier.fillMaxWidth(),
                                note = if (lowQuality) "信号质量偏低（<$threshold）" else "≥$threshold 为可靠门限",
                            )
                            DashboardTile("呼吸率", fields["呼吸率"], Mark.Lungs, blue, blueTile,
                                Modifier.fillMaxWidth(), note = physiologyNote(fields["呼吸率"], mode))
                        }
                    }
                }
            }
            item("hrv") {
                DashboardSection("HRV / 血压", Mark.Heart) {
                    MetricLayout(stacked) { cell ->
                        DashboardTile("HRV SDNN", fields["HRV SDNN"], Mark.Pulse, blue, blueTile, cell,
                            note = physiologyNote(fields["HRV SDNN"], mode))
                        Column(cell, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            DashboardTile("收缩压", fields["收缩压"], Mark.Gauge, rose, roseTile,
                                Modifier.fillMaxWidth(), note = physiologyNote(fields["收缩压"], mode))
                            DashboardTile("舒张压", fields["舒张压"], Mark.Gauge, purple, purpleTile,
                                Modifier.fillMaxWidth(), note = physiologyNote(fields["舒张压"], mode))
                        }
                    }
                    fields["HRV 数据质量"]?.let {
                        DashboardTile("HRV 数据质量", it, Mark.Chart, blue, blueTile, Modifier.fillMaxWidth(),
                            note = physiologyNote(it, mode))
                    }
                }
            }
            if (current != null && fields["模式相关字段"] != null) item("mode") {
                Text("工作模式待确认", color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun ReceptionStrip(target: TargetSession, scanning: Boolean, hasTelemetry: Boolean, stacked: Boolean) {
    val colors = MaterialTheme.colorScheme
    val time = target.latest?.advertisement?.receivedAtMillis
    val color = if (scanning && hasTelemetry) green else colors.onSurfaceVariant
    val label = when {
        !scanning -> "监听已停止"
        hasTelemetry -> "数据接收正常"
        target.fresh -> "暂无有效传感数据"
        else -> "等待新广播"
    }
    val background = Modifier.fillMaxWidth().background(Color(0xFFE2EFFD), RoundedCornerShape(10.dp))
        .padding(horizontal = 12.dp, vertical = 7.dp)
    val timeLabel: @Composable () -> Unit = {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Glyph(Mark.Clock, colors.onSurfaceVariant, size = 17.dp)
            Text(time?.let { "最近接收 ${displayTime(it, timeOnly = true)}" } ?: "等待首条广播",
                style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
        }
    }
    val statusLabel: @Composable () -> Unit = {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(Modifier.size(7.dp).background(color, CircleShape))
            Text(label, style = MaterialTheme.typography.labelMedium, color = color)
        }
    }
    if (stacked) {
        Column(background, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            timeLabel()
            statusLabel()
        }
    } else {
        Row(background, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.weight(1f)) { timeLabel() }
            Box(Modifier.width(1.dp).height(15.dp).background(Color(0xFFBDD4EB)))
            statusLabel()
        }
    }
}

@Composable
private fun DashboardSection(title: String, mark: Mark, content: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(), color = colors.surface, shape = RoundedCornerShape(13.dp),
        shadowElevation = 1.dp, border = BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                Box(Modifier.size(24.dp).background(Color(0xFFD9ECFF), RoundedCornerShape(7.dp)),
                    contentAlignment = Alignment.Center) {
                    Glyph(mark, blue, size = 17.dp)
                }
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            }
            content()
        }
    }
}

@Composable
private fun MetricLayout(stacked: Boolean, content: @Composable (Modifier) -> Unit) {
    if (stacked) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            content(Modifier.fillMaxWidth())
        }
    } else {
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            content(Modifier.weight(1f).fillMaxHeight())
        }
    }
}

@Composable
private fun DashboardTile(
    title: String,
    field: FieldTrace?,
    mark: Mark,
    accent: Color,
    tint: Color,
    modifier: Modifier,
    note: String? = null,
) {
    val colors = MaterialTheme.colorScheme
    val valid = field?.status == FieldStatus.VALID
    Column(
        modifier.background(tint, RoundedCornerShape(11.dp)).heightIn(min = 48.dp)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Glyph(mark, accent, size = 15.dp)
            Text(title, style = MaterialTheme.typography.labelSmall, letterSpacing = 0.sp, color = colors.onSurfaceVariant)
        }
        Text(reading(field), style = if (valid) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodySmall,
            fontWeight = if (valid) FontWeight.Bold else FontWeight.Normal,
            color = if (valid) colors.onSurface else colors.onSurfaceVariant)
        if (note != null) Text(note, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
    }
}

@Composable
private fun HeartRateTile(field: FieldTrace?, mode: String?, modifier: Modifier) {
    val value = reading(field)
    val hasReading = field?.status == FieldStatus.VALID && field.value != null
    Column(
        modifier.clip(RoundedCornerShape(11.dp))
            .background(Brush.linearGradient(listOf(Color(0xFF147ECC), Color(0xFF0757A7))))
            .heightIn(min = 108.dp).padding(horizontal = 12.dp, vertical = 9.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            Glyph(Mark.Heart, Color.White, size = 24.dp)
            Text("心率", style = MaterialTheme.typography.titleMedium, color = Color.White, fontWeight = FontWeight.Bold)
        }
        if (hasReading) {
            val number = value.substringBefore(' ')
            val unit = value.substringAfter(' ', "")
            Text(buildAnnotatedString {
                withStyle(SpanStyle(fontSize = 34.sp, fontWeight = FontWeight.Bold)) { append(number) }
                if (unit.isNotEmpty()) {
                    withStyle(SpanStyle(fontSize = 16.sp, fontWeight = FontWeight.SemiBold)) { append(" $unit") }
                }
            }, color = Color.White, lineHeight = 39.sp)
        } else {
            Text(value, style = MaterialTheme.typography.bodyMedium, color = Color.White)
        }
        physiologyNote(field, mode)?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = Color.White)
        }
    }
}

private fun reading(field: FieldTrace?): String = when (field?.status) {
    FieldStatus.VALID -> field.value ?: NO_READING
    FieldStatus.NOT_SUPPORTED -> "无血压功能"
    FieldStatus.UNCONFIRMED, FieldStatus.RESERVED -> "待确认"
    else -> NO_READING
}

private fun physiologyNote(field: FieldTrace?, mode: String?): String? {
    if (field?.status != FieldStatus.VALID || field.assessment == null) return null
    return when {
        mode == "仓储模式" -> "仓储模式 · 体征待确认"
        field.assessment.contains("HRV 不适用") -> "当前在离位状态下不适用"
        field.assessment.contains("低于默认门限") -> "信号质量偏低"
        else -> "可靠性待确认"
    }
}
