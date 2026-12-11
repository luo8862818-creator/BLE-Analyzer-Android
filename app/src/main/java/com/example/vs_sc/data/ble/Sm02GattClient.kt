package com.example.vs_sc.data.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import com.example.vs_sc.data.protocol.Sm02Series
import com.example.vs_sc.data.protocol.Sm02StreamDecoder
import com.example.vs_sc.data.protocol.Sm02StreamPacket
import com.example.vs_sc.domain.GattState
import com.example.vs_sc.domain.Sm02Stream
import com.example.vs_sc.domain.Sm02StreamSnapshot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

@SuppressLint("MissingPermission")
internal class Sm02GattClient(private val context: Context) {
    private enum class Phase { CONNECT, MTU, DISCOVERY, SUBSCRIBE, INFO, READY }

    private class Connection(val address: String, val stream: Sm02Stream) {
        var gatt: BluetoothGatt? = null
        var rx: BluetoothGattCharacteristic? = null
        var phase = Phase.CONNECT
        var pendingWaveform: Boolean? = null
        var waveformWriteId = 0
        var infoWriteFinished = false
        var infoReceived = false
    }

    private val thread = HandlerThread("SM02 GATT").apply { start() }
    private val worker = Handler(thread.looper)
    private val connections = mutableMapOf<String, Connection>()
    private val streams = mutableMapOf<String, Sm02Stream>()
    private val changed = mutableSetOf<String>()
    private var publishQueued = false
    private val mutableState = MutableStateFlow<Map<String, Sm02StreamSnapshot>>(emptyMap())
    val state = mutableState.asStateFlow()

    @Suppress("DEPRECATION")
    fun connect(address: String) {
        worker.post {
            if (connections.containsKey(address)) return@post
            val stream = streams.getOrPut(address) { Sm02Stream() }
            stream.resetSession()
            stream.state = GattState.CONNECTING
            stream.error = null
            val connection = Connection(address, stream)
            connections[address] = connection
            publish(address)
            checked(connection) {
                val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
                val device = adapter?.getRemoteDevice(address)
                if (device == null) {
                    finish(connection, "蓝牙适配器不可用")
                    return@checked
                }
                val callback = callback(connection)
                connection.gatt = if (Build.VERSION.SDK_INT >= 26) {
                    device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE,
                        BluetoothDevice.PHY_LE_1M_MASK, worker)
                } else {
                    device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
                }
                if (connection.gatt == null) finish(connection, "无法创建 GATT 连接")
                else worker.postDelayed({ if (isCurrent(connection) && connection.phase != Phase.READY) {
                    finish(connection, "GATT 连接或设备信息响应超时")
                } }, 18_000L)
            }
        }
    }

    fun waveform(address: String, enabled: Boolean) {
        worker.post {
            val connection = connections[address] ?: return@post
            if (connection.phase != Phase.READY || connection.pendingWaveform != null ||
                connection.stream.waveformEnabled == enabled
            ) return@post
            checked(connection) {
                connection.pendingWaveform = enabled
                val writeId = ++connection.waveformWriteId
                if (!write(connection, Sm02StreamDecoder.setWaveform(enabled))) {
                    waveformWritten(connection, false)
                } else {
                    worker.postDelayed({
                        if (isCurrent(connection) && connection.waveformWriteId == writeId &&
                            connection.pendingWaveform != null
                        ) {
                            finish(connection, "波形开关写入超时")
                        }
                    }, 4_000L)
                }
            }
        }
    }

    fun disconnect(address: String) {
        worker.post { connections[address]?.let { finish(it) } }
    }

    fun disconnectAll() {
        worker.post { connections.values.toList().forEach { finish(it) } }
    }

    fun close() {
        worker.post {
            connections.values.toList().forEach { finish(it) }
            thread.quitSafely()
        }
    }

    private fun callback(connection: Connection) = object : BluetoothGattCallback() {
        private fun dispatch(gatt: BluetoothGatt, action: () -> Unit) {
            val task = Runnable {
                if (isCurrent(connection) && connection.gatt === gatt) checked(connection, action)
            }
            if (Looper.myLooper() === thread.looper) task.run() else worker.post(task)
        }

        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) = dispatch(gatt) {
            when {
                status != BluetoothGatt.GATT_SUCCESS -> finish(connection, "GATT 连接中断（$status）")
                newState == BluetoothProfile.STATE_DISCONNECTED -> finish(connection)
                newState == BluetoothProfile.STATE_CONNECTED && connection.phase == Phase.CONNECT -> {
                    connection.phase = Phase.MTU
                    connection.stream.state = GattState.INITIALIZING
                    publish(connection.address)
                    if (!gatt.requestMtu(247)) discover(connection, gatt)
                    else worker.postDelayed({
                        if (isCurrent(connection) && connection.phase == Phase.MTU) {
                            checked(connection) { discover(connection, gatt) }
                        }
                    }, 3_000L)
                }
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) = dispatch(gatt) {
            if (connection.phase == Phase.MTU) discover(connection, gatt)
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) = dispatch(gatt) {
            if (connection.phase != Phase.DISCOVERY) return@dispatch
            val service = gatt.getService(SERVICE)
            val rx = service?.getCharacteristic(RX)
            val tx = service?.getCharacteristic(TX)
            val cccd = tx?.getDescriptor(CCCD)
            if (status != BluetoothGatt.GATT_SUCCESS || rx == null || tx == null || cccd == null) {
                finish(connection, "未找到 SM02 的 BCG 服务或通知特征")
                return@dispatch
            }
            connection.rx = rx
            connection.phase = Phase.SUBSCRIBE
            if (!gatt.setCharacteristicNotification(tx, true) || !subscribe(gatt, cccd)) {
                finish(connection, "无法订阅 SM02 通知")
            }
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) = dispatch(gatt) {
            if (connection.phase != Phase.SUBSCRIBE || descriptor.uuid != CCCD) return@dispatch
            connection.phase = Phase.INFO
            if (status != BluetoothGatt.GATT_SUCCESS || !write(connection, Sm02StreamDecoder.requestInfo())) {
                finish(connection, "无法请求 SM02 设备信息")
            }
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) =
            dispatch(gatt) {
                if (characteristic.uuid != RX) return@dispatch
                val success = status == BluetoothGatt.GATT_SUCCESS
                if (connection.pendingWaveform != null) waveformWritten(connection, success)
                else if (connection.phase == Phase.INFO) {
                    if (!success) finish(connection, "设备信息命令写入失败")
                    else {
                        connection.infoWriteFinished = true
                        readyWhenInitialized(connection)
                    }
                }
            }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            if (characteristic.uuid == TX) notify(gatt, value)
        }

        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < 33 && characteristic.uuid == TX) {
                characteristic.value?.copyOf()?.let { notify(gatt, it) }
            }
        }

        private fun notify(gatt: BluetoothGatt, value: ByteArray) {
            val elapsed = SystemClock.elapsedRealtime()
            val wall = System.currentTimeMillis()
            dispatch(gatt) { receive(connection, value, elapsed, wall) }
        }
    }

    private fun receive(connection: Connection, bytes: ByteArray, elapsed: Long, wall: Long) {
        val decoded = Sm02StreamDecoder.decode(bytes)
        val info = when (decoded) {
            is Sm02StreamPacket.DeviceInfo -> decoded
            is Sm02StreamPacket.WorkResponse -> if (decoded.code == 1) Sm02StreamDecoder.deviceInfo(decoded.data) else null
            else -> null
        }
        if (info != null && connection.phase == Phase.INFO) {
            // V1.0.5 uses 0x00 in the stream section and 0x01 in the device-info table.
            if (info.protocol !in 0..1) {
                finish(connection, "不支持的 SM02 连接协议 0x${info.protocol.toString(16)}")
                return
            }
            connection.infoReceived = true
            connection.stream.accept(info, elapsed, wall)
            readyWhenInitialized(connection)
            return
        }
        if (connection.phase == Phase.READY) {
            if (decoded is Sm02StreamPacket.Samples && !connection.stream.waveformEnabled &&
                decoded.series in displayedSeries
            ) return
            connection.stream.accept(info ?: decoded, elapsed, wall)
            publish(connection.address)
        } else if (decoded is Sm02StreamPacket.Rejected) {
            connection.stream.accept(decoded, elapsed, wall)
            publish(connection.address)
        }
    }

    private fun readyWhenInitialized(connection: Connection) {
        if (!connection.infoReceived || !connection.infoWriteFinished) return
        connection.phase = Phase.READY
        connection.stream.state = GattState.READY
        publish(connection.address)
    }

    private fun waveformWritten(connection: Connection, success: Boolean) {
        val enabled = connection.pendingWaveform ?: return
        connection.pendingWaveform = null
        if (success) {
            connection.stream.setWaveform(enabled)
            connection.stream.error = null
        } else connection.stream.error = "波形开关写入失败，请重试"
        publish(connection.address)
    }

    private fun discover(connection: Connection, gatt: BluetoothGatt) {
        connection.phase = Phase.DISCOVERY
        if (!gatt.discoverServices()) finish(connection, "无法发现 GATT 服务")
    }

    @Suppress("DEPRECATION")
    private fun subscribe(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor): Boolean {
        val value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        return if (Build.VERSION.SDK_INT >= 33) {
            gatt.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
        } else {
            descriptor.value = value
            gatt.writeDescriptor(descriptor)
        }
    }

    @Suppress("DEPRECATION")
    private fun write(connection: Connection, value: ByteArray): Boolean {
        val gatt = connection.gatt ?: return false
        val rx = connection.rx ?: return false
        val writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        return if (Build.VERSION.SDK_INT >= 33) {
            gatt.writeCharacteristic(rx, value, writeType) == BluetoothStatusCodes.SUCCESS
        } else {
            rx.writeType = writeType
            rx.value = value
            gatt.writeCharacteristic(rx)
        }
    }

    private fun checked(connection: Connection, action: () -> Unit) {
        try {
            action()
        } catch (_: SecurityException) {
            finish(connection, "系统拒绝蓝牙连接权限")
        } catch (_: IllegalStateException) {
            finish(connection, "蓝牙状态已变化")
        } catch (_: IllegalArgumentException) {
            finish(connection, "蓝牙地址或连接参数无效")
        }
    }

    private fun isCurrent(connection: Connection) = connections[connection.address] === connection

    private fun finish(connection: Connection, error: String? = null) {
        if (!isCurrent(connection)) return
        connections.remove(connection.address)
        val gatt = connection.gatt
        connection.gatt = null
        runCatching { gatt?.disconnect() }
        runCatching { gatt?.close() }
        connection.stream.state = GattState.DISCONNECTED
        connection.stream.setWaveform(false)
        connection.stream.error = error
        publish(connection.address)
    }

    private fun publish(address: String) {
        changed.add(address)
        if (publishQueued) return
        publishQueued = true
        worker.postDelayed({
            val next = mutableState.value.toMutableMap()
            changed.forEach { next[it] = streams.getValue(it).snapshot() }
            changed.clear()
            publishQueued = false
            mutableState.value = next
        }, 100L)
    }

    private companion object {
        val SERVICE = UUID.fromString("07830001-8535-b5a0-7140-a304d2495cb7")
        val RX = UUID.fromString("07830002-8535-b5a0-7140-a304d2495cb7")
        val TX = UUID.fromString("07830003-8535-b5a0-7140-a304d2495cb7")
        val CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        val displayedSeries = setOf(Sm02Series.HEART, Sm02Series.BREATHING)
    }
}
