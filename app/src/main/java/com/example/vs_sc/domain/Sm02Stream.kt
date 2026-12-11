package com.example.vs_sc.domain

import com.example.vs_sc.data.protocol.AhiEvent
import com.example.vs_sc.data.protocol.FieldStatus
import com.example.vs_sc.data.protocol.Sm02Series
import com.example.vs_sc.data.protocol.Sm02StreamPacket
import com.example.vs_sc.data.protocol.StreamReading

internal enum class GattState(val label: String) {
    CONNECTING("正在连接 GATT"), INITIALIZING("已连接 GATT · 正在初始化"),
    READY("已连接 GATT"), DISCONNECTED("蓝牙已断开"),
}

internal data class TimedStreamReading(val reading: StreamReading, val elapsedMillis: Long)
internal data class AhiRecord(val timeMillis: Long, val event: AhiEvent)
internal data class Waveform(val samples: List<Int>, val missingPackets: Long, val lastElapsed: Long?)
internal const val WAVEFORM_GAP = -1

internal data class Sm02StreamSnapshot(
    val state: GattState,
    val waveformEnabled: Boolean,
    val heart: Waveform,
    val breathing: Waveform,
    val missingPackets: Map<Sm02Series, Long>,
    val fields: Map<String, TimedStreamReading>,
    val ahi: List<AhiRecord>,
    val lastDataMillis: Long?,
    val error: String?,
    val rejected: Long,
    val lastRejected: String?,
)

/** All writes and snapshots run on the GATT worker for this physical connection. */
internal class Sm02Stream {
    var state = GattState.DISCONNECTED
    var waveformEnabled = false
    var error: String? = null
    private var rejected = 0L
    private var lastRejected: String? = null
    private var lastDataMillis: Long? = null
    private val fields = mutableMapOf<String, TimedStreamReading>()
    private val events = ArrayDeque<AhiRecord>()
    private var lastAhi: AhiEvent? = null
    private val series = Sm02Series.entries.associateWith { SampleWindow() }

    fun resetSession() {
        fields.clear()
        lastDataMillis = null
        lastAhi = null
        waveformEnabled = false
        series.values.forEach {
            it.markGap()
            it.sequence.reset()
        }
    }

    fun setWaveform(enabled: Boolean) {
        waveformEnabled = enabled
        if (enabled) series.values.forEach {
            it.markGap()
            it.sequence.reset()
        }
    }

    fun accept(packet: Sm02StreamPacket, elapsed: Long, wall: Long) {
        when (packet) {
            is Sm02StreamPacket.Battery -> {
                put("电量", packet.percent?.let { "$it%" }, elapsed)
                put("电压", packet.millivolts?.let { "$it mV" }, elapsed)
            }
            is Sm02StreamPacket.DeviceInfo -> accept(packet.battery, elapsed, wall)
            is Sm02StreamPacket.Algorithm -> {
                packet.fields.forEach { (name, value) -> fields[name] = TimedStreamReading(value, elapsed) }
                packet.ahi?.let { recordAhi(it, wall) }
            }
            is Sm02StreamPacket.Samples -> {
                val window = series.getValue(packet.series)
                val missing = window.sequence.accept(packet.sequence) ?: return
                if (packet.series == Sm02Series.HEART || packet.series == Sm02Series.BREATHING) {
                    if (missing > 0) window.markGap()
                    packet.values.forEach(window::add)
                    window.lastElapsed = elapsed
                }
                packet.temperature?.let { fields["加速度传感器温度"] =
                    TimedStreamReading(StreamReading("$it ℃", FieldStatus.VALID), elapsed) }
            }
            is Sm02StreamPacket.Rejected -> {
                rejected++
                lastRejected = packet.reason
                return
            }
            is Sm02StreamPacket.WorkResponse -> return
        }
        lastDataMillis = wall
    }

    fun snapshot() = Sm02StreamSnapshot(
        state, waveformEnabled, series.getValue(Sm02Series.HEART).snapshot(),
        series.getValue(Sm02Series.BREATHING).snapshot(), series.mapValues { it.value.sequence.missing },
        fields.toMap(), events.toList(), lastDataMillis, error, rejected, lastRejected,
    )

    private fun put(name: String, value: String?, elapsed: Long) {
        val status = if (value == null) FieldStatus.INVALID else FieldStatus.VALID
        fields[name] = TimedStreamReading(StreamReading(value, status), elapsed)
    }

    private fun recordAhi(event: AhiEvent, time: Long) {
        val previous = lastAhi
        lastAhi = event
        if (event.type == 0 || previous == event) return
        val current = events.firstOrNull()
        if (current != null && previous?.state == 1 && previous.type == event.type &&
            event.durationSeconds >= previous.durationSeconds
        ) {
            events.removeFirst()
            events.addFirst(current.copy(event = event))
        } else {
            if (events.size >= 30) events.removeLast()
            events.addFirst(AhiRecord(time, event))
        }
    }

    private class SampleWindow {
        val sequence = Sm02Sequence()
        var lastElapsed: Long? = null
        private val samples = ArrayDeque<Int>(1024)

        fun add(value: Int) {
            if (samples.size >= 1024) samples.removeFirst()
            samples.addLast(value)
        }

        fun markGap() {
            val last = samples.lastOrNull()
            if (last != null && last != WAVEFORM_GAP) add(WAVEFORM_GAP)
            lastElapsed = null
        }

        fun snapshot() = Waveform(samples.toList(), sequence.missing, lastElapsed)
    }
}

internal class Sm02Sequence {
    private var last: Int? = null
    var missing = 0L
        private set

    fun accept(sequence: Int): Int? {
        val delta = last?.let { (sequence - it) and 0xFF } ?: 1
        if (delta !in 1..127) return null
        last = sequence
        val gap = delta - 1
        missing += gap
        return gap
    }

    fun reset() { last = null }
}
