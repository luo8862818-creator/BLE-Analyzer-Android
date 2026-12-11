package com.example.vs_sc.data.protocol

import com.example.vs_sc.data.ble.hex
import com.example.vs_sc.data.ble.hexByte
import com.example.vs_sc.data.ble.unsigned

internal enum class Sm02Series(val type: Int) {
    HEART(1), ACCELERATION(2), BREATHING(4), MOVEMENT(5),
}

internal data class AhiEvent(
    val type: Int,
    val durationSeconds: Int,
    val state: Int,
    val confidence: Int?,
    val parameterType: Int,
    val parameter: Int,
)

internal data class StreamReading(val value: String?, val status: FieldStatus)

internal sealed interface Sm02StreamPacket {
    data class DeviceInfo(val protocol: Int, val battery: Battery) : Sm02StreamPacket
    data class Battery(val percent: Int?, val millivolts: Int?) : Sm02StreamPacket
    data class Samples(
        val series: Sm02Series,
        val sequence: Int,
        val values: IntArray,
        val temperature: Int? = null,
    ) : Sm02StreamPacket
    data class Algorithm(val fields: Map<String, StreamReading>, val ahi: AhiEvent?) : Sm02StreamPacket
    data class WorkResponse(val code: Int, val data: ByteArray) : Sm02StreamPacket
    data class Rejected(val reason: String) : Sm02StreamPacket
}

/** VS-BM03-4X V1.0.5 §3.4.3 and §3.5. Each TX notification owns one TYPE/LENGTH/VALUE frame. */
internal object Sm02StreamDecoder {
    fun requestInfo() = byteArrayOf(0xE2.toByte(), 1, 1)
    fun setWaveform(enabled: Boolean) = byteArrayOf(0xE2.toByte(), 2, 5, if (enabled) 1 else 0)

    fun decode(frame: ByteArray): Sm02StreamPacket {
        if (frame.size < 2) return Sm02StreamPacket.Rejected("连接数据缺少包头")
        val type = frame[0].unsigned()
        val length = frame[1].unsigned()
        if (length != frame.size - 2) {
            return Sm02StreamPacket.Rejected("TYPE 0x${type.hexByte()} 声明 $length 字节，实收 ${frame.size - 2} 字节")
        }
        val data = frame.copyOfRange(2, frame.size)
        return when (type) {
            0 -> deviceInfo(data) ?: Sm02StreamPacket.Rejected("设备信息长度不足")
            3 -> if (length == 3) battery(data, 0) else Sm02StreamPacket.Rejected("电量数据长度不符")
            6 -> if (length >= 6) algorithm(data) else Sm02StreamPacket.Rejected("算法数据长度不足")
            0xE2 -> if (length > 0) Sm02StreamPacket.WorkResponse(data[0].unsigned(), data.copyOfRange(1, length))
                else Sm02StreamPacket.Rejected("工作命令响应缺少代码")
            else -> Sm02Series.entries.firstOrNull { it.type == type }?.let { samples(it, data) }
                ?: Sm02StreamPacket.Rejected("不支持的连接数据类型 0x${type.toString(16)}")
        }
    }

    fun deviceInfo(data: ByteArray): Sm02StreamPacket.DeviceInfo? =
        if (data.size >= 5) Sm02StreamPacket.DeviceInfo(data[0].unsigned(), battery(data, 1)) else null

    private fun battery(data: ByteArray, offset: Int) = Sm02StreamPacket.Battery(
        data[offset].unsigned().takeIf { it <= 100 }, data.be16(offset + 1).takeUnless { it == 0xFFFF },
    )

    private fun samples(series: Sm02Series, data: ByteArray): Sm02StreamPacket {
        val acceleration = series == Sm02Series.ACCELERATION
        val stride = if (acceleration) 6 else 2
        // V1.0.5 documents a temperature byte. Some hardware sends only sequence + XYZ triples.
        val hasTemperature = acceleration && data.size > 2 && (data.size - 2) % stride == 0
        val header = if (hasTemperature) 2 else 1
        val length = data.size - header
        if (length <= 0 || length % stride != 0) {
            val sample = data.copyOfRange(0, minOf(12, data.size)).hex()
            return Sm02StreamPacket.Rejected(
                "TYPE 0x${series.type.hexByte()} 采样长度不符（${data.size} 字节，开头 $sample）",
            )
        }
        val values = IntArray(length / 2) { index ->
            val sample = data.be16(header + index * 2)
            if (acceleration) sample.toShort().toInt() else sample
        }
        return Sm02StreamPacket.Samples(series, data[0].unsigned(), values, if (hasTemperature) data[1].toInt() else null)
    }

    private fun algorithm(data: ByteArray): Sm02StreamPacket.Algorithm {
        val fields = buildMap {
            fun putMetric(name: String, index: Int, convert: (Int) -> String?) {
                val raw = data.getOrNull(index)?.unsigned() ?: return
                val value = convert(raw)
                put(name, StreamReading(value, if (value == null) FieldStatus.INVALID else FieldStatus.VALID))
            }
            fun number(name: String, index: Int, range: IntRange, unit: String = "") =
                putMetric(name, index) { it.takeIf(range::contains)?.let { value -> "$value$unit" } }
            fun pressure(name: String, index: Int) {
                if (data.getOrNull(index)?.unsigned() == 254) put(name, StreamReading(null, FieldStatus.NOT_SUPPORTED))
                else number(name, index, 1..253, " mmHg")
            }
            putMetric("在离位状态", 0, Sm02Decoder.presenceStates::get)
            number("BCG 信号质量", 1, 0..100)
            number("心率", 2, 50..200, " bpm")
            number("呼吸率", 3, 0..100, " 次/分")
            number("HRV SDNN", 4, 3..120)
            number("HRV 数据质量", 5, 0..100)
            number("活动强度序号", 6, 0..255)
            number("活动强度", 7, 0..10)
            number("心率信号波动强度", 8, 0..255)
            number("呼吸信号波动强度", 9, 0..255)
            putMetric("睡眠阶段", 10, Sm02Decoder.stages::getOrNull)
            putMetric("压电状态", 11, listOf("未知", "无人", "安静", "体动")::getOrNull)
            putMetric("压阻状态", 12, listOf("离位", "在位")::getOrNull)
            number("心率信号增益", 13, 1..8)
            number("呼吸信号增益", 14, 1..8)
            putMetric("加速度传感器温度", 15) { raw ->
                raw.toByte().toInt().takeIf { it in -40..80 }?.let { "$it ℃" }
            }
            pressure("舒张压", 16)
            pressure("收缩压", 17)
            putMetric("设备放置状态", 18, listOf("正放", "反放", "侧倒（竖立）", "未知")::getOrNull)
            putMetric("呼吸状态", 19, listOf("未知", "呼吸", "呼吸暂停")::getOrNull)
        }
        return Sm02StreamPacket.Algorithm(fields, decodeAhi(data))
    }

    private fun decodeAhi(data: ByteArray): AhiEvent? {
        // The V1.0.5 field table begins after the 20-byte algorithm prefix.
        // Multi-byte fields follow the high-byte-first convention used by the other stream packets.
        if (data.size < 28) return null
        val type = data[24].unsigned()
        val state = data[25].unsigned()
        if (type !in 0..4 || state !in 0..2 || (type == 0) != (state == 0)) return null
        return AhiEvent(type, data.be16(20), state, data[26].unsigned().takeIf { it <= 100 },
            data[27].unsigned(), data.be16(22))
    }

    private fun ByteArray.be16(offset: Int) = (this[offset].unsigned() shl 8) or this[offset + 1].unsigned()
}
