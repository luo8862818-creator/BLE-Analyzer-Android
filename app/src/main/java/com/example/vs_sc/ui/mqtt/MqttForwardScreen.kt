package com.example.vs_sc.ui.mqtt

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.example.vs_sc.data.mqtt.MqttBroker
import com.example.vs_sc.data.mqtt.MqttConnection
import com.example.vs_sc.data.mqtt.MqttForwarding
import com.example.vs_sc.data.mqtt.MqttStatus
import com.example.vs_sc.data.mqtt.PublishRecord
import com.example.vs_sc.data.mqtt.PublishStatus
import com.example.vs_sc.data.mqtt.hexSummary
import com.example.vs_sc.data.settings.AnalyzerSettings
import com.example.vs_sc.data.ble.hex
import com.example.vs_sc.domain.DiscoveredDevice
import com.example.vs_sc.ui.Glyph
import com.example.vs_sc.ui.Mark
import com.example.vs_sc.ui.Panel
import com.example.vs_sc.ui.ReceivingGreen
import com.example.vs_sc.ui.displayTime

@Composable
internal fun MqttForwardScreen(
    devices: List<DiscoveredDevice>,
    connection: MqttConnection,
    connect: (String, String, String) -> Unit,
    disconnect: () -> Unit,
    scanning: Boolean,
    forwarding: MqttForwarding,
    setForwarding: (Boolean) -> Unit,
    publishTopic: String,
    savePublishTopic: (String) -> String?,
    settings: AnalyzerSettings? = AnalyzerSettings(broker = connection.broker?.address),
    selectDevice: (String, String?) -> Unit,
) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ForwardingDevices(devices, forwarding, selectDevice)
        BrokerSettings(forwarding.targets.addresses.isNotEmpty(), connection, connect, disconnect, settings)
        ConnectionStatus(connection)
        ForwardingControl(scanning, connection.connected, forwarding, setForwarding, publishTopic, savePublishTopic)
        PublishStats(forwarding)
        key(forwarding.targets) { RecentRecords(forwarding.records) }
    }
}

@Composable
private fun ForwardingDevices(
    devices: List<DiscoveredDevice>,
    forwarding: MqttForwarding,
    select: (String, String?) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var pickingType by rememberSaveable { mutableStateOf<String?>(null) }
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = colors.primaryContainer) {
        Column(Modifier.padding(horizontal = 13.dp, vertical = 10.dp)) {
            PanelTitle(Mark.Bluetooth, "转发设备")
            for ((type, address) in listOf("SC02" to forwarding.targets.sc02, "SM02" to forwarding.targets.sm02)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(type, style = MaterialTheme.typography.labelMedium)
                        Text(address ?: "未选择", style = MaterialTheme.typography.bodyMedium)
                    }
                    TextButton(onClick = { pickingType = type }) {
                        Text(if (address == null) "选择 $type" else "更换 $type")
                    }
                }
            }
            when {
                forwarding.targets.dual -> Text("两台设备的广播可合并发布", style = MaterialTheme.typography.bodySmall)
                forwarding.targets.addresses.isEmpty() -> Text("请先选择设备", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    pickingType?.let { type ->
        val choices = devices.filter { it.type == type }
        val current = if (type == "SC02") forwarding.targets.sc02 else forwarding.targets.sm02
        AlertDialog(
            onDismissRequest = { pickingType = null },
            title = { Text("选择 $type") },
            text = {
                if (choices.isEmpty()) Text("暂无可选的 $type 广播设备")
                else LazyColumn(Modifier.heightIn(max = 300.dp)) {
                    items(choices, key = { it.address }) { device ->
                        Column(Modifier.fillMaxWidth().clickable {
                            select(type, device.address)
                            pickingType = null
                        }.padding(vertical = 10.dp)) {
                            Text(device.address)
                            val label = if (device.address == current) "当前选择" else "${device.rssi} dBm"
                            Text(label, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { pickingType = null }) { Text("关闭") } },
            dismissButton = {
                if (current != null) TextButton(onClick = {
                    select(type, null)
                    pickingType = null
                }) { Text("取消转发 $type") }
            },
        )
    }
}

@Composable
private fun BrokerSettings(
    hasDevice: Boolean,
    connection: MqttConnection,
    connect: (String, String, String) -> Unit,
    disconnect: () -> Unit,
    settings: AnalyzerSettings?,
) {
    var address by remember(settings?.broker) { mutableStateOf(settings?.broker.orEmpty()) }
    var advanced by rememberSaveable { mutableStateOf(false) }
    var username by remember(settings?.username) { mutableStateOf(settings?.username.orEmpty()) }
    var password by remember(settings?.password) { mutableStateOf(settings?.password.orEmpty()) }
    var credentialError by remember { mutableStateOf(false) }
    var addressError by rememberSaveable { mutableStateOf<String?>(null) }
    val connecting = connection.status == MqttStatus.CONNECTING
    Panel {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            PanelTitle(Mark.Layers, "MQTT 服务器")
            OutlinedTextField(
                value = address,
                onValueChange = { address = it; addressError = null },
                modifier = Modifier.fillMaxWidth(),
                enabled = settings != null && !connection.active,
                singleLine = true,
                label = { Text("服务器地址") },
                placeholder = { Text("mqtt://192.168.1.100:1883") },
                supportingText = { Text(addressError ?: "支持 mqtt://host:port，默认端口 1883") },
                isError = addressError != null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            )
            Button(
                onClick = {
                    if (connection.active) {
                        disconnect()
                    } else {
                        val broker = MqttBroker.parse(address)
                        addressError = when {
                            address.isBlank() -> "请输入服务器地址"
                            broker == null -> "地址或端口无效，请填写主机名或 IP，端口范围为 1～65535"
                            else -> null
                        }
                        credentialError = password.isNotEmpty() && username.isBlank()
                        if (credentialError) advanced = true
                        if (broker != null && !credentialError) {
                            address = broker.address
                            connect(address, username, password)
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                enabled = (hasDevice && settings != null) || connection.active,
                shape = MaterialTheme.shapes.medium,
            ) {
                Text(when {
                    connecting -> "取消连接"
                    connection.active -> "断开连接"
                    else -> "连接服务器"
                })
            }
            TextButton(onClick = { advanced = !advanced }) {
                Text(if (advanced) "收起高级配置" else "高级配置")
            }
            if (advanced) {
                OutlinedTextField(
                    username, { username = it; credentialError = false }, Modifier.fillMaxWidth(),
                    enabled = settings != null && !connection.active,
                    label = { Text("用户名（可选）") }, singleLine = true,
                    isError = credentialError,
                    supportingText = if (credentialError) ({ Text("使用密码时请填写用户名") }) else null,
                )
                OutlinedTextField(
                    password, { password = it; credentialError = false }, Modifier.fillMaxWidth(),
                    enabled = settings != null && !connection.active,
                    label = { Text("密码（可选）") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                )
            }
        }
    }
}

@Composable
private fun ConnectionStatus(connection: MqttConnection) {
    val colors = MaterialTheme.colorScheme
    val tint = when (connection.status) {
        MqttStatus.CONNECTED -> ReceivingGreen
        MqttStatus.FAILED, MqttStatus.RECONNECTING -> colors.error
        MqttStatus.CONNECTING -> colors.primary
        else -> colors.onSurfaceVariant
    }
    Panel {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
            if (connection.status == MqttStatus.CONNECTING) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            } else {
                Surface(Modifier.padding(top = 6.dp).size(10.dp), shape = CircleShape, color = tint) {}
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(connection.status.label, color = tint, style = MaterialTheme.typography.titleMedium)
                connection.broker?.let { Text(it.address, style = MaterialTheme.typography.bodyMedium) }
                connection.error?.let { Text(it, color = colors.error, style = MaterialTheme.typography.bodySmall) }
                connection.connectedAt?.let { Text("最近连接 ${displayTime(it)}", style = MaterialTheme.typography.bodySmall) }
                connection.disconnectedAt?.let { Text("最近断开 ${displayTime(it)}", style = MaterialTheme.typography.bodySmall) }
            }
            Glyph(Mark.Info, tint = colors.onSurfaceVariant, size = 21.dp)
        }
    }
}

@Composable
private fun PanelTitle(mark: Mark, text: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Glyph(mark, tint = MaterialTheme.colorScheme.onSurfaceVariant, size = 21.dp)
        Text(text, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun ForwardingControl(
    scanning: Boolean,
    connected: Boolean,
    forwarding: MqttForwarding,
    setForwarding: (Boolean) -> Unit,
    topic: String,
    saveTopic: (String) -> String?,
) {
    val hasDevices = forwarding.targets.addresses.isNotEmpty()
    val canForward = forwarding.enabled || (hasDevices && scanning && connected)
    val clipboard = LocalContext.current.getSystemService(ClipboardManager::class.java)
    var editing by rememberSaveable { mutableStateOf(false) }
    val subtitle = when {
        !hasDevices -> "选择设备后可开启"
        !connected && forwarding.enabled -> "等待服务器恢复连接"
        !connected -> "连接服务器后可开启"
        !scanning -> "扫描已停止"
        forwarding.enabled -> "收到选中设备的新广播后发布"
        else -> "开启后转发所选设备"
    }
    Panel {
        Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("自动转发广播数据", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(
                    checked = canForward && forwarding.enabled,
                    onCheckedChange = setForwarding,
                    enabled = canForward,
                    modifier = Modifier.semantics { contentDescription = "自动转发广播数据" },
                )
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    PanelTitle(Mark.Layers, "即时发布主题")
                    Text(topic, style = MaterialTheme.typography.bodyMedium)
                }
                if (clipboard != null) {
                    IconButton(onClick = { clipboard.setPrimaryClip(ClipData.newPlainText("MQTT Topic", topic)) }) {
                        Glyph(Mark.Copy, size = 20.dp, description = "复制发布主题")
                    }
                }
            }
            TextButton(onClick = { editing = true }) { Text("修改主题") }
        }
    }
    if (editing) {
        var draft by rememberSaveable(topic) { mutableStateOf(topic) }
        var error by rememberSaveable { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { editing = false },
            title = { Text("即时发布主题") },
            text = {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it; error = null },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("发布主题") },
                    isError = error != null,
                    supportingText = if (error != null) ({ Text(error.orEmpty()) }) else null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    error = saveTopic(draft)
                    if (error == null) editing = false
                }) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { editing = false }) { Text("取消") } },
        )
    }
}

@Composable
private fun PublishStats(forwarding: MqttForwarding) {
    val colors = MaterialTheme.colorScheme
    Panel {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Stat("发送尝试", forwarding.attempts, colors.onSurface, Modifier.weight(1f))
            Stat("客户端已提交", forwarding.submitted, ReceivingGreen, Modifier.weight(1f))
            Stat("失败", forwarding.failed, colors.error, Modifier.weight(1f))
        }
        Text("QoS 0 · 客户端完成 ${forwarding.stats.completed} 条消息 · 合并 ${forwarding.stats.merged} 条消息",
            Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall)
        Text(
            "跳过 ${forwarding.skipped} · 断线 ${forwarding.unavailable} · 繁忙 ${forwarding.busy} · 空广播 ${forwarding.invalid} · 取消 ${forwarding.stats.cancelled}",
            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
        )
        forwarding.lastAttemptAt?.let {
            Text("最近发送 ${displayTime(it)}", style = MaterialTheme.typography.bodySmall)
        }
        forwarding.lastFailure?.let { Text(it, color = colors.error, style = MaterialTheme.typography.bodySmall) }
    }
}

@Composable
private fun Stat(label: String, value: Long, color: Color, modifier: Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, color = color, style = MaterialTheme.typography.labelMedium)
        Text(value.toString(), color = color, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun RecentRecords(records: List<PublishRecord>) {
    var showAll by rememberSaveable { mutableStateOf(false) }
    var selected by remember { mutableStateOf<PublishRecord?>(null) }
    Panel {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            PanelTitle(Mark.File, "最近发布记录")
            if (records.size > 1) TextButton(onClick = { showAll = !showAll }) { Text(if (showAll) "收起" else "查看更多") }
        }
        if (records.isEmpty()) {
            Text("暂无发布记录", Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodyMedium)
        }
        for (record in if (showAll) records else records.take(1)) {
            val tint = when (record.status) {
                PublishStatus.COMPLETED -> ReceivingGreen
                PublishStatus.FAILED -> MaterialTheme.colorScheme.error
            }
            Surface(
                Modifier.fillMaxWidth().padding(top = 8.dp).clickable { selected = record },
                shape = MaterialTheme.shapes.small, color = tint.copy(alpha = 0.07f),
            ) {
                Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(record.status.label, color = tint, style = MaterialTheme.typography.labelLarge)
                    Text(displayTime(record.time), style = MaterialTheme.typography.bodySmall)
                    for (broadcast in record.broadcasts) {
                        Text("${broadcast.ad.address} · ${broadcast.ad.rssi} dBm", style = MaterialTheme.typography.bodySmall)
                        Text(broadcast.hexSummary(), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                    }
                    Text(record.topic, style = MaterialTheme.typography.bodySmall)
                    record.reason?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
            }
        }
    }
    selected?.let { record ->
        AlertDialog(
            onDismissRequest = { selected = null },
            title = { Text("发布详情") },
            text = {
                SelectionContainer {
                    Column(
                        Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(record.topic)
                        for (broadcast in record.broadcasts) {
                            Text("原始 HEX · ${broadcast.ad.address}", fontWeight = FontWeight.Bold)
                            Text(broadcast.raw.hex(), fontFamily = FontFamily.Monospace)
                        }
                        Text("JSON Payload", fontWeight = FontWeight.Bold)
                        Text(record.json, fontFamily = FontFamily.Monospace)
                    }
                }
            },
            confirmButton = { TextButton(onClick = { selected = null }) { Text("关闭") } },
        )
    }
}
