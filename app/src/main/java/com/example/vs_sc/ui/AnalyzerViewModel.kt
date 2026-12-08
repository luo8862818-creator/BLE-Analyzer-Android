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
import com.example.vs_sc.domain.CapturedPacket
import com.example.vs_sc.domain.ScanSession
import com.example.vs_sc.domain.Screen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException

class AnalyzerViewModel(application: Application) : AndroidViewModel(application) {
    private class MqttRequest(val broker: MqttBroker, val username: String, val password: String)

    private val scanner = BleScanner(application)
    private val session = ScanSession()
    private val mqttPreferences = application.getSharedPreferences("mqtt", Application.MODE_PRIVATE)
    private val mqtt = MqttClientManager(
        viewModelScope, mqttPreferences.getString("broker", null)?.let(MqttBroker::parse),
    )
    internal val mqttConnection = mqtt.state
    private val forwarder = MqttForwarder(
        viewModelScope, mqtt, mqttPreferences.getString("publishTopic", null), SystemClock::elapsedRealtime,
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
    private var scanStartedAt = 0L
    private var retriedSince: Long? = null

    init {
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
                retrySilentTarget(now)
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
        if (!foreground || scanner.isScanning) return
        scanStartedAt = SystemClock.elapsedRealtime()
        val error = scanner.start(
            onPacket = { packet ->
                update { receive(packet, SystemClock.elapsedRealtime())?.let(forwarder::offer) }
            },
            onFailure = { reason ->
                scanRequested = false
                forwarder.stop()
                update { setScanning(false, reason) }
            },
        )
        if (error != null) scanRequested = false
        update { setScanning(error == null, error) }
    }

    fun refreshDiscovery() {
        val now = SystemClock.elapsedRealtime()
        update { refreshDiscovery(now) }
    }

    fun retryScan() {
        val resumeForwarding = mqttForwarding.value.enabled
        forwarder.stop()
        scanner.stop()
        update { setScanning(false) }
        startScan()
        if (resumeForwarding) setMqttForwarding(true)
    }

    private fun retrySilentTarget(now: Long) {
        if (!foreground || !scanner.isScanning) return
        val target = state.value.target ?: return
        val lastSeen = target.latest?.advertisement?.receivedAtElapsedMillis ?: target.selectedAtElapsedMillis
        if (retriedSince == lastSeen || now - maxOf(lastSeen, scanStartedAt) < 15_000L) return
        // One restart per outage avoids looping while the sensor is out of range or powered off.
        retriedSince = lastSeen
        retryScan()
    }

    fun stopScan() {
        scanRequested = false
        forwarder.stop()
        scanner.stop()
        update { setScanning(false) }
    }

    fun onPermissionDenied() {
        scanRequested = false
        forwarder.stop()
        update { setScanning(false, "扫描权限未授予。可重试，或在应用设置中授权") }
    }

    fun select(address: String) {
        val selectedAt = SystemClock.elapsedRealtime()
        forwarder.stop()
        update {
            val previous = state.target
            select(address, selectedAt)
            if (state.target !== previous) forwarder.select(state.target?.device?.address)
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
    fun setHistoryLimit(limit: Int) = update { setHistoryLimit(limit) }

    fun prepareMqtt(address: String, username: String, password: String): Boolean {
        if (state.value.target == null || mqtt.state.value.active || pendingMqtt != null) return false
        val broker = MqttBroker.parse(address) ?: return false
        mqttPreferences.edit().putString("broker", broker.address).apply()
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
        forwarder.setEnabled(enabled && foreground && scanner.isScanning, state.value.target?.device?.address)
    }

    internal fun saveMqttPublishTopic(input: String): String? {
        val error = forwarder.setTopic(input)
        if (error == null) mqttPreferences.edit().putString("publishTopic", mqttPublishTopic.value).apply()
        return error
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
