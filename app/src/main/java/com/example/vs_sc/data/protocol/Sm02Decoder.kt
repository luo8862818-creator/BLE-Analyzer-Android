package com.example.vs_sc.data.protocol

import com.example.vs_sc.data.ble.hex
import com.example.vs_sc.data.ble.unsigned
import kotlin.math.abs

/** VS-BM03-4X V1.0.5 §2.1.1. Payload offsets include the Data Type byte. */
internal object Sm02Decoder {
    const val PROTOCOL = 0x01
    const val DATA_TYPE = 0x03
    const val PAYLOAD_LENGTH = 17
    const val DEFAULT_QUALITY_THRESHOLD = 35
    const val LOW_QUALITY = "BCG 信号质量低于默认门限 35，心率和呼吸率可靠性降低"

    private val modes = listOf("无效模式", "仓储模式", "性能模式", "省电模式")
    internal val stages = listOf(null, "清醒", "快速眼动", "浅睡", "深睡")
    private val products = listOf("圆凳", "床垫", "椅子", "方凳", "睡眠带")
    internal val presenceStates = mapOf(
        0 to "未知", 1 to "无人在位", 2 to "人在位且较安静", 3 to "体动", 4 to "重物", 15 to "设备休眠",
    )

    private data class Reading(
        val value: String?,
        val status: FieldStatus = FieldStatus.VALID,
        val formula: String? = null,
        val intermediate: String? = null,
        val assessment: String? = null,
    )

    fun decode(payload: ByteArray): List<FieldTrace> {
        fun raw(index: Int) = payload.getOrNull(index)?.unsigned()
        val mode = raw(7)?.and(0b11) ?: 0
        val presence = raw(9)?.and(0x0F)
        val quality = raw(10)
        val physiologicalAssessment = when (mode) {
            1 -> "仓储模式，体征有效性待研发确认"
            2, 3 -> null
            else -> "工作模式未知，体征有效性待确认"
        }
        val signalAssessment = physiologicalAssessment ?: when (quality) {
            in 0 until DEFAULT_QUALITY_THRESHOLD -> "信号质量低于默认门限，可靠性降低"
            in DEFAULT_QUALITY_THRESHOLD..100 -> null
            else -> "信号质量不可用，可靠性未确认"
        }
        val hrvAssessment = when (presence) {
            0, 1 -> "在离位状态为未知或无人，HRV 不适用"
            in presenceStates.keys -> physiologicalAssessment
            else -> "在离位状态未确认，HRV 有效性待确认"
        }

        return buildList {
            fun trace(name: String, offset: Int, size: Int, rule: String, read: (ByteArray) -> Reading) {
                val bytes = payload.copyOfRange(offset.coerceAtMost(payload.size), (offset + size).coerceAtMost(payload.size))
                val decoded = if (bytes.size == size) read(bytes) else Reading(null, FieldStatus.MISSING)
                add(FieldTrace(
                    name = name, offset = offset, size = size, rawHex = bytes.hex(),
                    binary = bytes.joinToString(" ") { it.unsigned().toString(2).padStart(8, '0') },
                    rule = rule, intermediate = decoded.intermediate, formula = decoded.formula,
                    value = decoded.value, status = decoded.status, assessment = decoded.assessment,
                ))
            }

            fun byte(name: String, offset: Int, rule: String, read: (Int) -> Reading) {
                trace(name, offset, 1, rule) { read(it[0].unsigned()) }
            }

            byte("固件代号", 1, "无符号字节，固件版本映射待确认") { Reading(it.toString()) }
            trace("协议 MAC", 2, 4, "按接收顺序拼接 MAC 后四字节") {
                val suffix = it.hex().replace(' ', ':')
                Reading("C4:D1:$suffix", formula = "C4:D1 + $suffix")
            }
            byte("时区", 6, "有符号 8 位整数，每单位 15 分钟") {
                val signed = it.toByte().toInt()
                val minutes = signed * 15
                val hours = (abs(minutes) / 60).toString().padStart(2, '0')
                val remainder = (abs(minutes) % 60).toString().padStart(2, '0')
                val sign = if (minutes < 0) "-" else "+"
                Reading("UTC$sign$hours:$remainder", formula = "$signed × 15 = $minutes 分钟")
            }
            byte("工作模式", 7, "bit[1:0]，bit[3] 保留") {
                val code = it and 0b11
                Reading(modes[code], if (code == 0) FieldStatus.INVALID else FieldStatus.VALID, intermediate = "编码 $code")
            }
            byte("时间同步", 7, "bit[2]") {
                val code = (it shr 2) and 1
                Reading(if (code == 1) "已同步" else "未同步", intermediate = "编码 $code")
            }
            byte("睡眠阶段", 7, "bit[7:4]") {
                val code = it shr 4
                if (code == 0) Reading(null, FieldStatus.INVALID, intermediate = "编码 $code")
                else enumerated(code, stages.getOrNull(code))
            }
            byte("电量", 8, "无符号字节，范围 0～100%，255 无效") { bounded(it, 0..100, "%", invalid255 = true) }
            byte("产品类型", 9, "bit[7:4]") { enumerated(it shr 4, products.getOrNull(it shr 4)) }
            byte("在离位状态", 9, "bit[3:0]") { enumerated(it and 0x0F, presenceStates[it and 0x0F]) }
            byte("BCG 信号质量", 10, "范围 0～100，默认可靠性门限 $DEFAULT_QUALITY_THRESHOLD") { value ->
                val assessment = "低于默认门限，可靠性降低".takeIf { value < DEFAULT_QUALITY_THRESHOLD }
                bounded(value, 0..100, invalid255 = true, assessment = assessment)
            }
            byte("心率", 11, "范围 50～200，255 无效，结合 BCG 信号质量") {
                bounded(it, 50..200, " bpm", invalid255 = true, assessment = signalAssessment)
            }
            byte("呼吸率", 12, "范围 0～100，255 无效，结合 BCG 信号质量") {
                bounded(it, 0..100, " 次/分", invalid255 = true, assessment = signalAssessment)
            }
            byte("HRV SDNN", 13, "范围 3～120，255 无效，结合在离位状态和 HRV 数据质量") {
                val assessment = hrvAssessment ?: "HRV 数据质量不可用".takeIf { raw(16) !in 0..100 }
                bounded(it, 3..120, invalid255 = true, assessment = assessment)
            }
            byte("收缩压", 14, "范围 80～180，254 无血压功能，255 无效") {
                pressure(it, 80..180, physiologicalAssessment)
            }
            byte("舒张压", 15, "范围 50～100，254 无血压功能，255 无效") {
                pressure(it, 50..100, physiologicalAssessment)
            }
            when (mode) {
                1 -> byte("电压", 16, "仓储模式，Data[16] 为单字节电压") {
                    val mv = it * 10 + 2000
                    if (it == 255) Reading(null, FieldStatus.INVALID)
                    else Reading("$mv mV", formula = "$it × 10 + 2000 = $mv mV")
                }
                2, 3 -> byte("HRV 数据质量", 16, "${modes[mode]}，范围 0～100，255 无效，结合在离位状态和 HRV SDNN") {
                    val assessment = hrvAssessment ?: "HRV SDNN 不可用".takeIf { raw(13) !in 3..120 }
                    bounded(it, 0..100, invalid255 = true, assessment = assessment)
                }
                else -> byte("模式相关字段", 16, "工作模式未定义 Data[16] 的含义") {
                    Reading("原始值 $it", FieldStatus.RESERVED, assessment = "工作模式未定义此字段")
                }
            }
        }
    }

    private fun enumerated(code: Int, value: String?) =
        Reading(value, if (value == null) FieldStatus.RESERVED else FieldStatus.VALID, intermediate = "编码 $code")

    private fun bounded(
        raw: Int,
        range: IntRange,
        unit: String = "",
        invalid255: Boolean = false,
        assessment: String? = null,
    ): Reading = when {
        invalid255 && raw == 255 -> Reading(null, FieldStatus.INVALID, intermediate = "原始值 $raw")
        raw !in range -> Reading(null, FieldStatus.OUT_OF_RANGE, intermediate = "原始值 $raw")
        else -> Reading("$raw$unit", assessment = assessment)
    }

    private fun pressure(raw: Int, range: IntRange, assessment: String?) =
        if (raw == 254) Reading(null, FieldStatus.NOT_SUPPORTED, intermediate = "原始值 $raw")
        else bounded(raw, range, " mmHg", invalid255 = true, assessment = assessment)
}
