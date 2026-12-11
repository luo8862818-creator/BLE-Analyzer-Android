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
    val lastValidDataAtMillis: Long? = null,
    internal val selectedAtNanos: Long = selectedAtElapsedMillis * 1_000_000,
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
    val targets: Map<String, TargetSession> = emptyMap(),
    val viewingAddress: String? = null,
    val scanning: Boolean = false,
    val scanError: String? = null,
    val historyLimit: Int = 200,
    val liveDevices: List<LiveDevice> = emptyList(),
    val liveStats: LiveStats = LiveStats(),
    val liveElapsedMillis: Long = 0,
) {
    val target: TargetSession? get() = targets[viewingAddress]
}

internal class ScanSession(private val publishDiscoveryOnPacket: Boolean = true) {
    private val devices = mutableMapOf<String, DiscoveredDevice>()
    private val observedAt = mutableMapOf<String, Long>()
    private val liveDevices = LiveDevices()
    private var discoveriesChanged = false
    private var discoveryStartedAt = 0L
    private var scanStartedAt = 0L
    private var lastDiscoveryCheck = 0L
    private var nextPacketId = 0L

    var state = AnalyzerState()
        private set

    fun setScanning(active: Boolean, error: String? = null, startedAt: Long = lastDiscoveryCheck) {
        if (state.scanning != active) discoveriesChanged = true
        if (active && !state.scanning) scanStartedAt = startedAt
        if (!active) liveDevices.scanningStopped()
        state = state.copy(
            scanning = active,
            scanError = error,
            targets = if (active) state.targets else state.targets.mapValues { (_, target) ->
                target.copy(fresh = false, liveTelemetry = null)
            },
        )
        if (!active) publishDevices()
    }

    fun receive(packet: Advertisement, nowElapsed: Long = packet.receivedAtElapsedMillis): CapturedPacket? {
        if (!state.scanning) return null
        return process(packet, nowElapsed).second
    }

    fun process(packet: Advertisement, nowElapsed: Long): Pair<ProtocolResult?, CapturedPacket?> {
        val seen = packet.receivedAtElapsedMillis
        val target = state.targets[packet.address]
        val ad = AdStructureParser.parse(packet.raw)
        val known = devices[packet.address]
        val type = target?.device?.type ?: ad.localName ?: packet.deviceName ?: known?.type ?: "SC02".takeIf {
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
        if (target != null && packet.observationNanos >= target.selectedAtNanos && result != null) {
            liveDevices.accept(target.device.type, packet, result, nowElapsed)
            val captured = capture(packet, target, nowElapsed, result)
            if (publishDiscoveryOnPacket) publishDiscoveryIfVisible(nowElapsed)
            return result to captured
        }
        if (packet.observationNanos < (observedAt[packet.address] ?: 0L)) return result to null
        if (type != "SC02" && type != "SM02") {
            if (type != null && devices.remove(packet.address) != null) {
                observedAt.remove(packet.address)
                discoveriesChanged = true
            }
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
        observedAt[packet.address] = packet.observationNanos
        discoveriesChanged = true
        if (publishDiscoveryOnPacket) publishDiscoveryIfVisible(nowElapsed)
        return result to null
    }

    fun select(address: String, nowElapsed: Long, selectedAtNanos: Long = nowElapsed * 1_000_000) {
        if (state.screen != Screen.DEVICES) return
        val device = devices[address] ?: return
        val removed = state.targets.values.firstOrNull { it.device.type == device.type }?.device
        val targets = if (removed == null) state.targets else state.targets - removed.address
        if (removed != null) liveDevices.remove(liveKey(removed.type, removed.address))
        val selected = if (removed?.address == address) targets else
            targets + (address to TargetSession(device, selectedAtElapsedMillis = nowElapsed, selectedAtNanos = selectedAtNanos))
        state = state.copy(
            targets = selected,
            lastSelectedAddress = address.takeIf { it in selected } ?: selected.keys.firstOrNull(),
            viewingAddress = address.takeIf { it in selected } ?: selected.keys.firstOrNull(),
        )
    }

    fun debugDevice(key: LiveDeviceKey) {
        val address = state.targets.values.firstOrNull {
            liveKey(it.device.type, it.device.address) == key
        }?.device?.address ?: return
        state = state.copy(screen = Screen.DEBUG, viewingAddress = address)
        inspect(null)
    }

    fun refreshDiscovery(nowElapsed: Long) {
        discoveryStartedAt = nowElapsed
        discoveriesChanged = true
        publishDevices(nowElapsed)
    }

    fun goTo(screen: Screen) {
        if (screen == Screen.DEVICES) {
            state = state.copy(screen = screen)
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
        updateTarget(target.copy(viewingPacket = packet))
    }

    fun setHistoryLimit(limit: Int) {
        require(limit in 1..1000)
        state = state.copy(historyLimit = limit, targets = state.targets.mapValues { (_, target) ->
            target.copy(history = target.history.take(limit))
        })
    }

    fun restoreLastSelectedAddress(address: String?) {
        if (state.lastSelectedAddress == null) state = state.copy(lastSelectedAddress = address)
    }

    fun tick(nowElapsed: Long) {
        if (publishDiscoveryOnPacket || nowElapsed - lastDiscoveryCheck >= 500) publishDiscoveryIfVisible(nowElapsed)
        for (target in state.targets.values) {
            val lastSeen = target.latestLiveBroadcast?.advertisement?.receivedAtElapsedMillis ?: continue
            if (target.fresh && nowElapsed - lastSeen >= BROADCAST_TIMEOUT_MS) {
                updateTarget(target.copy(fresh = false, liveTelemetry = null))
            }
        }
    }

    fun finishLiveProcessing(nowElapsed: Long) {
        liveDevices.finishedProcessing(nowElapsed)
    }

    fun publishLive(nowElapsed: Long, overflow: Long, received: Long) {
        if (state.screen != Screen.LIVE) return
        val devices = liveDevices.snapshot(nowElapsed, state.scanning)
        state = state.copy(
            liveDevices = devices,
            liveStats = liveDevices.stats(nowElapsed, overflow, received),
            liveElapsedMillis = (nowElapsed / 250) * 250,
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
            state.scanning && it.lastSeenElapsedMillis >= maxOf(discoveryStartedAt, scanStartedAt) &&
                nowElapsed - it.lastSeenElapsedMillis < BROADCAST_TIMEOUT_MS
        }
        state = state.copy(devices = nearby, previousDevices = previous.sortedByDescending { it.lastSeenElapsedMillis })
        discoveriesChanged = false
    }

    private fun capture(packet: Advertisement, target: TargetSession, nowElapsed: Long, result: ProtocolResult): CapturedPacket {
        val captured = CapturedPacket(++nextPacketId, packet, target.device.type, result)
        val seen = packet.receivedAtElapsedMillis
        val updateLatest = packet.observationNanos >= (observedAt[packet.address] ?: 0L)
        val fresh = state.scanning && nowElapsed - seen < BROADCAST_TIMEOUT_MS
        val usableTelemetry = result.isTelemetry &&
            (result.status == PacketStatus.SUCCESS || result.status == PacketStatus.PARTIAL)
        val telemetry = if (updateLatest) captured.takeIf { fresh && usableTelemetry } else target.liveTelemetry
        val identifiedTelemetry = result.isTelemetry && result.protocol != null
        val updatedDevice = if (!updateLatest) target.device.copy(receivedCount = target.device.receivedCount + 1) else {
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
        if (updateLatest) observedAt[packet.address] = packet.observationNanos
        discoveriesChanged = true
        val updated = target.copy(
            device = updatedDevice,
            history = buildList(minOf(state.historyLimit, target.history.size + 1)) {
                add(captured)
                for (index in 0 until minOf(target.history.size, state.historyLimit - 1)) add(target.history[index])
            },
            received = target.received + 1,
            success = target.success + if (result.status == PacketStatus.SUCCESS) 1 else 0,
            failed = target.failed + if (result.status == PacketStatus.ERROR || result.status == PacketStatus.PARTIAL) 1 else 0,
            unsupported = target.unsupported + if (result.status == PacketStatus.UNSUPPORTED) 1 else 0,
            fresh = if (updateLatest) fresh else target.fresh,
            liveTelemetry = telemetry,
            latestLiveBroadcast = if (updateLatest) captured else target.latestLiveBroadcast,
            lastValidDataAtMillis = if (updateLatest && result.isTelemetry && result.status == PacketStatus.SUCCESS) {
                packet.receivedAtMillis
            } else target.lastValidDataAtMillis,
        )
        updateTarget(updated)
        return captured
    }

    private fun updateTarget(target: TargetSession) {
        state = state.copy(targets = state.targets + (target.device.address to target))
    }
}
