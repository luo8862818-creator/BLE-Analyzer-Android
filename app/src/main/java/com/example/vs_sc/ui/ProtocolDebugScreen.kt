package com.example.vs_sc.ui

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.vs_sc.data.protocol.FieldStatus
import com.example.vs_sc.data.ble.hex
import com.example.vs_sc.data.ble.hexByte
import com.example.vs_sc.data.history.ExportFormat
import com.example.vs_sc.domain.CapturedPacket
import com.example.vs_sc.domain.TargetSession

private val debugTabs = listOf(Mark.Layers to "解析详情", Mark.Code to "原始数据", Mark.File to "数据记录")

@Composable
internal fun ProtocolDebugScreen(
    target: TargetSession,
    historyLimit: Int,
    inspect: (Long?) -> Unit,
    setLimit: (Int) -> Unit,
    onExport: (ExportFormat) -> Unit,
    diagnostics: (@Composable () -> Unit)? = null,
) {
    val packet = target.inspected
    var tab by rememberSaveable { mutableStateOf(0) }
    Column(Modifier.fillMaxSize().navigationBarsPadding()) {
        DebugTargetHeader(target)
        AnalyzerTabs(debugTabs, tab) { tab = it }
        if (target.viewingPacket != null && tab != 2) {
            Row(
                Modifier.fillMaxWidth().background(Color(0xFFFFF3DB)).padding(horizontal = 13.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("历史广播 · 已暂停跟随", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                TextButton(onClick = { inspect(null) }) { Text("跟随最新") }
            }
        }
        key(tab) {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f),
                contentPadding = PaddingValues(horizontal = 13.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(if (tab == 0) 0.dp else 9.dp),
            ) {
                if (diagnostics != null) item(key = "performance") { diagnostics() }
                if (tab == 2) {
                    item {
                        Panel {
                            Text("广播记录 ${target.history.size} / $historyLimit", style = MaterialTheme.typography.titleMedium)
                            Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                                OutlinedButton(onClick = { onExport(ExportFormat.CSV) }, enabled = target.history.isNotEmpty()) {
                                    Text("导出 CSV")
                                }
                                OutlinedButton(onClick = { onExport(ExportFormat.JSON) }, enabled = target.history.isNotEmpty()) {
                                    Text("导出 JSON")
                                }
                            }
                            Text("保留条数", style = MaterialTheme.typography.labelMedium)
                            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                for (limit in listOf(50, 100, 200, 500)) {
                                    FilterChip(selected = limit == historyLimit, onClick = { setLimit(limit) }, label = { Text(limit.toString()) })
                                }
                            }
                            if (target.history.isEmpty()) Text("暂无广播记录")
                        }
                    }
                    items(target.history, key = { it.id }) { entry ->
                        Surface(
                            onClick = { inspect(entry.id); tab = 0 },
                            modifier = Modifier.fillMaxWidth(),
                            shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.surface,
                        ) {
                            Column(Modifier.padding(11.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("${displayTime(entry.advertisement.receivedAtMillis, true)} · ${entry.advertisement.rssi} dBm",
                                    style = MaterialTheme.typography.titleSmall)
                                Text(listOfNotNull(entry.result.format?.label, entry.result.status.label).joinToString(" · "),
                                    style = MaterialTheme.typography.labelMedium)
                                Text(entry.advertisement.raw.hex().ifEmpty { "无广播字节" }, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                            }
                        }
                    }
                } else if (packet == null) {
                    item { Panel { Text("等待当前设备的广播") } }
                } else {
                    item {
                        Text(
                            if (tab == 0) {
                                val format = packet.result.format?.label ?: "广播数据解析"
                                val protocol = packet.result.protocol
                                if (protocol == null) "$format · ${packet.result.status.label}" else "$format（协议 ${displayProtocol(protocol)}）"
                            } else "原始数据",
                            Modifier.padding(bottom = 8.dp),
                            style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                        )
                    }
                    item { RawBroadcast(packet, target.viewingPacket != null, target.fresh, showFullRecord = tab == 1) }
                    if (tab == 0) parseTable(packet)
                    if (tab == 1) {
                        items(packet.result.ad.structures, key = { it.offset }) { entry ->
                            Panel {
                                Text(entry.meaning, fontWeight = FontWeight.SemiBold)
                                Text("偏移 ${entry.offset} · 长度 ${entry.length} · 类型 0x${entry.type.hexByte()}",
                                    style = MaterialTheme.typography.bodySmall)
                                SelectionContainer { HexText(entry.data.hex().ifEmpty { "无数据字节" }) }
                            }
                        }
                        packet.result.ad.paddingOffset?.let { offset ->
                            item { Text("偏移 $offset 处 Length=0，后续字节保留在原始广播中", style = MaterialTheme.typography.bodySmall) }
                        }
                        packet.result.payload?.let { payload -> item {
                            Panel {
                                val bytes = payload.bytes
                                if (packet.deviceType == "SM02") {
                                    Text("SM02 厂商数据", fontWeight = FontWeight.SemiBold)
                                    Text("Company ID 56 53 · 协议 ${displayProtocol(payload.protocol)}")
                                    Text("Data Type ${displayProtocol(payload.dataType)}")
                                    Text("Data Value（${(bytes.size - 1).coerceAtLeast(0)} 字节）")
                                    SelectionContainer { HexText(bytes.drop(1).toByteArray().hex().ifEmpty { "无数据字节" }) }
                                } else {
                                    Text("${payload.format.label} · 自定义数据 ${bytes.size} 字节", fontWeight = FontWeight.SemiBold)
                                    SelectionContainer { HexText(bytes.hex().ifEmpty { "无自定义数据" }) }
                                }
                            }
                        } }
                    }
                    val notices = packet.result.errors + packet.result.warnings
                    if (notices.isNotEmpty()) item {
                        Panel {
                            notices.forEachIndexed { index, message ->
                                Text(
                                    message, Modifier.padding(vertical = 3.dp),
                                    color = if (index < packet.result.errors.size) MaterialTheme.colorScheme.error
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DebugTargetHeader(target: TargetSession) {
    val device = target.device
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Surface(color = MaterialTheme.colorScheme.surface) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            BluetoothBadge(30)
            Column(Modifier.weight(1f)) {
                Text(device.type, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text(device.address, style = MaterialTheme.typography.bodySmall, color = muted)
            }
            Text("RSSI: ${if (target.fresh) "${device.rssi} dBm" else "—"}",
                style = MaterialTheme.typography.bodySmall, color = muted)
        }
    }
}

@Composable
private fun RawBroadcast(packet: CapturedPacket, pinned: Boolean, fresh: Boolean, showFullRecord: Boolean) {
    val advertisement = packet.advertisement
    val bytes = advertisement.raw
    val paddingOffset = remember(packet) {
        packet.result.ad.paddingOffset?.takeIf { offset ->
            (offset until bytes.size).all { bytes[it] == 0.toByte() }
        }
    }
    val shownLength = if (showFullRecord) bytes.size else paddingOffset ?: bytes.size
    val raw = remember(packet, shownLength) {
        (if (shownLength == bytes.size) bytes else bytes.copyOf(shownLength)).hex()
    }
    val clipboard = LocalContext.current.getSystemService(ClipboardManager::class.java)
    var copied by remember(packet.id) { mutableStateOf(false) }
    Surface(
        modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(Modifier.padding(horizontal = 11.dp, vertical = 3.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("原始广播数据（$shownLength 字节）", Modifier.weight(1f),
                    style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                IconButton(enabled = bytes.isNotEmpty() && clipboard != null, onClick = {
                    clipboard?.setPrimaryClip(ClipData.newPlainText("RAW HEX", bytes.hex()))
                    copied = true
                }) {
                    Glyph(Mark.Copy, size = 20.dp, description = if (copied) "已复制" else "复制原始广播")
                }
            }
            SelectionContainer { HexText(raw.ifEmpty { "无广播字节" }) }
            val status = when {
                pinned -> "历史广播"
                fresh -> "最新广播"
                else -> "上次收到的广播"
            }
            Text(
                "$status · 第 ${packet.id} 包 · ${displayTime(advertisement.receivedAtMillis, true)}",
                Modifier.padding(top = 5.dp, bottom = 6.dp), style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (paddingOffset != null) {
                Text(
                    "AD 数据 $paddingOffset 字节 · Android 返回 ${bytes.size} 字节（含 ${bytes.size - paddingOffset} 字节补零）",
                    Modifier.padding(bottom = 6.dp), style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

private data class ParseLine(
    val offset: String, val bytes: String, val field: String, val value: String, val highlight: Boolean = false,
)

private fun LazyListScope.parseTable(packet: CapturedPacket) {
    val result = packet.result
    val isSm02 = packet.deviceType == "SM02"
    val raw = packet.advertisement.raw
    item {
        Column {
            Text("解析过程", Modifier.padding(top = 10.dp, bottom = 5.dp), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            ParseRow("偏移", "字节", "字段 / 计算过程", "结果", header = true)
        }
    }
    val rows = buildList {
        for (entry in result.ad.structures) {
            val manufacturer = result.manufacturers.firstOrNull { it.structure.offset == entry.offset }
            val payload = result.payload?.takeIf { it.structure.offset == entry.offset }
            val offset = entry.offset
            if (manufacturer == null && payload == null) {
                val actual = entry.data.size + 2
                add(ParseLine(offsets(offset, actual), sliceHex(raw, offset, actual), entry.meaning, entry.localName.orEmpty()))
                continue
            }
            add(ParseLine(offset.toString(), entry.length.hexByte(), "AD 长度", entry.length.toString()))
            add(ParseLine((offset + 1).toString(), entry.type.hexByte(), entry.meaning, "0x${entry.type.hexByte()}"))
            if (manufacturer != null) {
                add(ParseLine(offsets(offset + 2, manufacturer.identifier.size), manufacturer.identifier.hex(),
                    if (isSm02) "Company ID" else "厂商标识",
                    if (manufacturer.isVs) "VS" else manufacturer.identifier.hex()))
            } else {
                val uuid = entry.data.take(2).toByteArray()
                add(ParseLine(offsets(offset + 2, uuid.size), uuid.hex(), "16 位服务 UUID",
                    "0x${uuid.reversedArray().hex().replace(" ", "")}"))
            }
            val protocol = payload?.protocol ?: manufacturer?.protocol
            if (protocol != null) {
                add(ParseLine((offset + 4).toString(), protocol.hexByte(), "协议号", displayProtocol(protocol)))
            }
            if (isSm02 && payload != null) {
                val dataType = payload.dataType
                add(ParseLine(payload.offset.toString(), dataType?.hexByte().orEmpty(), "Data Type（Data[0]）",
                    dataType?.let(::displayProtocol) ?: "字节缺失"))
                val bytes = payload.bytes
                if (bytes.size > 1) {
                    add(ParseLine(offsets(payload.offset + 1, bytes.size - 1), bytes.drop(1).toByteArray().hex(),
                        "Data Value", "${bytes.size - 1} 字节"))
                }
            }
            if (payload != null && result.fields.isNotEmpty()) {
                for (trace in result.fields) {
                    val name = if (isSm02) "Data[${offsets(trace.offset, trace.size)}] ${trace.name}" else trace.name
                    val binary = trace.binary.takeIf { isSm02 && it.isNotEmpty() }
                    val calculation = listOfNotNull(name, binary, trace.rule, trace.intermediate, trace.formula).joinToString("\n")
                    val value = if (isSm02 && trace.value != null) {
                        val status = if (trace.status == FieldStatus.VALID) "编码有效" else trace.status.label
                        listOfNotNull(trace.value, status, trace.assessment).joinToString("\n")
                    } else trace.value ?: trace.status.label
                    add(ParseLine(offsets(payload.offset + trace.offset, trace.size), trace.rawHex, calculation,
                        value, highlight = trace.name == "温度" || trace.name == "湿度"))
                }
            } else if (!isSm02 || payload == null) {
                val custom = payload?.bytes ?: manufacturer?.takeIf { it.isVs }?.custom
                if (custom != null && custom.isNotEmpty()) {
                    add(ParseLine(offsets(offset + 5, custom.size), custom.hex(), "自定义数据", "—"))
                }
            }
        }
    }
    items(rows) { row ->
        SelectionContainer { ParseRow(row.offset, row.bytes, row.field, row.value, highlight = row.highlight) }
    }
}

@Composable
private fun ParseRow(
    offset: String, raw: String, field: String, value: String, header: Boolean = false, highlight: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val background = when {
        header -> colors.surfaceContainerLow
        highlight -> Color(0xFFE9F4FF)
        else -> colors.surface
    }
    Row(
        Modifier.fillMaxWidth().background(background).padding(horizontal = 5.dp, vertical = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        val style = MaterialTheme.typography.bodySmall
        val weight = if (header) FontWeight.Bold else FontWeight.Normal
        Text(offset, Modifier.weight(0.58f), style = style, fontWeight = weight)
        Text(raw.ifEmpty { "—" }, Modifier.weight(1.18f), style = style,
            fontFamily = if (header) null else FontFamily.Monospace, fontWeight = weight)
        Text(field, Modifier.weight(2.05f), style = style, fontWeight = weight)
        Text(value.ifEmpty { "—" }, Modifier.weight(0.95f), style = style, fontWeight = FontWeight.SemiBold)
    }
    HorizontalDivider(color = colors.outlineVariant)
}

private fun offsets(start: Int, size: Int): String = if (size <= 1) "$start" else "$start–${start + size - 1}"

private fun sliceHex(raw: ByteArray, offset: Int, size: Int): String =
    raw.copyOfRange(offset, (offset + size).coerceAtMost(raw.size)).hex()

@Composable
private fun HexText(value: String) {
    Text(value, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
}

