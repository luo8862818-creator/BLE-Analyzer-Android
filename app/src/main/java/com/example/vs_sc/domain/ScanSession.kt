package com.example.vs_sc.domain

import com.example.vs_sc.data.ble.AdStructureParser
import com.example.vs_sc.data.ble.Advertisement
import com.example.vs_sc.data.ble.hex
import com.example.vs_sc.data.ble.unsigned
import com.example.vs_sc.data.protocol.BroadcastFormat
import com.example.vs_sc.data.protocol.PacketStatus
import com.example.vs_sc.data.protocol.ProtocolDecoder
import com.example.vs_sc.data.protocol.ProtocolResult
import com.example.vs_sc.data.protocol.Sc02Decoder
import com.example.vs_sc.data.protocol.Sm02Decoder
import com.example.vs_sc.data.protocol.manufacturers

internal const val BROADCAST_TIMEOUT_MS = 10_000L

data class DiscoveredDevice(
    val address: String,
    val type: String,
    val rssi: Int,
    val lastSeenMillis: Long,
    val receivedCount: Long,
    val manufacturer: String?,
    val protocol: Int?,
    val lastSeenElapsedMillis: Long = 0,
    val alarmProtocol: Int? = null,
    val dataType: Int? = null,
) {
    val supportsParsing: Boolean get() = when (type) {
        "SC02" -> alarmProtocol in 1..2 || (manufacturer == "VS" && protocol in Sc02Decoder.definitions.keys)
        "SM02" -> manufacturer == "VS" && protocol == Sm02Decoder.PROTOCOL && dataType == Sm02Decoder.DATA_TYPE
        else -> false
    }

    internal fun withSm02Identity(result: ProtocolResult): DiscoveredDevice {
        if (result.manufacturers.isEmpty()) return this
        return copy(
            manufacturer = if (result.payload != null) "VS"
            else result.manufacturers.firstOrNull { !it.isVs }?.identifier?.hex(),
            protocol = result.protocol,
            dataType = result.dataType,
        )
    }
}

data class CapturedPacket(
    val id: Long,
    val advertisement: Advertisement,
    val deviceType: String,
    val result: ProtocolResult,
)

data class TargetSession(
    val device: DiscoveredDevice,
    val history: List<CapturedPacket> = emptyList(),
    val viewingPacket: CapturedPacket? = null,
    val received: Long = 0,
    val success: Long = 0,
    val failed: Long = 0,
    val unsupported: Long = 0,
    val fresh: Boolean = false,
    val selectedAtElapsedMillis: Long = 0,
    val liveTelemetry: CapturedPacket? = null,
    val latestLiveBroadcast: CapturedPacket? = null,
) {
    val latest: CapturedPacket? get() = latestLiveBroadcast ?: history.firstOrNull()
    val live: CapturedPacket? get() = latest.takeIf { fresh }
    val inspected: CapturedPacket? get() = viewingPacket ?: latest
}

enum class Screen { DEVICES, LIVE, DEBUG, MQTT }

data class AnalyzerState(
    val screen: Screen = Screen.DEVICES,
    val devices: List<DiscoveredDevice> = emptyList(),
    val previousDevices: List<DiscoveredDevice> = emptyList(),
    val lastSelectedAddress: String? = null,
    val target: TargetSession? = null,
    val scanning: Boolean = false,
    val scanError: String? = null,
    val historyLimit: Int = 200,
    val liveDevices: List<LiveDevice> = emptyList(),
    val liveStats: LiveStats = LiveStats(),
    val liveElapsedMillis: Long = 0,
)

internal class ScanSession(private val publishDiscoveryOnPacket: Boolean = true) {
    private val devices = mutableMapOf<String, DiscoveredDevice>()
    private val liveDevices = LiveDevices()
    private var discoveriesChanged = false
    private var discoveryStartedAt = 0L
    private var lastDiscoveryCheck = 0L
    private var nextPacketId = 0L

    var state = AnalyzerState()
        private set

    fun setScanning(active: Boolean, error: String? = null) {
        if (!active) liveDevices.scanningStopped()
        state = state.copy(
            scanning = active,
            scanError = error,
            target = state.target?.let { if (active) it else it.copy(fresh = false, liveTelemetry = null) },
        )
        if (!active) publishDevices()
    }

    fun receive(packet: Advertisement, nowElapsed: Long = packet.receivedAtElapsedMillis): CapturedPacket? {
        if (!state.scanning) return null
        return process(packet, nowElapsed).second
    }

    fun process(packet: Advertisement, nowElapsed: Long): Pair<ProtocolResult?, CapturedPacket?> {
        val seen = packet.receivedAtElapsedMillis
        val target = state.target
        val ad = AdStructureParser.parse(packet.raw)
        val known = devices[packet.address]
        val type = ad.localName ?: packet.deviceName ?: known?.type ?: "SC02".takeIf {
            ad.structures.any { structure ->
                ProtocolDecoder.serviceFormat(structure) == BroadcastFormat.ALARM &&
                    structure.data.size == 16 && structure.data[2].unsigned() in 1..2
            }
        }
        val previous = known?.takeIf { it.type == type }
        val result = when {
            type == "SC02" || type == "SM02" -> ProtocolDecoder.decode(type, ad)
            ad.errors.isNotEmpty() -> ProtocolResult(ad, emptyList(), null, PacketStatus.ERROR, errors = ad.errors)
            else -> null
        }
        if ((type == "SC02" || type == "SM02") && result != null) {
            liveDevices.accept(type, packet, result, nowElapsed)
        }
        if (target != null && packet.address == target.device.address && type == target.device.type &&
            seen >= target.selectedAtElapsedMillis && result != null
        ) {
            val captured = capture(packet, target, nowElapsed, result)
            if (publishDiscoveryOnPacket) publishDiscoveryIfVisible(nowElapsed)
            return result to captured
        }
        if (previous != null && seen < previous.lastSeenElapsedMillis) return result to null
        if (type != "SC02" && type != "SM02") {
            if (type != null && devices.remove(packet.address) != null) discoveriesChanged = true
            if (publishDiscoveryOnPacket) publishDiscoveryIfVisible(nowElapsed)
            return result to null
        }
        val manufacturers = ad.manufacturers()
        val vs = manufacturers.filter { it.isVs }.singleOrNull()
        val services = if (type == "SC02") ad.structures.mapNotNull { structure ->
            ProtocolDecoder.serviceFormat(structure)?.let { it to structure }
        } else emptyList()
        val windows = services.singleOrNull { it.first == BroadcastFormat.WINDOWS }?.second
        val alarm = services.singleOrNull { it.first == BroadcastFormat.ALARM }?.second
        val manufacturer = when {
            vs != null || windows != null -> "VS"
            else -> previous?.manufacturer ?: manufacturers.firstOrNull()?.identifier?.hex()
        }
        val protocol = vs?.protocol ?: windows?.data?.getOrNull(2)?.unsigned() ?: previous?.protocol
        val alarmProtocol = alarm?.data?.getOrNull(2)?.unsigned() ?: previous?.alarmProtocol
        val device = DiscoveredDevice(
            packet.address, type, packet.rssi, packet.receivedAtMillis,
            (previous?.receivedCount ?: 0) + 1, manufacturer, protocol, seen, alarmProtocol,
        )
        devices[packet.address] = if (type == "SM02" && result != null) {
            val previousSm02 = previous?.takeIf { it.type == "SM02" }
            device.copy(manufacturer = previousSm02?.manufacturer, protocol = previousSm02?.protocol,
                alarmProtocol = null, dataType = previousSm02?.dataType).withSm02Identity(result)
        } else device
        discoveriesChanged = true
        if (publishDiscoveryOnPacket) publishDiscoveryIfVisible(nowElapsed)
        return result to null
    }

    fun select(address: String, nowElapsed: Long) {
        if (state.screen != Screen.DEVICES) return
        selectTarget(address, nowElapsed, Screen.LIVE)
    }

    fun debugDevice(key: LiveDeviceKey, nowElapsed: Long) {
        if (state.target?.device?.let { liveKey(it.type, it.address) } == key) {
            inspect(null)
            goTo(Screen.DEBUG)
        } else {
            val address = devices.values.firstOrNull { liveKey(it.type, it.address) == key }?.address ?: return
            selectTarget(address, nowElapsed, Screen.DEBUG)
        }
    }

    private fun selectTarget(address: String, nowElapsed: Long, screen: Screen) {
        val device = devices[address] ?: return
        state = state.copy(
            screen = screen,
            target = TargetSession(device, selectedAtElapsedMillis = nowElapsed),
            lastSelectedAddress = address,
        )
    }

    fun refreshDiscovery(nowElapsed: Long) {
        discoveryStartedAt = nowElapsed
        discoveriesChanged = true
        publishDevices(nowElapsed)
    }

    fun goTo(screen: Screen) {
        if (screen == Screen.DEVICES) {
            state = state.copy(screen = screen, target = null)
            publishDevices()
        } else if (screen != Screen.DEBUG || state.target != null) {
            state = state.copy(screen = screen)
            if (screen == Screen.MQTT) publishDevices()
        }
    }

    fun showDevices() {
        state = state.copy(screen = Screen.DEVICES)
        publishDevices()
    }

    fun inspect(id: Long?) {
        val target = state.target ?: return
        val packet = if (id == null) null else target.history.firstOrNull { it.id == id } ?: return
        state = state.copy(target = target.copy(viewingPacket = packet))
    }

    fun setHistoryLimit(limit: Int) {
        require(limit in 1..1000)
        state = state.copy(historyLimit = limit, target = state.target?.let { it.copy(history = it.history.take(limit)) })
    }

    fun restoreLastSelectedAddress(address: String?) {
        if (state.lastSelectedAddress == null) state = state.copy(lastSelectedAddress = address)
    }

    fun tick(nowElapsed: Long) {
        if (publishDiscoveryOnPacket || nowElapsed - lastDiscoveryCheck >= 500) publishDiscoveryIfVisible(nowElapsed)
        val target = state.target ?: return
        val lastSeen = target.latestLiveBroadcast?.advertisement?.receivedAtElapsedMillis ?: return
        val fresh = target.fresh && nowElapsed - lastSeen < BROADCAST_TIMEOUT_MS
        val telemetry = target.liveTelemetry?.takeIf { nowElapsed - it.advertisement.receivedAtElapsedMillis < BROADCAST_TIMEOUT_MS }
        if (fresh != target.fresh || telemetry != target.liveTelemetry) {
            state = state.copy(target = target.copy(fresh = fresh, liveTelemetry = telemetry))
        }
    }

    fun finishLiveProcessing(nowElapsed: Long) {
        liveDevices.finishedProcessing(nowElapsed)
    }

    fun publishLive(nowElapsed: Long, overflow: Long, received: Long) {
        if (state.screen != Screen.LIVE) return
        val devices = liveDevices.snapshot(nowElapsed, state.scanning)
        val displayElapsed = if (devices.isNotEmpty() && nowElapsed - state.liveElapsedMillis >= 500) {
            nowElapsed
        } else state.liveElapsedMillis
        state = state.copy(
            liveDevices = devices,
            liveStats = liveDevices.stats(nowElapsed, overflow, received),
            liveElapsedMillis = displayElapsed,
        )
    }

    fun acknowledgeLiveEvent(key: LiveDeviceKey, id: Long) = liveDevices.acknowledge(key, id)

    private fun publishDiscoveryIfVisible(nowElapsed: Long) {
        if (state.screen == Screen.DEVICES || state.screen == Screen.MQTT) publishDevices(nowElapsed)
    }

    private fun publishDevices(nowElapsed: Long = lastDiscoveryCheck) {
        lastDiscoveryCheck = nowElapsed
        if (!discoveriesChanged && state.devices.none { nowElapsed - it.lastSeenElapsedMillis >= BROADCAST_TIMEOUT_MS }) return
        val ordered = devices.values.sortedWith(compareByDescending<DiscoveredDevice> { it.rssi }.thenBy { it.address })
        val (nearby, previous) = ordered.partition {
            it.lastSeenElapsedMillis >= discoveryStartedAt &&
                nowElapsed - it.lastSeenElapsedMillis < BROADCAST_TIMEOUT_MS
        }
        state = state.copy(devices = nearby, previousDevices = previous.sortedByDescending { it.lastSeenElapsedMillis })
        discoveriesChanged = false
    }

    private fun capture(packet: Advertisement, target: TargetSession, nowElapsed: Long, result: ProtocolResult): CapturedPacket {
        val captured = CapturedPacket(++nextPacketId, packet, target.device.type, result)
        val seen = packet.receivedAtElapsedMillis
        val updateLive = state.scanning && nowElapsed - seen < BROADCAST_TIMEOUT_MS &&
            (target.latestLiveBroadcast?.advertisement?.let { previous ->
                val currentNanos = packet.scanTimestampNanos.takeIf { it in 1..packet.callbackElapsedNanos }
                    ?: packet.callbackElapsedNanos
                val previousNanos = previous.scanTimestampNanos.takeIf { it in 1..previous.callbackElapsedNanos }
                    ?: previous.callbackElapsedNanos
                currentNanos >= previousNanos
            } ?: (seen >= target.device.lastSeenElapsedMillis))
        val usableTelemetry = result.isTelemetry &&
            (target.device.type != "SM02" || result.status == PacketStatus.SUCCESS)
        val telemetry = if (updateLive && usableTelemetry) captured else
            target.liveTelemetry?.takeIf { nowElapsed - it.advertisement.receivedAtElapsedMillis < BROADCAST_TIMEOUT_MS }
        val identifiedTelemetry = result.isTelemetry && result.protocol != null
        val updatedDevice = if (!updateLive) target.device else {
            val device = target.device.copy(
                rssi = packet.rssi,
                lastSeenMillis = packet.receivedAtMillis,
                lastSeenElapsedMillis = packet.receivedAtElapsedMillis,
                receivedCount = target.device.receivedCount + 1,
            )
            if (device.type == "SM02") device.withSm02Identity(result) else device.copy(
                manufacturer = if (identifiedTelemetry) "VS" else device.manufacturer,
                protocol = if (identifiedTelemetry) result.protocol else device.protocol,
                alarmProtocol = if (result.format == BroadcastFormat.ALARM) result.protocol else device.alarmProtocol,
            )
        }
        devices[packet.address] = updatedDevice
        discoveriesChanged = true
        val updated = target.copy(
            device = updatedDevice,
            history = listOf(captured) + target.history.take(state.historyLimit - 1),
            received = target.received + 1,
            success = target.success + if (result.status == PacketStatus.SUCCESS) 1 else 0,
            failed = target.failed + if (result.status == PacketStatus.ERROR || result.status == PacketStatus.PARTIAL) 1 else 0,
            unsupported = target.unsupported + if (result.status == PacketStatus.UNSUPPORTED) 1 else 0,
            fresh = updateLive || (target.fresh && target.latestLiveBroadcast?.let {
                nowElapsed - it.advertisement.receivedAtElapsedMillis < BROADCAST_TIMEOUT_MS
            } == true),
            liveTelemetry = telemetry,
            latestLiveBroadcast = if (updateLive) captured else target.latestLiveBroadcast,
        )
        state = state.copy(target = updated)
        return captured
    }
}
