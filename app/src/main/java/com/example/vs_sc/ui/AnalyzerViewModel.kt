package com.example.vs_sc.ui

import android.app.Application
import android.net.Uri
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.vs_sc.data.ble.BleScanner
import com.example.vs_sc.data.history.ExportFormat
import com.example.vs_sc.data.history.PacketExport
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
    private val scanner = BleScanner(application)
    private val session = ScanSession()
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
        scanner.stop()
        update { setScanning(false) }
    }

    fun startScan() {
        scanRequested = true
        if (!foreground || scanner.isScanning) return
        scanStartedAt = SystemClock.elapsedRealtime()
        val error = scanner.start(
            onPacket = { packet -> update { receive(packet, SystemClock.elapsedRealtime()) } },
            onFailure = { reason ->
                scanRequested = false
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
        scanner.stop()
        update { setScanning(false) }
        startScan()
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
        scanner.stop()
        update { setScanning(false) }
    }

    fun onPermissionDenied() {
        scanRequested = false
        update { setScanning(false, "扫描权限未授予。可重试，或在应用设置中授权") }
    }

    fun select(address: String) {
        val selectedAt = SystemClock.elapsedRealtime()
        update { select(address, selectedAt) }
    }

    fun goTo(screen: Screen) = update { goTo(screen) }
    fun inspect(id: Long?) = update { inspect(id) }
    fun setHistoryLimit(limit: Int) = update { setHistoryLimit(limit) }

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
        scanner.stop()
        updates.close()
    }
}
