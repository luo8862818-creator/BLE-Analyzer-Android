package com.example.vs_sc.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.vs_sc.data.protocol.FieldStatus
import com.example.vs_sc.data.ble.Advertisement
import com.example.vs_sc.data.protocol.Sm02Decoder
import com.example.vs_sc.data.protocol.Sm02Series
import com.example.vs_sc.domain.AnalyzerState
import com.example.vs_sc.domain.BroadcastReception
import com.example.vs_sc.domain.GattState
import com.example.vs_sc.domain.LIVE_FIELD_TIMEOUT_MS
import com.example.vs_sc.domain.LiveDevice
import com.example.vs_sc.domain.LiveDeviceKey
import com.example.vs_sc.domain.LiveStats
import com.example.vs_sc.domain.Sm02StreamSnapshot
import com.example.vs_sc.domain.WAVEFORM_GAP
import com.example.vs_sc.domain.Waveform

private val blue = Color(0xFF006BC7)
private val green = Color(0xFF087843)
private val purple = Color(0xFF6841B7)
private val amber = Color(0xFF855000)
private val page = Color(0xFFF2F7FD)

private enum class LiveFilter(val label: String, val type: String?) {
    ALL("全部设备", null), SC02("仅 SC02", "SC02"), SM02("仅 SM02", "SM02"),
}

private data class Metric(val name: String, val icon: Mark, val label: String = name, val tint: Color = blue)
private data class DisplayReading(val value: String = "--", val note: String? = null)
private class DrawnBroadcast(var advertisement: Advertisement? = null)

private val sc02Metrics = listOf(
    Metric("温度", Mark.Thermometer), Metric("湿度", Mark.Drop),
    Metric("活动状态", Mark.Run, tint = green), Metric("日活动量", Mark.Chart),
    Metric("当前活动强度", Mark.Pulse, tint = purple), Metric("平均活动强度", Mark.Chart),
    Metric("疲劳值", Mark.Battery, tint = green), Metric("压力值", Mark.Gauge, tint = green),
)
private val sm02Metrics = listOf(
    Metric("心率", Mark.Heart), Metric("呼吸率", Mark.Lungs),
    Metric("HRV SDNN", Mark.Pulse), Metric("血压", Mark.Gauge, tint = purple),
    Metric("BCG 信号质量", Mark.Chart, tint = green), Metric("在离位状态", Mark.Person, "在位状态", green),
    Metric("产品类型", Mark.Layers), Metric("睡眠阶段", Mark.Clock, tint = purple),
)

@Composable
internal fun LiveDashboard(
    state: AnalyzerState,
    streams: Map<String, Sm02StreamSnapshot>,
    onScan: () -> Unit,
    connect: (String) -> Unit,
    disconnect: (String) -> Unit,
    waveform: (String, Boolean) -> Unit,
    debug: (LiveDeviceKey) -> Unit,
    acknowledge: (LiveDeviceKey, Long) -> Unit,
    onDrawn: (Advertisement) -> Unit = {},
) {
    var filter by rememberSaveable { mutableStateOf(LiveFilter.ALL) }
    val activeFilter = if (state.targets.size == 2) filter else LiveFilter.ALL
    val selected = state.targets.values.filter { activeFilter.type == null || it.device.type == activeFilter.type }
        .sortedBy { it.device.type }
    BoxWithConstraints(Modifier.fillMaxSize().background(page)) {
        val singleColumn = maxWidth < 320.dp || LocalDensity.current.fontScale > 1.3f
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item("reception") { ReceptionSummary(state) }
            if (state.targets.size == 2) item("filters") {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    LiveFilter.entries.forEach { mode ->
                        FilterChip(selected = filter == mode, onClick = { filter = mode }, label = { Text(mode.label) })
                    }
                }
            }
            if (state.targets.isEmpty()) item("empty") {
                Panel {
                    Text("请在设备列表选择要监控的设备", fontWeight = FontWeight.SemiBold)
                }
            }
            items(selected, key = { it.device.address }) { target ->
                val address = target.device.address
                val device = state.liveDevices.firstOrNull { it.key.address.equals(address, ignoreCase = true) }
                if (device == null) Panel {
                    Text("${target.device.type} · $address", fontWeight = FontWeight.SemiBold)
                    Text(if (state.scanning) "等待所选设备的新广播" else "扫描已停止")
                    if (!state.scanning) Button(onScan) { Text("开始扫描") }
                    TextButton({ debug(LiveDeviceKey(target.device.type, address)) }) { Text("协议调试") }
                } else DeviceCard(
                    device, state.liveElapsedMillis, singleColumn,
                    streams[address].takeIf { device.key.type == "SM02" },
                    { connect(address) }, { disconnect(address) },
                    { waveform(address, it) }, { debug(device.key) }, { acknowledge(device.key, it) }, onDrawn,
                )
            }
        }
    }
}

@Composable
private fun ReceptionSummary(state: AnalyzerState) {
    val counts = state.liveDevices.filter { it.reception == BroadcastReception.RECEIVING }
    val sc02 = counts.count { it.key.type == "SC02" }
    val sm02 = counts.size - sc02
    Surface(color = Color(0xFFE4F0FE), shape = RoundedCornerShape(15.dp)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Badge(if (state.scanning) "扫描运行中" else "扫描已停止", if (state.scanning) blue else amber)
                Badge("接收 ${counts.size} 台", if (counts.isEmpty()) blue else green)
                Badge("SC02 $sc02", blue)
                Badge("SM02 $sm02", green)
            }
            Expandable("接收统计") { ReceptionStats(state.liveStats) }
        }
    }
}

@Composable
private fun ReceptionStats(stats: LiveStats) {
    Detail("总接收 / 每秒", "${stats.received} / ${stats.perSecond}")
    Detail("SC02 / SM02 已处理", "${stats.sc02} / ${stats.sm02}")
    Detail("解析成功 / 失败", "${stats.success} / ${stats.failed}")
    Detail("最近接收", stats.lastMillis?.let { displayTime(it, true) } ?: "--")
    Detail("最近接收间隔", stats.intervalMillis?.let { "$it ms" } ?: "--")
    Detail("最近处理延迟", stats.delayMillis?.let { "$it ms" } ?: "--")
    Detail("解析队列溢出", stats.overflow.toString())
}

@Composable
private fun DeviceCard(
    device: LiveDevice,
    now: Long,
    singleColumn: Boolean,
    stream: Sm02StreamSnapshot?,
    connect: () -> Unit,
    disconnect: () -> Unit,
    waveform: (Boolean) -> Unit,
    debug: () -> Unit,
    acknowledge: (Long) -> Unit,
    onDrawn: (Advertisement) -> Unit,
) {
    val sc02 = device.key.type == "SC02"
    val accent = if (sc02) blue else green
    val colors = MaterialTheme.colorScheme
    fun read(name: String) = reading(device, stream, name, now)
    val drawn = remember { DrawnBroadcast() }
    Surface(
        Modifier.fillMaxWidth().drawWithContent {
            drawContent()
            if (device.reception == BroadcastReception.RECEIVING && drawn.advertisement !== device.latest) {
                drawn.advertisement = device.latest
                onDrawn(device.latest)
            }
        }, color = colors.surface, shape = RoundedCornerShape(17.dp), shadowElevation = 2.dp,
        border = BorderStroke(1.dp, Color(0xFFE1EBF5)),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                Box(Modifier.size(39.dp).background(accent, CircleShape), contentAlignment = Alignment.Center) {
                    Glyph(if (sc02) Mark.Tag else Mark.Bed, Color.White, 24.dp)
                }
                Column(Modifier.weight(1f)) {
                    Text(if (sc02) "SC02 智能服装标签" else "SM02 BCG 模组",
                        style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(device.key.address, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(7.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Badge(device.reception.label, if (device.reception == BroadcastReception.RECEIVING) green else amber)
                Badge("RSSI ${device.latest.rssi} dBm", blue)
                Badge("电量 ${read("电量").value}", accent)
                Badge("协议 ${displayProtocol(device.protocol)}", blue)
            }
            read("电量").note?.let { Text("电量 · $it", style = MaterialTheme.typography.labelSmall, color = amber) }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Glyph(Mark.Clock, colors.onSurfaceVariant, 15.dp)
                Text("最近广播 ${displayTime(device.latest.receivedAtMillis)}", style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant)
            }
            if (!sc02) {
                Badge(stream?.state?.label ?: "GATT 未连接", if (stream?.state == GattState.READY) green else blue)
                Text("固件代号 ${read("固件代号").value}", style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant)
                Sm02ConnectionActions(stream, connect, disconnect, waveform)
            }
            device.issue?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = amber) }
            (if (sc02) sc02Metrics else sm02Metrics).chunked(if (singleColumn) 1 else 2).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    row.forEach { metric ->
                        val reading = when (metric.name) {
                            "血压" -> bloodPressure(read("收缩压"), read("舒张压"))
                            "当前活动强度" -> read(metric.name).let {
                                it.copy(note = listOfNotNull("最近 10 秒平均", it.note).joinToString(" · "))
                            }
                            else -> read(metric.name)
                        }
                        MetricTile(metric, reading, Modifier.weight(1f))
                    }
                }
            }
            Expandable("高级信息") {
                val names = if (sc02) buildList {
                    if (device.protocol == 3) addAll(listOf("电压", "运行时间百分比"))
                    addAll(listOf("固件版本", "时区 ID", "时间校准", "工作模式", "设备 MAC 携带字段"))
                } else listOf(
                    "HRV 数据质量", "工作模式", "时间同步", "时区", "电压", "心率信号增益", "呼吸信号增益",
                    "压电状态", "压阻状态", "设备放置状态", "呼吸状态", "加速度传感器温度", "协议 MAC",
                )
                names.forEach { name ->
                    val value = read(name)
                    Detail(name, listOfNotNull(value.value, value.note).joinToString(" · "))
                }
                Detail("广播数据更新", device.lastDataMillis?.let { displayTime(it, true) } ?: "--")
                Detail("已处理广播", device.received.toString())
                TextButton(debug) { Text("协议调试") }
            }
            if (sc02) {
                Expandable("SC02 事件（${device.events.size}）") {
                    if (device.events.isEmpty()) Detail("事件记录", "暂无事件")
                    device.events.forEach { event ->
                        Detail(event.type, "${event.source} · ${displayTime(event.timeMillis)}")
                        Detail(device.key.address, event.data)
                        if (event.acknowledged) Detail("处理状态", "已确认")
                        else TextButton(onClick = { acknowledge(event.id) }) { Text("待处理 · 确认事件") }
                    }
                }
            } else {
                Sm02ConnectionData(stream, now)
            }
        }
    }
}

private fun reading(device: LiveDevice, stream: Sm02StreamSnapshot?, name: String, now: Long): DisplayReading {
    val broadcast = device.fields[name]
    val connected = stream?.fields?.get(name)?.takeIf {
        stream.state == GattState.READY && now - it.elapsedMillis < LIVE_FIELD_TIMEOUT_MS
    }
    fun from(value: String?, status: FieldStatus, note: String? = null): DisplayReading =
        if (value == null || status != FieldStatus.VALID) DisplayReading(note = status.label)
        else DisplayReading(value, note)
    if (connected != null && connected.elapsedMillis >= (broadcast?.elapsedMillis ?: 0L)) {
        val quality = stream.fields["BCG 信号质量"]?.takeIf { now - it.elapsedMillis < LIVE_FIELD_TIMEOUT_MS }
            ?.reading?.value?.toIntOrNull()
        val lowQuality = name in listOf("心率", "呼吸率") && quality != null && quality < 55
        return from(connected.reading.value, connected.reading.status,
            if (lowQuality) "连接信号偏低（<55）" else null)
    }
    if (device.reception == BroadcastReception.STOPPED) return DisplayReading(note = "扫描已停止")
    if (broadcast == null) {
        return DisplayReading(note = if (name == "BCG 信号质量") "质量字段缺失" else "未接收数据")
    }
    if (now - broadcast.elapsedMillis >= LIVE_FIELD_TIMEOUT_MS) return DisplayReading(note = "数据超时")
    val field = broadcast.field
    if (name == "BCG 信号质量") return when (field.status) {
        FieldStatus.MISSING -> DisplayReading(note = "质量字段缺失")
        FieldStatus.VALID -> DisplayReading(
            field.value ?: "--",
            if (field.assessment != null) "低于门限 ${Sm02Decoder.DEFAULT_QUALITY_THRESHOLD}"
            else "达到门限 ${Sm02Decoder.DEFAULT_QUALITY_THRESHOLD}",
        )
        else -> DisplayReading(note = "信号质量无效")
    }
    if (device.key.type == "SM02" && name in listOf("心率", "呼吸率")) {
        when (device.fields["BCG 信号质量"]?.field?.status) {
            null, FieldStatus.MISSING -> return DisplayReading(note = "质量字段缺失")
            FieldStatus.VALID -> Unit
            else -> return DisplayReading(note = "信号质量无效")
        }
    }
    val unusableHrv = field.assessment == "在离位状态为未知或无人，HRV 不适用"
    val note = when {
        field.assessment?.contains("低于默认门限") == true -> "信号质量偏低（<${Sm02Decoder.DEFAULT_QUALITY_THRESHOLD}）"
        else -> field.assessment
    }
    return if (unusableHrv) DisplayReading(note = "当前在位状态下 HRV 不适用") else from(field.value, field.status, note)
}

private fun bloodPressure(systolic: DisplayReading, diastolic: DisplayReading): DisplayReading {
    val value = if (systolic.value == "--" && diastolic.value == "--") "--"
        else "${systolic.value.removeSuffix(" mmHg")}/${diastolic.value.removeSuffix(" mmHg")} mmHg"
    val note = if (systolic.note == diastolic.note) systolic.note else
        listOfNotNull(systolic.note?.let { "收缩压 $it" }, diastolic.note?.let { "舒张压 $it" })
            .joinToString(" · ").ifEmpty { null }
    return DisplayReading(value, note)
}

@Composable
private fun MetricTile(metric: Metric, reading: DisplayReading, modifier: Modifier) {
    val highlighted = metric.name == "心率" && reading.value != "--"
    val color = if (highlighted) Color.White else MaterialTheme.colorScheme.onSurface
    val background = if (highlighted) Brush.horizontalGradient(listOf(Color(0xFF036CC2), Color(0xFF004D9E)))
        else Brush.horizontalGradient(listOf(metric.tint.copy(alpha = 0.055f), metric.tint.copy(alpha = 0.10f)))
    Row(
        modifier.heightIn(min = 58.dp).background(background, RoundedCornerShape(11.dp)).padding(8.dp),
        horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Glyph(metric.icon, if (highlighted) Color.White else metric.tint, 20.dp)
        Column(Modifier.weight(1f)) {
            Text(metric.label, style = MaterialTheme.typography.labelMedium, color = color)
            Text(reading.value, style = if (reading.value.length > 9) MaterialTheme.typography.titleSmall
                else MaterialTheme.typography.titleLarge, color = color, fontWeight = FontWeight.Bold)
            reading.note?.let {
                Text(it, style = MaterialTheme.typography.labelSmall,
                    color = if (highlighted) Color.White else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun Sm02ConnectionActions(
    stream: Sm02StreamSnapshot?, connect: () -> Unit, disconnect: () -> Unit, waveform: (Boolean) -> Unit,
) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        if (stream == null || stream.state == GattState.DISCONNECTED) {
            TextButton(connect) { Text("连接 SM02") }
        } else {
            TextButton(disconnect) { Text("断开连接") }
            if (stream.state == GattState.READY) TextButton({ waveform(!stream.waveformEnabled) }) {
                Text(if (stream.waveformEnabled) "关闭波形" else "开启波形")
            }
        }
    }
    stream?.error?.let { Text(it, color = amber, style = MaterialTheme.typography.bodySmall) }
}

@Composable
private fun Sm02ConnectionData(stream: Sm02StreamSnapshot?, now: Long) {
    Expandable("心率与呼吸波形", initiallyOpen = stream != null &&
        (stream.waveformEnabled || stream.heart.samples.isNotEmpty() || stream.breathing.samples.isNotEmpty())
    ) {
        val streaming = stream?.waveformEnabled == true
        val waiting = when {
            stream?.state == GattState.DISCONNECTED -> "蓝牙已断开"
            stream?.state == GattState.READY && !streaming -> "等待开启波形传输"
            !streaming -> "等待建立 GATT 连接"
            else -> "等待设备发送波形"
        }
        WaveformPanel("心率波形", stream?.heart, streaming, waiting, now, blue)
        WaveformPanel("呼吸波形", stream?.breathing, streaming, waiting, now, green)
        if (stream != null) {
            Detail("连接数据更新", stream.lastDataMillis?.let { displayTime(it, true) } ?: "--")
            Detail("连接解析失败", stream.rejected.toString())
            stream.lastRejected?.let { Detail("最近异常报文", it) }
            Detail("加速度 / 体动序号缺包",
                "${stream.missingPackets[Sm02Series.ACCELERATION] ?: 0} / ${stream.missingPackets[Sm02Series.MOVEMENT] ?: 0}")
        }
    }
    Expandable("AHI 事件（${stream?.ahi?.size ?: 0}）") {
        if (stream?.ahi.isNullOrEmpty()) Detail("事件记录", "等待 TYPE=0x06 事件")
        stream?.ahi?.forEach { record ->
            val event = record.event
            val type = ahiTypes.getOrNull(event.type) ?: "未知事件"
            val status = ahiStates.getOrNull(event.state) ?: "未知状态"
            val parameterType = ahiParameters.getOrNull(event.parameterType) ?: "编码 ${event.parameterType}"
            val parameter = when (event.parameterType) {
                0 -> "--"
                1, 2 -> "${event.parameter / 10}.${event.parameter % 10}%"
                else -> event.parameter.toString()
            }
            Text(type, fontWeight = FontWeight.Bold)
            Detail("事件时间", displayTime(record.timeMillis))
            Detail("事件状态 / 时长", "$status · ${event.durationSeconds} 秒")
            Detail("可信度", event.confidence?.let { "$it%" } ?: "--")
            Detail("参数类型 / 值", "$parameterType · $parameter")
            Spacer(Modifier.height(5.dp))
        }
    }
}

private val ahiTypes = listOf("无事件", "疑似呼吸暂停", "疑似低通气", "疑似打鼾", "其他呼吸异常")
private val ahiStates = listOf("无事件", "持续中", "已结束")
private val ahiParameters = listOf("无参数", "幅度下降比例", "幅度上升比例", "平均呼吸峰值幅度")

@Composable
private fun WaveformPanel(title: String, wave: Waveform?, streaming: Boolean, waiting: String, now: Long, tint: Color) {
    val samples = wave?.samples.orEmpty()
    val status = when {
        !streaming || wave?.lastElapsed == null -> waiting
        now - wave.lastElapsed >= LIVE_FIELD_TIMEOUT_MS -> "波形数据超时"
        else -> "滚动接收 · 序号缺包 ${wave.missingPackets}"
    }
    Detail(title, status)
    if (samples.any { it != WAVEFORM_GAP }) Box(
        Modifier.fillMaxWidth().height(76.dp).background(page, RoundedCornerShape(7.dp)).padding(6.dp)
            .drawWithCache {
                val min = samples.minOf { if (it == WAVEFORM_GAP) Int.MAX_VALUE else it }
                val max = samples.max()
                val range = max - min
                val step = size.width / (samples.size - 1).coerceAtLeast(1)
                val path = Path()
                var start = true
                samples.forEachIndexed { index, value ->
                    if (value == WAVEFORM_GAP) start = true
                    else {
                        val y = if (range == 0) size.height / 2 else size.height * (max - value) / range
                        if (start) path.moveTo(index * step, y) else path.lineTo(index * step, y)
                        start = false
                    }
                }
                onDrawBehind { drawPath(path, tint, style = Stroke(1.5.dp.toPx(), cap = StrokeCap.Round)) }
            },
    )
}

@Composable
private fun Badge(label: String, color: Color) {
    Text(label, Modifier.background(color.copy(alpha = 0.10f), CircleShape).padding(horizontal = 8.dp, vertical = 4.dp),
        style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = color)
}

@Composable
private fun Expandable(title: String, initiallyOpen: Boolean = false, content: @Composable () -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    var touched by rememberSaveable { mutableStateOf(false) }
    val expanded = if (touched) open else initiallyOpen
    TextButton(onClick = { touched = true; open = !expanded }, contentPadding = PaddingValues(horizontal = 2.dp)) {
        Text(if (expanded) "▾  $title" else "▸  $title")
    }
    if (expanded) content()
}

@Composable
private fun Detail(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        Text(value, Modifier.weight(1.2f), style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
    }
}
