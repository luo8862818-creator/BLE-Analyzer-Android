package com.example.vs_sc.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.vs_sc.data.ble.hexByte
import com.example.vs_sc.data.history.ExportFormat
import com.example.vs_sc.data.settings.DeviceFilters
import com.example.vs_sc.domain.Screen
import com.example.vs_sc.ui.mqtt.MqttForwardScreen
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal val HeaderBlue = Color(0xFF075DA5)
internal val ReceivingGreen = Color(0xFF198349)

@Composable
fun AnalyzerApp(
    model: AnalyzerViewModel,
    startScan: () -> Unit,
    export: (ExportFormat) -> Unit,
    connectMqtt: (String, String, String) -> Unit,
    exportRecording: (String) -> Unit,
    exportDiagnostics: (String) -> Unit,
    connectSm02: (String) -> Unit,
) {
    val state by model.state.collectAsStateWithLifecycle()
    val settings by model.settings.collectAsStateWithLifecycle()
    val filters = settings?.deviceFilters ?: DeviceFilters()
    val snackbar = remember { SnackbarHostState() }
    val view = LocalView.current
    val keepListening = state.scanning
    DisposableEffect(view, keepListening) {
        val previous = view.keepScreenOn
        if (keepListening) view.keepScreenOn = true
        onDispose { view.keepScreenOn = previous }
    }
    LaunchedEffect(model) {
        model.notifications.collect { snackbar.showSnackbar(it) }
    }

    val screen = state.screen
    val back = {
        model.goTo(if (screen == Screen.DEBUG || (screen == Screen.MQTT && state.target != null)) Screen.LIVE else Screen.DEVICES)
    }
    fun openDebug() {
        model.inspect(null)
        model.goTo(Screen.DEBUG)
    }
    BackHandler(enabled = screen != Screen.DEVICES, onBack = back)

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            AnalyzerHeader(
                title = when (screen) {
                    Screen.DEVICES -> "SC02/SM02 蓝牙设备"
                    Screen.LIVE -> "实时数据"
                    Screen.DEBUG -> "协议调试"
                    Screen.MQTT -> "MQTT 数据转发"
                },
                back = if (screen == Screen.DEVICES) null else back,
                scanAction = if (state.scanning) model::stopScan else startScan,
                scanActionEnabled = state.scanning || filters.scanDeviceNames.isNotEmpty(),
                scanning = state.scanning,
                retry = if (screen != Screen.DEVICES && state.scanning) model::retryScan else null,
            )
        },
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                val marks = listOf(Mark.Bluetooth, Mark.Chart, Mark.Code, Mark.Cloud)
                val labels = listOf("设备", "实时数据", "调试", "MQTT")
                Screen.entries.forEachIndexed { index, entry ->
                    NavigationBarItem(
                        selected = screen == entry,
                        enabled = state.target != null || entry != Screen.DEBUG,
                        onClick = {
                            if (entry != screen) {
                                when (entry) {
                                    Screen.DEVICES -> model.showDevices()
                                    Screen.DEBUG -> openDebug()
                                    else -> model.goTo(entry)
                                }
                            }
                        },
                        icon = { Glyph(marks[index]) },
                        label = { Text(labels[index]) },
                    )
                }
            }
        },
    ) { insets ->
        Column(Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets)) {
            state.scanError?.let {
                Text(
                    it, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium,
                )
            }
            when (screen) {
                Screen.DEVICES -> {
                    DeviceListScreen(
                        state = state,
                        filters = filters,
                        changeFilters = model::changeDeviceFilters,
                        startScan = if (state.scanning) model::rescanDiscovery else startScan,
                        stopScan = model::stopScan,
                        select = {
                            model.select(it)
                            if (!state.scanning) startScan()
                        },
                    )
                }
                Screen.LIVE -> {
                    val streams by model.sm02Streams.collectAsStateWithLifecycle()
                    LiveDashboard(
                        state, streams, startScan, connectSm02, model::disconnectSm02,
                        model::waveformSm02, model::debugDevice, model::acknowledgeLiveEvent,
                    )
                }
                Screen.DEBUG -> state.target?.let { target ->
                    key(target.device.address) {
                        ProtocolDebugScreen(target, state.historyLimit, model::inspect, model::setHistoryLimit, export) {
                            PerformancePanel(model, exportRecording, exportDiagnostics)
                        }
                    }
                }
                Screen.MQTT -> {
                    val connection by model.mqttConnection.collectAsStateWithLifecycle()
                    val forwarding by model.mqttForwarding.collectAsStateWithLifecycle()
                    val topic by model.mqttPublishTopic.collectAsStateWithLifecycle()
                    MqttForwardScreen(
                        state.devices, connection, connectMqtt, model::disconnectMqtt,
                        state.scanning, forwarding, model::setMqttForwarding,
                        topic, model::saveMqttPublishTopic, settings, model::selectMqttDevice,
                    )
                }
            }
        }
    }
}

@Composable
private fun AnalyzerHeader(
    title: String,
    back: (() -> Unit)?,
    scanAction: () -> Unit,
    scanActionEnabled: Boolean,
    scanning: Boolean,
    retry: (() -> Unit)?,
) {
    var open by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().background(Brush.horizontalGradient(listOf(Color(0xFF033776), HeaderBlue)))
            .statusBarsPadding().padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (back != null) {
            IconButton(onClick = back) { Glyph(Mark.Back, Color.White, description = "返回") }
        }
        Text(
            title, Modifier.weight(1f).padding(start = if (back == null) 8.dp else 3.dp),
            color = Color.White, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold,
        )
        Box {
            IconButton(onClick = { open = true }) {
                Glyph(if (back == null) Mark.Settings else Mark.More, Color.White, description = "扫描选项")
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                if (retry != null) {
                    DropdownMenuItem(text = { Text("重新监听") }, onClick = { open = false; retry() })
                }
                DropdownMenuItem(
                    text = { Text(if (scanning) "停止扫描" else "开始扫描") },
                    enabled = scanActionEnabled,
                    onClick = { open = false; scanAction() },
                )
            }
        }
    }
}

@Composable
internal fun AnalyzerTabs(tabs: List<Pair<Mark, String>>, selected: Int, onSelect: (Int) -> Unit) {
    SecondaryTabRow(selectedTabIndex = selected, containerColor = MaterialTheme.colorScheme.surface) {
        tabs.forEachIndexed { index, (icon, label) ->
            Tab(selected = selected == index, onClick = { onSelect(index) },
                selectedContentColor = MaterialTheme.colorScheme.primary,
                unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            ) {
                Row(Modifier.padding(vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
                    Glyph(icon, size = 19.dp)
                    Text(label, Modifier.padding(start = 5.dp), style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

@Composable
internal fun Panel(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(13.dp), content = content)
    }
}

@Composable
internal fun displayTime(millis: Long, showMillis: Boolean = false, timeOnly: Boolean = false): String =
    remember(millis, showMillis, timeOnly) {
        val pattern = when {
            timeOnly -> "HH:mm"
            showMillis -> "yyyy-MM-dd HH:mm:ss.SSS"
            else -> "yyyy-MM-dd HH:mm:ss"
        }
        SimpleDateFormat(pattern, Locale.getDefault()).format(Date(millis))
    }

internal fun displayProtocol(protocol: Int?) = protocol?.let { "0x${it.hexByte()}" } ?: "未识别"

