package com.example.vs_sc.ui

import android.app.Application
import android.net.Uri
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.vs_sc.data.ble.BleScanner
import com.example.vs_sc.data.history.ExportFormat
import com.example.vs_sc.data.history.PacketExport
import com.example.vs_sc.data.mqtt.MqttBroker
import com.example.vs_sc.data.mqtt.MqttClientManager
import com.example.vs_sc.data.mqtt.MqttForwarder
import com.example.vs_sc.data.settings.AnalyzerSettings
import com.example.vs_sc.data.settings.AnalyzerSettingsStore
import com.example.vs_sc.data.settings.DeviceFilters
import com.example.vs_sc.domain.CapturedPacket
import com.example.vs_sc.domain.ScanRecovery
import com.example.vs_sc.domain.ScanSession
import com.example.vs_sc.domain.Screen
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
import java.io.IOException

class AnalyzerViewModel(application: Application) : AndroidViewModel(application) {
    private class MqttRequest(val broker: MqttBroker, val username: String, val password: String)

    private val scanner = BleScanner(application)
    private val session = ScanSession()
    private val settingsStore = AnalyzerSettingsStore.get(application)
    private val savedSettings = MutableStateFlow<AnalyzerSettings?>(null)
    internal val settings = savedSettings.asStateFlow()
    private val settingsChanges = mutableListOf<(AnalyzerSettings) -> AnalyzerSettings>()
    private val mqtt = MqttClientManager(viewModelScope, null)
    internal val mqttConnection = mqtt.state
    private val forwarder = MqttForwarder(
        viewModelScope, mqtt, elapsedMillis = SystemClock::elapsedRealtime,
    )
    internal val mqttForwarding = forwarder.state
    internal val mqttPublishTopic = forwarder.topic
    private var pendingMqtt: MqttRequest? = null
    private val updates = Channel<ScanSession.() -> Unit>(Channel.UNLIMITED)
    private val mutableState = MutableStateFlow(session.state)
    val state = mutableState.asStateFlow()
    private val messages = Channel<String>(Channel.BUFFERED)
    val notifications = messages.receiveAsFlow()
    private var exportSnapshot: List<CapturedPacket>? = null

    val permission get() = scanner.requiredPermission
    val hasPermission get() = scanner.hasPermission

    private var foreground = false
    private var scanRequested = false
    private var retryAt: Long? = null
    private val scanRecovery = ScanRecovery()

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
                mqttForwarding.map { it.address }.distinctUntilChanged(),
            ) { connected, address -> connected to address }.collect { (connected, address) ->
                if (connected && address != null) resumeForwarding()
            }
        }
        viewModelScope.launch(Dispatchers.Default) {
            for (update in updates) {
                session.update()
                mutableState.value = session.state
            }
        }
        viewModelScope.launch {
            while (isActive) {
                delay(750)
                val now = SystemClock.elapsedRealtime()
                update { tick(now) }
                maintainScan(now)
            }
        }
    }

    fun onForeground() {
        foreground = true
        if (scanRequested) startScan()
    }

    fun onBackground() {
        foreground = false
        forwarder.stop()
        scanner.stop()
        update { setScanning(false) }
    }

    fun startScan() {
        scanRequested = true
        val now = SystemClock.elapsedRealtime()
        if (!foreground || scanner.isScanning || retryAt?.let { now < it } == true) return
        retryAt = null
        val error = scanner.start(
            onPacket = { packet ->
                forwarder.offer(packet)
                update { receive(packet, SystemClock.elapsedRealtime()) }
            },
            onFailure = { reason, retryable ->
                scanRequested = retryable
                if (retryable) retryAt = SystemClock.elapsedRealtime() + 30_000L
                forwarder.stop()
                update { setScanning(false, if (retryable) "$reason。30 秒后自动重试" else reason) }
            },
        )
        if (error != null) scanRequested = false
        update { setScanning(error == null, error) }
        if (error == null) {
            scanRecovery.started(now)
            resumeForwarding()
        }
    }

    fun rescanDiscovery() {
        val now = SystemClock.elapsedRealtime()
        update { refreshDiscovery(now) }
        retryScan()
    }

    fun retryScan() {
        forwarder.stop()
        scanner.stop()
        startScan()
    }

    private fun maintainScan(now: Long) {
        if (!foreground || !scanRequested) return
        if (!scanner.isScanning) {
            if (retryAt?.let { now >= it } == true) startScan()
            return
        }
        val snapshot = state.value
        val target = snapshot.target?.takeUnless { snapshot.screen == Screen.DEVICES }
        val lastSeen = if (target != null) {
            target.latest?.advertisement?.receivedAtElapsedMillis ?: target.selectedAtElapsedMillis
        } else {
            (snapshot.devices.asSequence() + snapshot.previousDevices.asSequence())
                .filter { it.type == "SC02" }
                .maxOfOrNull { it.lastSeenElapsedMillis } ?: 0L
        }
        if (scanRecovery.shouldRestart(now, lastSeen)) retryScan()
    }

    fun stopScan() {
        scanRequested = false
        retryAt = null
        forwarder.stop()
        scanner.stop()
        update { setScanning(false) }
    }

    fun onPermissionDenied() {
        scanRequested = false
        retryAt = null
        forwarder.stop()
        update { setScanning(false, "扫描权限未授予。可重试，或在应用设置中授权") }
    }

    fun select(address: String) {
        val selectedAt = SystemClock.elapsedRealtime()
        forwarder.stop()
        // A device selection is a new forwarding session. Require the user to
        // explicitly enable MQTT forwarding again for the newly selected device.
        changeSettings { it.copy(lastSelectedAddress = address, autoForward = false) }
        update {
            val previous = state.target
            select(address, selectedAt)
            if (state.target !== previous) {
                forwarder.select(state.target?.device?.address)
            }
        }
    }

    fun goTo(screen: Screen) {
        if (screen == Screen.DEVICES) forwarder.stop()
        update {
            val hadTarget = state.target != null
            goTo(screen)
            if (hadTarget && state.target == null) forwarder.select(null)
        }
    }
    fun showDevices() = update { showDevices() }
    fun inspect(id: Long?) = update { inspect(id) }
    internal fun changeDeviceFilters(change: (DeviceFilters) -> DeviceFilters) {
        changeSettings { it.copy(deviceFilters = change(it.deviceFilters)) }
    }
    fun setHistoryLimit(limit: Int) {
        update { setHistoryLimit(limit) }
        changeSettings { it.copy(historyLimit = limit) }
    }

    fun prepareMqtt(address: String, username: String, password: String): Boolean {
        if (savedSettings.value == null || state.value.target == null || mqtt.state.value.active || pendingMqtt != null) return false
        val broker = MqttBroker.parse(address) ?: return false
        changeSettings(saveCredentials = true) { it.copy(broker = broker.address, username = username, password = password) }
        pendingMqtt = MqttRequest(broker, username, password)
        return true
    }

    fun finishMqttConnection(permissionGranted: Boolean) {
        val request = pendingMqtt ?: return
        pendingMqtt = null
        if (!permissionGranted) mqtt.permissionDenied(request.broker)
        else if (state.value.target != null) mqtt.connect(request.broker, request.username, request.password)
    }

    fun disconnectMqtt() {
        forwarder.stop()
        mqtt.disconnect()
    }

    fun setMqttForwarding(enabled: Boolean) {
        changeSettings { it.copy(autoForward = enabled) }
        if (enabled) resumeForwarding() else forwarder.stop()
    }

    private fun resumeForwarding() {
        if (savedSettings.value?.autoForward == true && foreground && scanner.isScanning) {
            forwarder.setEnabled(true, mqttForwarding.value.address)
        }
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

    private fun update(action: ScanSession.() -> Unit) {
        updates.trySend(action)
    }

    override fun onCleared() {
        forwarder.stop()
        scanner.stop()
        mqtt.close()
        updates.close()
    }
}
