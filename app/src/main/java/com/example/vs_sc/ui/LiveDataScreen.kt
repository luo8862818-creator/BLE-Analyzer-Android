package com.example.vs_sc.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.vs_sc.data.protocol.BroadcastFormat
import com.example.vs_sc.data.protocol.FieldStatus
import com.example.vs_sc.data.protocol.FieldTrace
import com.example.vs_sc.data.protocol.PacketStatus
import com.example.vs_sc.domain.TargetSession

private val liveTabs = listOf(Mark.Chart to "实时数据", Mark.Info to "设备信息")
private val metricIcons = mapOf(
    "温度" to Mark.Thermometer, "湿度" to Mark.Drop, "电量" to Mark.Battery, "活动状态" to Mark.Run,
    "日活动量" to Mark.Chart, "平均活动强度" to Mark.Pulse, "当前活动强度" to Mark.Pulse,
    "疲劳值" to Mark.Battery, "压力值" to Mark.Gauge, "电压" to Mark.Battery, "运行时间百分比" to Mark.Clock,
)
private val metricLabels = mapOf("日活动量" to "活动量", "平均活动强度" to "平均强度", "当前活动强度" to "当前强度")
private val sm02DeviceFields = listOf("固件代号", "协议 MAC", "时区", "工作模式", "时间同步", "睡眠阶段")

@Composable
internal fun LiveDataScreen(target: TargetSession, scanning: Boolean = true) {
    var tab by rememberSaveable { mutableStateOf(0) }
    val packet = target.live
    val isSm02 = target.device.type == "SM02"
    val telemetry = target.liveTelemetry ?: packet?.takeIf { !isSm02 && it.result.isTelemetry }
    val fields = telemetry?.result?.fields.orEmpty().associateBy { it.name }
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize()) {
        TargetHeader(target, showStatus = true, compact = false)
        AnalyzerTabs(liveTabs, tab) { tab = it }
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 13.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (tab == 0) {
                item {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 2.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val last = target.latest?.advertisement
                        Text(
                            if (last == null) "等待首条广播" else "最近接收 ${displayTime(last.receivedAtMillis)}",
                            Modifier.weight(1f), color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelSmall,
                        )
                        Box(
                            Modifier.size(8.dp).background(
                                if (target.fresh) ReceivingGreen else colors.outline, CircleShape,
                            ),
                        )
                        Text(
                            when {
                                target.fresh -> "正在接收广播"
                                !scanning -> "监听已停止"
                                else -> "等待新广播"
                            },
                            Modifier.padding(start = 5.dp), style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
                if (isSm02) {
                    if ((telemetry == null && scanning) || (packet != null && telemetry?.id != packet.id)) item {
                        Panel {
                            if (scanning && telemetry == null) Text("等待 SM02 传感广播")
                            packet?.result?.errors?.firstOrNull()?.let { Text(it, color = colors.error) }
                            if (telemetry != null) {
                                Text("最近传感数据 · ${displayTime(telemetry.advertisement.receivedAtMillis, true)}",
                                    style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                    if (telemetry != null) {
                        item { Sm02Group("设备状态", fields, listOf("电量", "产品类型", "在离位状态", "电压", "模式相关字段")) }
                        item { Sm02Group("BCG 指标", fields, listOf("BCG 信号质量", "心率", "呼吸率")) }
                        item {
                            Sm02Group("HRV / 血压", fields,
                                listOf("HRV SDNN", "收缩压", "舒张压", "HRV 数据质量"))
                        }
                    }
                } else {
                    if (!target.fresh && target.latest != null) {
                        item { Text("暂时未收到广播", color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall) }
                    }
                    if (packet != null) {
                        val result = packet.result
                        val alarm = result.format == BroadcastFormat.ALARM
                        val notice = when {
                            alarm -> BroadcastFormat.ALARM.label
                            result.format == BroadcastFormat.ALARM_BEACON -> BroadcastFormat.ALARM_BEACON.label
                            result.status == PacketStatus.NO_DATA -> "当前广播仅含发现信息"
                            else -> null
                        }
                        if (notice != null || result.errors.isNotEmpty() || telemetry?.id != packet.id) {
                            item {
                                Panel {
                                    notice?.let { Text(it, fontWeight = FontWeight.SemiBold) }
                                    result.errors.firstOrNull()?.let { Text(it, color = colors.error) }
                                    if (alarm) {
                                        result.fields.filter { it.name in alarmMetrics || it.name in metricIcons }.forEach {
                                            DeviceDetail(it.name, it.value ?: it.status.label)
                                        }
                                    }
                                    if (telemetry?.id != packet.id) {
                                        Text(
                                            telemetry?.let { "最近传感数据 · ${displayTime(it.advertisement.receivedAtMillis, true)}" }
                                                ?: "等待传感数据广播",
                                            color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    val protocol = telemetry?.result?.protocol ?: target.device.protocol
                    val names = if (protocol == 3) metricIcons.keys.toList() else metricIcons.keys.take(9)
                    items(names.chunked(2)) { row ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            row.forEach { name -> MetricCard(name, fields[name], Modifier.weight(1f)) }
                            if (row.size == 1) Spacer(Modifier.weight(1f))
                        }
                    }
                }
            } else {
                item {
                    Panel {
                        DeviceDetail("蓝牙地址", target.device.address)
                        DeviceDetail("厂商", target.device.manufacturer ?: "未识别")
                        DeviceDetail("传感协议", displayProtocol(target.device.protocol))
                        if (isSm02) DeviceDetail("Data Type", displayProtocol(target.device.dataType))
                        target.device.alarmProtocol?.let { DeviceDetail("报警协议", displayProtocol(it)) }
                        DeviceDetail("已收广播", target.received.toString())
                        DeviceDetail("解析成功", target.success.toString())
                        DeviceDetail("失败或部分解析", target.failed.toString())
                        DeviceDetail("不支持", target.unsupported.toString())
                        DeviceDetail("仅广播信息", (target.received - target.success - target.failed - target.unsupported).toString())
                        if (!isSm02) fields.values.filter { it.name !in metricIcons }.forEach {
                            DeviceDetail(it.name, it.value ?: it.status.label)
                        }
                    }
                }
                if (isSm02 && telemetry != null) item { Sm02Group("广播设备信息", fields, sm02DeviceFields) }
            }
        }
    }
}

@Composable
private fun Sm02Group(title: String, fields: Map<String, FieldTrace>, names: List<String>) {
    Panel {
        Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
        names.mapNotNull(fields::get).forEach { field ->
            val assessment = field.assessment
            val value = when {
                field.value == null -> field.status.label
                field.status == FieldStatus.VALID && assessment != null -> "报文值 ${field.value}"
                else -> field.value
            }
            DeviceDetail(field.name, value, assessment)
        }
    }
}

private val alarmMetrics = setOf("报警标志位", "跌倒失重值", "跌倒冲击力值")

@Composable
internal fun TargetHeader(target: TargetSession, showStatus: Boolean, compact: Boolean) {
    val device = target.device
    val colors = MaterialTheme.colorScheme
    Surface(color = colors.surface) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = if (compact) 8.dp else 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            BluetoothBadge(if (compact) 30 else 42)
            Column(Modifier.weight(1f)) {
                Text(device.type, style = if (compact) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold)
                Text(device.address, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (showStatus && target.fresh) {
                    Text(
                        "接收中", Modifier.background(Color(0xFFE0F5E8), CircleShape).padding(horizontal = 9.dp, vertical = 2.dp),
                        color = ReceivingGreen, style = MaterialTheme.typography.labelSmall,
                    )
                }
                Text("RSSI: ${if (target.fresh) "${device.rssi} dBm" else "—"}",
                    color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun MetricCard(name: String, field: FieldTrace?, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val icon = metricIcons.getValue(name)
    val tint = when (icon) {
        Mark.Battery, Mark.Run, Mark.Thermometer -> ReceivingGreen
        Mark.Pulse, Mark.Gauge -> Color(0xFF007F87)
        else -> Color(0xFF0074AE)
    }
    Surface(
        modifier, color = colors.surface, shape = RoundedCornerShape(11.dp), shadowElevation = 1.dp,
        border = BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Row(
            Modifier.heightIn(min = 70.dp).padding(horizontal = 11.dp, vertical = 9.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Glyph(icon, tint, size = 25.dp)
            Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(metricLabels[name] ?: name, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                val value = field?.value
                Text(
                    value ?: field?.status?.label ?: "—",
                    style = if (value != null && value.length > 9) MaterialTheme.typography.titleMedium
                    else MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = if (value == null) colors.onSurfaceVariant else colors.onSurface,
                )
            }
        }
    }
}

@Composable
private fun DeviceDetail(label: String, value: String, note: String? = null) {
    Row(Modifier.fillMaxWidth().padding(vertical = 5.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(label, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (note == null) Text(value, Modifier.weight(1.3f), fontWeight = FontWeight.Medium)
        else Column(Modifier.weight(1.3f)) {
            Text(value, fontWeight = FontWeight.Medium)
            Text(note, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

