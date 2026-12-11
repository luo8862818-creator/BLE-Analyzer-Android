package com.example.vs_sc.domain

import com.example.vs_sc.data.ble.Advertisement
import com.example.vs_sc.data.protocol.BroadcastFormat
import com.example.vs_sc.data.protocol.FieldStatus
import com.example.vs_sc.data.protocol.FieldTrace
import com.example.vs_sc.data.protocol.PacketStatus
import com.example.vs_sc.data.protocol.ProtocolResult
import java.util.Locale

internal const val LIVE_FIELD_TIMEOUT_MS = 10_000L
private const val RECEPTION_GAP_MS = 3_000L
private const val OFFLINE_MS = 30_000L

data class LiveDeviceKey(val type: String, val address: String)
internal fun liveKey(type: String, address: String) = LiveDeviceKey(type, address.uppercase(Locale.ROOT))

data class LiveReading(val field: FieldTrace, val elapsedMillis: Long)
data class Sc02Event(
    val id: Long,
    val type: String,
    val source: String,
    val timeMillis: Long,
    val data: String,
    val acknowledged: Boolean = false,
)

enum class BroadcastReception(val label: String) {
    RECEIVING("接收中"), WAITING("暂时未收到广播"), TIMED_OUT("广播超时"),
    OFFLINE("广播离线"), STOPPED("扫描已停止"),
}

data class LiveDevice(
    val key: LiveDeviceKey,
    val latest: Advertisement,
    val reception: BroadcastReception,
    val protocol: Int?,
    val fields: Map<String, LiveReading>,
    val lastDataMillis: Long?,
    val issue: String?,
    val received: Long,
    val events: List<Sc02Event>,
)

data class LiveStats(
    val sc02: Long = 0,
    val sm02: Long = 0,
    val perSecond: Int = 0,
    val success: Long = 0,
    val failed: Long = 0,
    val lastMillis: Long? = null,
    val intervalMillis: Long? = null,
    val delayMillis: Long? = null,
    val overflow: Long = 0,
    val received: Long = 0,
)

/** Mutated exclusively by the broadcast processing worker. */
internal class LiveDevices {
    private class Entry(var latest: Advertisement) {
        var protocol: Int? = null
        var lastDataMillis: Long? = null
        var issue: String? = null
        var received = 0L
        var seenSinceStart = true
        var lastActivity: String? = null
        var lastBattery: Int? = null
        var snapshot: LiveDevice? = null
        val alarmSignatures = mutableMapOf<String, Pair<String, Long>>()
        val fields = mutableMapOf<String, LiveReading>()
        val events = ArrayDeque<Sc02Event>()
    }

    private val entries = linkedMapOf<LiveDeviceKey, Entry>()
    private val recent = ArrayDeque<Long>()
    private var processingElapsed: Long? = null
    private var lastReceivedElapsed: Long? = null
    private var stats = LiveStats()
    private var eventId = 0L

    fun accept(type: String, packet: Advertisement, result: ProtocolResult, now: Long) {
        val seen = packet.receivedAtElapsedMillis
        val callback = packet.callbackElapsedNanos / 1_000_000
        recent.addLast(callback)
        trimRate(maxOf(callback, now))
        val previous = lastReceivedElapsed
        stats = stats.copy(
            sc02 = stats.sc02 + if (type == "SC02") 1 else 0,
            sm02 = stats.sm02 + if (type == "SM02") 1 else 0,
            success = stats.success + if (result.status == PacketStatus.SUCCESS) 1 else 0,
            failed = stats.failed + when (result.status) {
                PacketStatus.ERROR, PacketStatus.PARTIAL, PacketStatus.UNSUPPORTED -> 1
                else -> 0
            },
            lastMillis = if (previous == null || seen >= previous) packet.receivedAtMillis else stats.lastMillis,
            intervalMillis = if (previous != null && seen >= previous) seen - previous else stats.intervalMillis,
        )
        lastReceivedElapsed = maxOf(previous ?: seen, seen)
        processingElapsed = seen
        val entry = entries.getOrPut(liveKey(type, packet.address)) { Entry(packet) }
        entry.received++
        if (packet.observationNanos() < entry.latest.observationNanos()) return
        entry.latest = packet
        entry.seenSinceStart = true
        entry.issue = if (result.status == PacketStatus.NO_DATA) null else result.errors.firstOrNull()

        if (result.isTelemetry && (result.status == PacketStatus.SUCCESS || result.status == PacketStatus.PARTIAL)) {
            if (entry.protocol != result.protocol) {
                entry.protocol = result.protocol
                if (type == "SC02" && entry.protocol == 2) {
                    entry.fields.remove("电压")
                    entry.fields.remove("运行时间百分比")
                }
            }
            if (type == "SM02") {
                when (result.fields.firstOrNull { it.name == "工作模式" }?.value) {
                    "仓储模式" -> entry.fields.remove("HRV 数据质量")
                    "性能模式", "省电模式" -> entry.fields.remove("电压")
                }
            }
            for (field in result.fields) {
                if (field.status == FieldStatus.MISSING) continue
                entry.fields[field.name] = LiveReading(field, seen)
                entry.lastDataMillis = packet.receivedAtMillis
            }
            if (type == "SC02") recordTelemetryEvents(entry, packet, result)
        }
        if (type == "SC02" && result.format == BroadcastFormat.ALARM && result.status == PacketStatus.SUCCESS) {
            recordAlarm(entry, packet, result)
        }
    }

    fun stats(now: Long, overflow: Long, received: Long): LiveStats {
        trimRate(now)
        return stats.copy(perSecond = recent.size, overflow = overflow, received = received)
    }

    fun finishedProcessing(now: Long) {
        val seen = processingElapsed ?: return
        stats = stats.copy(delayMillis = (now - seen).coerceAtLeast(0L))
        processingElapsed = null
    }

    fun scanningStopped() {
        entries.values.forEach { it.seenSinceStart = false }
    }

    fun snapshot(now: Long, scanning: Boolean): List<LiveDevice> = entries.map { (key, entry) ->
        val age = now - entry.latest.receivedAtElapsedMillis
        val reception = when {
            !scanning -> BroadcastReception.STOPPED
            !entry.seenSinceStart && age < LIVE_FIELD_TIMEOUT_MS -> BroadcastReception.WAITING
            age < RECEPTION_GAP_MS -> BroadcastReception.RECEIVING
            age < LIVE_FIELD_TIMEOUT_MS -> BroadcastReception.WAITING
            age < OFFLINE_MS -> BroadcastReception.TIMED_OUT
            else -> BroadcastReception.OFFLINE
        }
        val previous = entry.snapshot
        if (previous?.reception == reception && previous.received == entry.received) previous
        else LiveDevice(key, entry.latest, reception, entry.protocol, entry.fields.toMap(),
            entry.lastDataMillis, entry.issue, entry.received, entry.events.toList()).also { entry.snapshot = it }
    }

    fun acknowledge(key: LiveDeviceKey, id: Long) {
        val entry = entries[key] ?: return
        val events = entry.events
        val index = events.indexOfFirst { it.id == id }
        if (index >= 0) {
            events[index] = events[index].copy(acknowledged = true)
            entry.snapshot = null
        }
    }

    private fun trimRate(now: Long) {
        while (recent.firstOrNull()?.let { now - it >= 1_000L } == true) recent.removeFirst()
    }

    private fun recordTelemetryEvents(entry: Entry, packet: Advertisement, result: ProtocolResult) {
        val activity = result.fields.firstOrNull { it.name == "活动状态" && it.status == FieldStatus.VALID }?.value
        if (activity != null && activity != entry.lastActivity) {
            val event = when (activity) {
                "跌倒", "疑似跌倒" -> activity
                "趴着" -> "趴卧"
                else -> null
            }
            event?.let { record(entry, packet, it, "活动状态变化", activity) }
            entry.lastActivity = activity
        }
        val battery = result.fields.firstOrNull { it.name == "电量" && it.status == FieldStatus.VALID }
            ?.value?.removeSuffix("%")?.toIntOrNull()
        if (battery != null) {
            val previous = entry.lastBattery
            if (previous != null && battery < previous) {
                record(entry, packet, "电量下降", "电量监测", "$previous% → $battery%")
            }
            entry.lastBattery = battery
        }
    }

    private fun recordAlarm(entry: Entry, packet: Advertisement, result: ProtocolResult) {
        val fields = result.fields.associateBy { it.name }
        val types = when (result.protocol) {
            1 -> when (fields["活动状态"]?.value) {
                "跌倒", "疑似跌倒" -> listOfNotNull(fields["活动状态"]?.value)
                "趴着" -> listOf("趴卧")
                else -> emptyList()
            }
            2 -> fields["报警标志位"]?.value.orEmpty().split('、').filter { it in alarmTypes }
            else -> emptyList()
        }
        val report = listOf("跌倒失重值", "跌倒冲击力值", "睡醒报警参数")
            .mapNotNull { name -> fields[name]?.value?.let { "$name $it" } }.joinToString(" · ")
        val signature = "${result.protocol}/$report"
        entry.alarmSignatures.keys.retainAll(types.toSet())
        for (type in types) {
            val seen = packet.receivedAtElapsedMillis
            val previous = entry.alarmSignatures.put(type, signature to seen)
            if (previous?.first == signature && seen - previous.second < OFFLINE_MS) continue
            record(entry, packet, type, "报警广播 0x0${result.protocol}", report.ifEmpty { "报警标志 $type" })
        }
    }

    private fun record(entry: Entry, packet: Advertisement, type: String, source: String, data: String) {
        if (entry.events.size >= 30) entry.events.removeLast()
        entry.events.addFirst(Sc02Event(++eventId, type, source, packet.receivedAtMillis, data))
    }

    private companion object {
        val alarmTypes = setOf("跌倒", "趴卧", "睡醒", "起床")
    }
}

private fun Advertisement.observationNanos() =
    scanTimestampNanos.takeIf { it in 1..callbackElapsedNanos } ?: callbackElapsedNanos
