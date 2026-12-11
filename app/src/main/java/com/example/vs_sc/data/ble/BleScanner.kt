package com.example.vs_sc.data.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat

internal class BleScanner(private val context: Context) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var sequence = 0L
    val requiredPermission: String
        get() = when {
            Build.VERSION.SDK_INT >= 31 -> Manifest.permission.BLUETOOTH_SCAN
            Build.VERSION.SDK_INT >= 29 -> Manifest.permission.ACCESS_FINE_LOCATION
            else -> Manifest.permission.ACCESS_COARSE_LOCATION
        }

    val hasPermission: Boolean
        get() = ContextCompat.checkSelfPermission(context, requiredPermission) == PackageManager.PERMISSION_GRANTED

    private var activeScan: BluetoothLeScanner? = null
    private var activeCallback: ScanCallback? = null
    private var stateReceiver: BroadcastReceiver? = null
    val isScanning: Boolean get() = activeCallback != null
    var activeScope: BleScanScope? = null
        private set

    @SuppressLint("MissingPermission")
    fun start(
        scope: BleScanScope,
        onPacket: (Advertisement) -> Unit,
        onFailure: (reason: String, retryable: Boolean) -> Unit,
    ): String? {
        if (activeCallback != null) return null
        if (scope.isEmpty) return "请选择扫描类型或要监控的设备"
        if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) {
            return "此手机不支持 BLE 扫描"
        }
        if (!hasPermission) return "扫描权限未授予。请在系统设置中允许所需权限后重试"
        if (Build.VERSION.SDK_INT < 31) {
            val location = context.getSystemService(LocationManager::class.java)
            if (location != null && !LocationManagerCompat.isLocationEnabled(location)) {
                return "请开启系统定位服务后再扫描"
            }
        }
        try {
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
                ?: return "未找到蓝牙适配器"
            if (!adapter.isEnabled) return "蓝牙未开启。请在系统设置中开启蓝牙"
            val scanner = adapter.bluetoothLeScanner ?: return "BLE 扫描器暂不可用，请重试"
            val callback = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) = deliver(result)

                override fun onBatchScanResults(results: List<ScanResult>) {
                    results.forEach(::deliver)
                }

                override fun onScanFailed(errorCode: Int) { mainHandler.post {
                    if (activeCallback !== this) return@post
                    stop()
                    val reason = when (errorCode) {
                        SCAN_FAILED_ALREADY_STARTED -> "同一扫描已启动"
                        SCAN_FAILED_APPLICATION_REGISTRATION_FAILED -> "应用注册失败"
                        SCAN_FAILED_INTERNAL_ERROR -> "蓝牙内部错误"
                        SCAN_FAILED_FEATURE_UNSUPPORTED -> "系统不支持当前扫描方式"
                        SCAN_FAILED_OUT_OF_HARDWARE_RESOURCES -> "蓝牙硬件资源不足"
                        SCAN_FAILED_SCANNING_TOO_FREQUENTLY -> "扫描启动过于频繁，请稍后重试"
                        else -> "系统返回未知错误"
                    }
                    onFailure("扫描失败（$errorCode）：$reason", errorCode in setOf(
                        SCAN_FAILED_ALREADY_STARTED,
                        SCAN_FAILED_APPLICATION_REGISTRATION_FAILED,
                        SCAN_FAILED_INTERNAL_ERROR,
                        SCAN_FAILED_OUT_OF_HARDWARE_RESOURCES,
                        SCAN_FAILED_SCANNING_TOO_FREQUENTLY,
                    ))
                } }

                private fun deliver(result: ScanResult) {
                    val callbackNanos = SystemClock.elapsedRealtimeNanos()
                    if (activeCallback !== this) return
                    val wall = System.currentTimeMillis()
                    val scanNanos = result.timestampNanos
                    val seen = scanNanos.takeIf { it in 1..callbackNanos } ?: callbackNanos
                    val record = result.scanRecord
                    onPacket(
                        Advertisement(
                            result.device.address, result.rssi, wall - (callbackNanos - seen) / 1_000_000,
                            seen / 1_000_000, record?.bytes ?: byteArrayOf(), ++sequence, record?.deviceName,
                            scanNanos, callbackNanos, wall,
                        ),
                    )
                }
            }
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (activeCallback !== callback || intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
                    if (!adapter.isEnabled) {
                        stop()
                        onFailure("蓝牙已关闭。请开启蓝牙后重新扫描", false)
                    }
                }
            }

            ContextCompat.registerReceiver(
                context, receiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED,
            )
            stateReceiver = receiver
            activeScan = scanner
            activeCallback = callback
            activeScope = scope
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
                .setReportDelay(0)
                .build()
            scanner.startScan(scope.androidFilters(), settings, callback)
        } catch (_: SecurityException) {
            stop()
            return "系统拒绝蓝牙扫描权限。请检查应用权限后重试"
        } catch (_: IllegalStateException) {
            stop()
            return "蓝牙状态已变化，无法启动扫描。请检查蓝牙后重试"
        } catch (_: IllegalArgumentException) {
            stop()
            return "扫描过滤条件无效，请检查设备地址和扫描类型"
        }
        return null
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        val callback = activeCallback
        val scanner = activeScan
        activeCallback = null
        activeScan = null
        activeScope = null
        stateReceiver?.let(context::unregisterReceiver)
        stateReceiver = null
        if (callback != null) {
            try {
                scanner?.stopScan(callback)
            } catch (_: SecurityException) {
                // The OS may revoke the permission before the foreground session ends.
            } catch (_: IllegalStateException) {
                // The adapter may already be off.
            }
        }
    }
}

internal fun BleScanScope.androidFilters(): List<ScanFilter> = buildList {
    deviceNames.forEach { name -> add(ScanFilter.Builder().setDeviceName(name).build()) }
    // The selected device may send telemetry or alarms without a local name in the packet.
    addressFilters.forEach { address -> add(ScanFilter.Builder().setDeviceAddress(address).build()) }
    // SC02 alarm service data can be received without first selecting its MAC.
    if ("SC02" in deviceNames) add(ScanFilter.Builder().setServiceData(SC02_ALARM_UUID, byteArrayOf()).build())
}

private val SC02_ALARM_UUID = ParcelUuid.fromString("00004353-0000-1000-8000-00805f9b34fb")
