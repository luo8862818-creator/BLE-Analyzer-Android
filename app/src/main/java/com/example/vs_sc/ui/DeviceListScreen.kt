package com.example.vs_sc.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.vs_sc.data.settings.DeviceFilters
import com.example.vs_sc.domain.AnalyzerState
import com.example.vs_sc.domain.DiscoveredDevice

private val deviceTabs = listOf(Mark.Bluetooth to "设备列表", Mark.Clock to "历史设备")

@Composable
internal fun DeviceListScreen(
    state: AnalyzerState,
    filters: DeviceFilters,
    changeFilters: ((DeviceFilters) -> DeviceFilters) -> Unit,
    startScan: () -> Unit,
    stopScan: () -> Unit,
    select: (String) -> Unit,
    openLive: () -> Unit,
) {
    var tab by rememberSaveable { mutableStateOf(0) }
    val devices = if (tab == 0) state.devices else state.previousDevices
    val scCount = devices.count { it.type == "SC02" }
    val smCount = devices.size - scCount
    val scanNames = filters.scanDeviceNames.joinToString(" / ")
    val canScan = scanNames.isNotEmpty() || state.targets.isNotEmpty()
    val visible = devices.filter {
        it.address in state.targets || ((if (it.type == "SC02") filters.showSc02 else filters.showSm02) &&
            (!filters.parseableOnly || it.supportsParsing)
        )
    }
    Column(Modifier.fillMaxSize()) {
        AnalyzerTabs(deviceTabs, tab) { tab = it }
        if (tab == 0) {
            Surface(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                shape = RoundedCornerShape(15.dp), color = Color(0xFFEAF5FF),
            ) {
                Row(
                    Modifier.padding(horizontal = 13.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(11.dp),
                ) {
                    Box(
                        Modifier.size(42.dp).background(Color(0xFFD3E9FF), CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Glyph(Mark.Bluetooth, MaterialTheme.colorScheme.primary)
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            if (state.scanning) "正在扫描…" else "扫描已停止",
                            style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                        )
                        Text(
                            "发现 ${visible.size} 台设备 · 已选择 ${state.targets.size}/2 台",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    if (state.scanning) {
                        OutlinedIconButton(onClick = stopScan) {
                            Glyph(Mark.Stop, MaterialTheme.colorScheme.primary, description = "停止扫描")
                        }
                    }
                }
            }
        }
        if (tab == 1) Text(
            "已选择 ${state.targets.size}/2 台",
            Modifier.padding(horizontal = 14.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall,
        )
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            DeviceFilter("SC02($scCount)", filters.showSc02) { checked ->
                changeFilters { it.copy(showSc02 = checked) }
            }
            DeviceFilter("SM02($smCount)", filters.showSm02) { checked ->
                changeFilters { it.copy(showSm02 = checked) }
            }
            Row(
                Modifier.toggleable(filters.parseableOnly, role = Role.Switch, onValueChange = { checked ->
                    changeFilters { it.copy(parseableOnly = checked) }
                }),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text("只显示可解析", style = MaterialTheme.typography.labelSmall)
                Switch(checked = filters.parseableOnly, onCheckedChange = null)
            }
        }
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (visible.isEmpty()) item {
                Panel {
                    Text(when {
                        tab == 1 -> "本次会话暂无离线设备"
                        !canScan -> "请选择要扫描的设备类型"
                        scanNames.isEmpty() -> "正在按已选择的设备地址扫描"
                        filters.parseableOnly && devices.isNotEmpty() -> "当前筛选下没有设备"
                        state.scanning -> "正在查找附近的 $scanNames"
                        else -> "开始扫描以查找附近的 $scanNames"
                    })
                }
            }
            items(visible, key = { it.address }) {
                DeviceRow(it, it.address in state.targets, tab == 1) { select(it.address) }
            }
        }
        Surface(color = MaterialTheme.colorScheme.surface, shadowElevation = 2.dp) {
            Row(
                Modifier.navigationBarsPadding().fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = { tab = 0; startScan() }, enabled = canScan,
                    modifier = Modifier.weight(1f).height(50.dp),
                    shape = RoundedCornerShape(13.dp),
                ) {
                    Text(if (state.scanning) "重新扫描" else "开始扫描")
                }
                Button(
                    onClick = openLive, enabled = state.targets.isNotEmpty(),
                    modifier = Modifier.weight(1f).height(50.dp),
                    shape = RoundedCornerShape(13.dp),
                ) { Text("查看实时数据") }
            }
        }
    }
}

@Composable
private fun DeviceFilter(label: String, checked: Boolean, onCheck: (Boolean) -> Unit) {
    Row(
        Modifier.height(48.dp).toggleable(checked, role = Role.Checkbox, onValueChange = onCheck),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Checkbox(checked, onCheckedChange = null)
        Text(label, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
internal fun BluetoothBadge(size: Int = 37) {
    Box(
        Modifier.size(size.dp).background(MaterialTheme.colorScheme.primary, CircleShape),
        contentAlignment = Alignment.Center,
    ) { Glyph(Mark.Bluetooth, Color.White, size = (size * 0.58f).dp) }
}

@Composable
private fun DeviceRow(device: DiscoveredDevice, selected: Boolean, history: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp),
        color = if (selected) colors.primaryContainer else colors.surface,
        border = BorderStroke(1.dp, if (selected) colors.primary else colors.outlineVariant),
        shadowElevation = if (selected) 0.dp else 1.dp,
    ) {
        Row(
            Modifier.toggleable(selected, role = Role.Checkbox, onValueChange = { onClick() })
                .padding(horizontal = 12.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            BluetoothBadge(32)
            Column(Modifier.weight(1f)) {
                Text(device.type, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text(device.address, style = MaterialTheme.typography.bodyMedium)
                Text(if (history) "离线" else "在线", style = MaterialTheme.typography.labelSmall)
                if (history) Text("曾发现于 ${displayTime(device.lastSeenMillis)}", style = MaterialTheme.typography.labelSmall)
            }
            Column(horizontalAlignment = Alignment.End) {
                Text("${device.rssi} dBm", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                SignalBars(device.rssi)
            }
            Checkbox(selected, onCheckedChange = null)
        }
    }
}

@Composable
private fun SignalBars(rssi: Int) {
    val strength = when {
        rssi >= -60 -> 4
        rssi >= -70 -> 3
        rssi >= -80 -> 2
        else -> 1
    }
    Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.Bottom) {
        repeat(4) { index ->
            Box(
                Modifier.size(3.dp, (5 + index * 3).dp)
                    .background(if (index < strength) ReceivingGreen else MaterialTheme.colorScheme.outlineVariant),
            )
        }
    }
}

