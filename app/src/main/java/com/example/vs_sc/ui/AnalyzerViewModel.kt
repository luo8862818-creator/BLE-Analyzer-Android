package com.example.vs_sc.ui

import android.app.Application
import android.net.Uri
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.vs_sc.data.ble.Advertisement
import com.example.vs_sc.data.ble.BleScanScope
import com.example.vs_sc.data.ble.BleScanner
import com.example.vs_sc.data.ble.Sm02GattClient
import com.example.vs_sc.data.history.ExportFormat
import com.example.vs_sc.data.history.PacketExport
import com.example.vs_sc.data.history.RawRecorder
import com.example.vs_sc.data.history.RawRecordingStore
import com.example.vs_sc.data.history.SavedRecording
import com.example.vs_sc.data.mqtt.MqttBroker
import com.example.vs_sc.data.mqtt.MqttClientManager
import com.example.vs_sc.data.mqtt.MqttForwarder
import com.example.vs_sc.data.mqtt.MqttTargets
import com.example.vs_sc.data.settings.AnalyzerSettings
import com.example.vs_sc.data.settings.AnalyzerSettingsStore
import com.example.vs_sc.data.settings.DeviceFilters
import com.example.vs_sc.domain.AnalyzerState
import com.example.vs_sc.domain.BroadcastReception
import com.example.vs_sc.domain.CapturedPacket
import com.example.vs_sc.domain.LiveDeviceKey
import com.example.vs_sc.domain.PacketMetrics
import com.example.vs_sc.domain.PacketPipeline
import com.example.vs_sc.domain.ScanDiagnostics
import com.example.vs_sc.domain.ScanRecovery
import com.example.vs_sc.domain.ScanSession
import com.example.vs_sc.domain.Screen
import com.google.gson.GsonBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

class AnalyzerViewModel(application: Application) : AndroidViewModel(application) {
    private class MqttRequest(val broker: MqttBroker, val username: String, val password: String)

    private val scanner = BleScanner(application)
    private val sm02Gatt = Sm02GattClient(application)
    internal val sm02Streams = sm02Gatt.state
    private val session = ScanSession(publishDiscoveryOnPacket = false)
    private val settingsStore = AnalyzerSettingsStore.get(application)
    private val savedSettings = MutableStateFlow<AnalyzerSettings?>(null)
    internal val settings = savedSettings.asStateFlow()
    private val settingsChanges = mutableListOf<(AnalyzerSettings) -> AnalyzerSettings>()
    private val mqtt = MqttClientManager(viewModelScope, null, SystemClock::elapsedRealtimeNanos)
    internal val mqttConnection = mqtt.state
    private val forwarder = MqttForwarder(
        viewModelScope, mqtt, elapsedNanos = SystemClock::elapsedRealtimeNanos, elapsedMillis = SystemClock::elapsedRealtime,
    )
    internal val mqttForwarding = forwarder.state
    internal val mqttPublishTopic = forwarder.topic
    private var pendingMqtt: MqttRequest? = null
    private val metrics = PacketMetrics()
    private val pipeline = PacketPipeline(SystemClock::elapsedRealtimeNanos, metrics)
    private val rawReceived = AtomicLong()
    private val recorder = RawRecorder(
        RawRecordingStore(File(application.noBackupFilesDir, "ble-recordings")),
        elapsedMillis = SystemClock::elapsedRealtime,
    )
    internal val recordingStatus = recorder.status
    internal val savedRecordings = recorder.recordings
    private val mutableState = MutableStateFlow(session.state)
    private val publishedLive = mutableMapOf<LiveDeviceKey, Advertisement>()
    val state = mutableState.asStateFlow()
    private val messages = Channel<String>(Channel.BUFFERED)
    val notifications = messages.receiveAsFlow()
    private var exportSnapshot: List<CapturedPacket>? = null
    private var recordingExport: SavedRecording? = null
    private var diagnosticsExport: AnalyzerDiagnostics? = null
    private var forwardingApproval: MqttTargets? = null
    private var manualForwardingSelection = false
    private var diagnosticsVisible = false
    private var metricsRevision = 0L
    private val performance = MutableStateFlow<AnalyzerDiagnostics?>(null)
    internal val diagnostics = performance.asStateFlow()

    val permission get() = scanner.requiredPermission
    val hasPermission get() = scanner.hasPermission

    private var foreground = false
    private var scanRequested = false
    private var retryAt: Long? = null
    private val scanRecovery = ScanRecovery()
    private val scanDiagnostics = ScanDiagnostics(System::currentTimeMillis) { recorder.scan(it.fields()) }

    init {
        viewModelScope.launch {
            val restored = try {
                settingsStore.load { messages.trySend("无法读取已保存的 MQTT 密码，请重新输入") }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                messages.trySend("无法读取本地配置，请检查后重新填写")
                AnalyzerSettings()
            }
            val current = settingsChanges.fold(restored) { result, change -> change(result) }
            mqtt.restoreBroker(current.broker?.let(MqttBroker::parse))
            forwarder.setTopic(current.publishTopic)
            update {
                restoreLastSelectedAddress(current.lastSelectedAddress)
                setHistoryLimit(current.historyLimit)
            }
            savedSettings.value = current
            if (settingsChanges.isNotEmpty()) persist(current)
            settingsChanges.clear()
            resumeForwarding()
        }
        viewModelScope.launch {
            combine(
                mqttConnection.map { it.connected }.distinctUntilChanged(),
                mqttForwarding.map { it.targets }.distinctUntilChanged(),
            ) { connected, targets -> connected to targets }.collect { (connected, targets) ->
                if (connected && targets.addresses.isNotEmpty()) resumeForwarding()
            }
        }
        viewModelScope.launch(Dispatchers.Default) {
            pipeline.run { packet, now ->
                val result = session.process(packet, now / 1_000_000).first
                session.finishLiveProcessing(SystemClock.elapsedRealtime())
                result
            }
        }
        viewModelScope.launch {
            while (isActive) {
                delay(100)
                pipeline.tick {
                    session.tick(SystemClock.elapsedRealtime())
                    if (session.state.screen == Screen.LIVE) {
                        val elapsed = SystemClock.elapsedRealtime()
                        session.publishLive(elapsed, pipeline.queueStats().overflow, rawReceived.get())
                    }
                    publishState()
                }
            }
        }
        viewModelScope.launch {
            while (isActive) {
                delay(500)
                maintainScan(SystemClock.elapsedRealtime())
            }
        }
        viewModelScope.launch {
            while (isActive) {
                val recording = recorder.snapshot()
                if (diagnosticsVisible) {
                    val revision = metricsRevision
                    val scan = scanDiagnostics.snapshot(SystemClock.elapsedRealtime())
                    val connection = mqttConnection.value.status.label
                    val mqttStats = forwarder.sessionStats()
                    val (queueSnapshot, packetSnapshot, mqttLatencies) = withContext(Dispatchers.Default) {
                        Triple(pipeline.queueStats(), metrics.snapshot(SystemClock.elapsedRealtimeNanos()),
                            forwarder.latencySnapshot())
                    }
                    val now = SystemClock.elapsedRealtime()
                    if (revision == metricsRevision) {
                        performance.value = AnalyzerDiagnostics(
                            System.currentTimeMillis(), now, packetSnapshot, queueSnapshot, recording,
                            connection, mqttStats, scan, mqttLatencies,
                        )
                    }
                }
                delay(500)
            }
        }
    }

    fun onForeground() {
        foreground = true
        scanDiagnostics.foreground = true
        if (scanRequested) startScan()
    }

    fun onBackground() {
        foreground = false
        scanDiagnostics.foreground = false
        forwarder.stop()
        scanner.stop()
        sm02Gatt.disconnectAll()
        scanDiagnostics.stopped(SystemClock.elapsedRealtime(), "后台停止扫描")
        update { setScanning(false) }
    }

    fun startScan() {
        scanRequested = true
        val now = SystemClock.elapsedRealtime()
        if (!foreground || scanner.isScanning || retryAt?.let { now < it } == true) return
        val scope = scanScope(state.value) ?: return
        if (scope.isEmpty) return
        if (retryAt != null) scanDiagnostics.restart(now, "扫描失败后重试")
        retryAt = null
        val error = scanner.start(
            scope = scope,
            onPacket = { packet ->
                rawReceived.incrementAndGet()
                metrics.receive(packet)
                scanDiagnostics.packet(packet.callbackElapsedNanos / 1_000_000)
                pipeline.offer(packet, recorder.receive(packet))
                forwarder.offer(packet)
            },
            onFailure = { reason, retryable ->
                scanDiagnostics.failed(SystemClock.elapsedRealtime(), reason)
                scanRequested = retryable
                if (retryable) retryAt = SystemClock.elapsedRealtime() + 30_000L
                forwarder.stop()
                update { setScanning(false, if (retryable) "$reason。30 秒后自动重试" else reason) }
            },
        )
        if (error != null) {
            scanRequested = false
            scanDiagnostics.failed(SystemClock.elapsedRealtime(), error)
        }
        update { setScanning(error == null, error) }
        if (error == null) {
            scanRecovery.started(now)
            scanDiagnostics.started(SystemClock.elapsedRealtime(), scope)
            resumeForwarding()
        }
    }

    fun rescanDiscovery() {
        val now = SystemClock.elapsedRealtime()
        update { refreshDiscovery(now) }
        retryScan()
    }

    fun retryScan() = restartScan("手动重扫")

    private fun restartScan(reason: String) {
        val now = SystemClock.elapsedRealtime()
        scanDiagnostics.restart(now, reason)
        forwarder.stop()
        scanner.stop()
        scanDiagnostics.stopped(now, reason)
        startScan()
    }

    private fun maintainScan(now: Long) {
        if (!foreground || !scanRequested) return
        val snapshot = state.value
        val scope = scanScope(snapshot) ?: return
        if (scope.isEmpty) {
            if (scanner.isScanning || snapshot.scanning) {
                forwarder.stop()
                scanner.stop()
                scanDiagnostics.stopped(now, "未选择扫描类型")
                update { setScanning(false) }
            }
            return
        }
        if (!scanner.isScanning) {
            startScan()
            return
        }
        if (scanner.activeScope != scope) {
            restartScan("扫描范围变更")
            return
        }
        val lastSeen = maxOf(
            scanDiagnostics.lastPacketElapsedMillis ?: 0L,
            (snapshot.devices.asSequence() + snapshot.previousDevices.asSequence())
                .filter { it.type in scope.deviceNames || it.address in scope.addressFilters }
                .maxOfOrNull { it.lastSeenElapsedMillis } ?: 0L,
        )
        scanRecovery.restartReason(now, lastSeen)?.let(::restartScan)
    }

    private fun scanScope(snapshot: AnalyzerState): BleScanScope? {
        val filters = savedSettings.value?.deviceFilters ?: return null
        val target = snapshot.target?.device
        val scope = filters.scanScope(target?.type, target?.address)
        return scope.copy(forwardingAddresses = mqttForwarding.value.targets.addresses
            .filterNot { it == scope.targetAddress }.sorted())
    }

    fun stopScan() {
        scanRequested = false
        retryAt = null
        forwarder.stop()
        scanner.stop()
        scanDiagnostics.stopped(SystemClock.elapsedRealtime(), "手动停止")
        update { setScanning(false) }
    }

    fun onPermissionDenied() {
        scanRequested = false
        retryAt = null
        forwarder.stop()
        scanner.stop()
        scanDiagnostics.stopped(SystemClock.elapsedRealtime(), "扫描权限未授予")
        update { setScanning(false, "扫描权限未授予。可重试，或在应用设置中授权") }
    }

    fun select(address: String) {
        val selectedAt = SystemClock.elapsedRealtime()
        if (!manualForwardingSelection) {
            forwardingApproval = null
            forwarder.stop()
        }
        update {
            val previous = state.target
            select(address, selectedAt)
            if (state.target !== previous) {
                val device = state.target?.device
                viewModelScope.launch {
                    if (!manualForwardingSelection) {
                        forwarder.select(when (device?.type) {
                            "SC02" -> MqttTargets(sc02 = device.address)
                            "SM02" -> MqttTargets(sm02 = device.address)
                            else -> MqttTargets()
                        })
                    }
                    changeSettings { it.copy(lastSelectedAddress = address) }
                }
            }
        }
    }

    fun goTo(screen: Screen) {
        if (screen == Screen.DEVICES && !manualForwardingSelection) {
            forwardingApproval = null
            forwarder.select(MqttTargets())
        }
        update { goTo(screen) }
    }
    fun showDevices() = update { showDevices() }
    internal fun debugDevice(key: LiveDeviceKey) = update { debugDevice(key, SystemClock.elapsedRealtime()) }
    internal fun acknowledgeLiveEvent(key: LiveDeviceKey, id: Long) = update { acknowledgeLiveEvent(key, id) }
    internal fun connectSm02(address: String) {
        if (state.value.liveDevices.any { it.key.type == "SM02" && it.key.address == address }) sm02Gatt.connect(address)
    }
    internal fun disconnectSm02(address: String) = sm02Gatt.disconnect(address)
    internal fun waveformSm02(address: String, enabled: Boolean) = sm02Gatt.waveform(address, enabled)
    internal fun onGattPermissionDenied() { messages.trySend("请允许附近设备权限后再连接 SM02") }
    fun inspect(id: Long?) = update { inspect(id) }
    internal fun changeDeviceFilters(change: (DeviceFilters) -> DeviceFilters) {
        changeSettings { it.copy(deviceFilters = change(it.deviceFilters)) }
    }
    fun setHistoryLimit(limit: Int) {
        update { setHistoryLimit(limit) }
        changeSettings { it.copy(historyLimit = limit) }
    }

    fun prepareMqtt(address: String, username: String, password: String): Boolean {
        if (savedSettings.value == null || mqttForwarding.value.targets.addresses.isEmpty() ||
            mqtt.state.value.active || pendingMqtt != null) return false
        val broker = MqttBroker.parse(address) ?: return false
        changeSettings(saveCredentials = true) { it.copy(broker = broker.address, username = username, password = password) }
        pendingMqtt = MqttRequest(broker, username, password)
        return true
    }

    fun finishMqttConnection(permissionGranted: Boolean) {
        val request = pendingMqtt ?: return
        pendingMqtt = null
        if (!permissionGranted) mqtt.permissionDenied(request.broker)
        else if (mqttForwarding.value.targets.addresses.isNotEmpty()) mqtt.connect(request.broker, request.username, request.password)
    }

    fun disconnectMqtt() {
        forwarder.stop()
        mqtt.disconnect()
    }

    fun setMqttForwarding(enabled: Boolean) {
        forwardingApproval = mqttForwarding.value.targets.takeIf { enabled && it.addresses.isNotEmpty() }
        changeSettings { it.copy(autoForward = enabled) }
        if (enabled) resumeForwarding() else forwarder.stop()
    }

    private fun resumeForwarding() {
        val approved = forwardingApproval
        if (approved != null && foreground && scanner.activeScope?.addressFilters?.containsAll(approved.addresses) == true) {
            forwarder.setEnabled(true, approved)
        }
    }

    internal fun selectMqttDevice(type: String, address: String?) {
        val snapshot = state.value
        val current = mqttForwarding.value.targets
        if (address != null && snapshot.target?.device?.let { it.type == type && it.address == address } != true &&
            (snapshot.devices + snapshot.previousDevices).none { it.type == type && it.address == address }) return
        val targets = when (type) {
            "SC02" -> current.copy(sc02 = address).takeIf { address == null || address != current.sm02 }
            "SM02" -> current.copy(sm02 = address).takeIf { address == null || address != current.sc02 }
            else -> null
        } ?: return
        manualForwardingSelection = true
        if (targets == current) return
        forwardingApproval = null
        forwarder.select(targets)
        changeSettings { it.copy(autoForward = false) }
        maintainScan(SystemClock.elapsedRealtime())
    }

    internal fun saveMqttPublishTopic(input: String): String? {
        val error = forwarder.setTopic(input)
        if (error == null) {
            val topic = mqttPublishTopic.value
            changeSettings { it.copy(publishTopic = topic) }
        }
        return error
    }

    private fun changeSettings(saveCredentials: Boolean = false, change: (AnalyzerSettings) -> AnalyzerSettings) {
        val previous = savedSettings.value
        if (previous == null) {
            settingsChanges += change
        } else {
            val current = change(previous)
            savedSettings.value = current
            persist(current, saveCredentials)
        }
    }

    private fun persist(settings: AnalyzerSettings, saveCredentials: Boolean = false) {
        settingsStore.save(settings, saveCredentials) { messages.trySend("配置未能写入 SQLite，请重试") }
    }

    fun prepareExport(format: ExportFormat): String? {
        val history = state.value.target?.history?.takeIf { it.isNotEmpty() } ?: return null
        exportSnapshot = history
        val address = history.first().advertisement.address.replace(":", "")
        return "${history.first().deviceType}_${address}_${System.currentTimeMillis()}.${format.extension}"
    }

    fun finishExport(uri: Uri?, format: ExportFormat) {
        val packets = exportSnapshot
        exportSnapshot = null
        if (uri == null) return
        if (packets == null) {
            messages.trySend("导出会话已结束，请重新导出")
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val resolver = getApplication<Application>().contentResolver
            try {
                val output = resolver.openOutputStream(uri, "wt") ?: throw IOException("无法打开目标文件")
                output.bufferedWriter(Charsets.UTF_8).use { PacketExport.write(it, packets, format) }
                messages.send("已导出 ${packets.size} 条广播")
            } catch (error: IOException) {
                messages.send("导出失败：${error.localizedMessage ?: "无法写入文件"}")
            } catch (_: SecurityException) {
                messages.send("导出失败：系统拒绝访问目标文件")
            }
        }
    }

    internal fun startRecording() {
        if (!recorder.start()) return
        resetMetrics()
        val scanning = scanDiagnostics.snapshot(SystemClock.elapsedRealtime())
        recorder.scan(mapOf("event" to "RECORDING_START", "foreground" to scanning.foreground,
            "running" to scanning.running, "segment" to scanning.segments) + scanner.activeScope?.fields().orEmpty())
    }

    internal fun stopRecording() = recorder.stop()

    internal fun showDiagnostics(visible: Boolean) {
        diagnosticsVisible = visible
    }

    internal fun resetMetrics() {
        metricsRevision++
        metrics.reset(SystemClock.elapsedRealtimeNanos())
        pipeline.resetStats()
        performance.value = null
    }

    internal fun prepareDiagnosticsExport(): String? {
        val snapshot = performance.value ?: return null
        diagnosticsExport = snapshot
        return "ble-diagnostics-${snapshot.capturedAtMillis}.json"
    }

    internal fun finishDiagnosticsExport(uri: Uri?) {
        val snapshot = diagnosticsExport
        diagnosticsExport = null
        if (uri == null || snapshot == null) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val output = getApplication<Application>().contentResolver.openOutputStream(uri, "wt")
                    ?: throw IOException("无法打开目标文件")
                output.bufferedWriter(Charsets.UTF_8).use {
                    GsonBuilder().setPrettyPrinting().serializeNulls().create().toJson(snapshot, it)
                }
                messages.send("已导出性能诊断")
            } catch (error: IOException) {
                messages.send("诊断导出失败：${error.localizedMessage ?: "无法写入文件"}")
            } catch (_: SecurityException) {
                messages.send("诊断导出失败：系统拒绝访问目标文件")
            }
        }
    }

    internal fun prepareRecordingExport(recording: SavedRecording): String {
        recordingExport = recording
        return "ble-${recording.id}.jsonl"
    }

    internal fun deleteRecording(recording: SavedRecording) {
        viewModelScope.launch {
            messages.send(if (recorder.delete(recording)) "已删除本地录制" else "无法删除本地录制")
        }
    }

    internal fun finishRecordingExport(uri: Uri?) {
        val recording = recordingExport
        recordingExport = null
        if (uri == null || recording == null) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val output = getApplication<Application>().contentResolver.openOutputStream(uri, "wt")
                    ?: throw IOException("无法打开目标文件")
                output.bufferedWriter(Charsets.UTF_8).use { recorder.export(recording, it) }
                messages.send("已导出原始广播录制")
            } catch (error: IOException) {
                messages.send("录制导出失败：${error.localizedMessage ?: "无法写入文件"}")
            } catch (_: SecurityException) {
                messages.send("录制导出失败：系统拒绝访问目标文件")
            }
        }
    }

    private fun update(action: ScanSession.() -> Unit) {
        viewModelScope.launch {
            pipeline.control {
                action(session)
                session.publishLive(SystemClock.elapsedRealtime(), pipeline.queueStats().overflow, rawReceived.get())
                publishState()
            }
        }
    }

    private fun publishState() {
        val next = session.state
        val previous = mutableState.value
        val latest = next.target?.live
        mutableState.value = next
        if (next.screen == Screen.LIVE) {
            val now = SystemClock.elapsedRealtimeNanos()
            next.liveDevices.forEach {
                if (it.reception == BroadcastReception.RECEIVING && publishedLive.put(it.key, it.latest) !== it.latest) {
                    metrics.publishedToUi(it.latest, now)
                }
            }
        } else if (latest != null && next.screen == Screen.DEBUG && latest.id != previous.target?.live?.id) {
            metrics.publishedToUi(latest.advertisement, SystemClock.elapsedRealtimeNanos())
        }
    }

    override fun onCleared() {
        forwarder.stop()
        scanner.stop()
        sm02Gatt.close()
        mqtt.close()
        pipeline.close()
        recorder.close()
    }
}
