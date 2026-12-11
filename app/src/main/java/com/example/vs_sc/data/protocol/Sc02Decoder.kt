package com.example.vs_sc.data.protocol

import com.example.vs_sc.data.ble.hex
import com.example.vs_sc.data.ble.unsigned
import java.util.Locale

internal object Sc02Decoder {
    data class Definition(val fieldTotal: Int, val documented: Int)

    val definitions = mapOf(0x02 to Definition(15, 16), 0x03 to Definition(17, 18))

    private val modes = listOf(null, "仓储", "性能", "省电")
    private val activities = listOf(
        "安静", "走路", "跑步", "平躺", "跌倒", "未知状态", "疑似跌倒", "倒立", "趴着", "左侧身", "右侧身",
    )

    private data class Calculation(
        val value: String?,
        val intermediate: String,
        val formula: String?,
        val statusIfNoValue: FieldStatus = FieldStatus.INVALID,
    )

    private class Fields(private val custom: ByteArray) {
        val traces = mutableListOf<FieldTrace>()

        fun field(
            name: String,
            offset: Int,
            size: Int,
            rule: String,
            calculate: (ByteArray) -> Calculation,
        ) {
            val end = (offset + size).coerceAtMost(custom.size)
            val bytes = if (offset < end) custom.copyOfRange(offset, end) else byteArrayOf()
            val calculation = if (bytes.size == size) calculate(bytes) else null
            traces.add(
                FieldTrace(
                    name, offset, size, bytes.hex(),
                    bytes.joinToString(" ") { it.unsigned().toString(2).padStart(8, '0') },
                    rule, calculation?.intermediate, calculation?.formula, calculation?.value,
                    when {
                        calculation == null -> FieldStatus.MISSING
                        calculation.value == null -> calculation.statusIfNoValue
                        else -> FieldStatus.VALID
                    },
                ),
            )
        }

        fun one(name: String, offset: Int, rule: String, calculate: (Int) -> Calculation) {
            field(name, offset, 1, rule) { calculate(it[0].unsigned()) }
        }

        fun mac(offset: Int) {
            field("设备 MAC 携带字段", offset, 4, "按广播顺序保留原始 4 字节") { bytes ->
                Calculation(bytes.hex(), bytes.hex(), null)
            }
        }

        fun unsignedShort(name: String, offset: Int, maximum: Int) {
            field(name, offset, 2, "无符号大端整数，范围 0～$maximum，65535 为无效值") { bytes ->
                val high = bytes[0].unsigned()
                val low = bytes[1].unsigned()
                val amount = high * 256 + low
                Calculation(amount.takeIf { it <= maximum }?.toString(), "高字节=$high，低字节=$low", "$high × 256 + $low = $amount")
            }
        }
    }

    fun decode(protocol: Int, custom: ByteArray): List<FieldTrace> = Fields(custom).apply {
        one("固件版本", 0, "无符号 8 位整数") { raw ->
            Calculation(raw.toString(), "raw=$raw", "unsigned(Byte 0) = $raw")
        }
        mac(1)
        one("时区 ID", 5, "bit7～bit3 为时区 ID") { raw ->
            val id = (raw shr 3) and 0x1F
            Calculation(if (id == 20) "$id（UTC+8 北京时区）" else id.toString(), "status=$raw，右移后=${raw shr 3}", "($raw >> 3) & 0x1F = $id")
        }
        one("时间校准", 5, "bit2 为时间校准标志") { raw ->
            val calibrated = (raw shr 2) and 1
            Calculation(if (calibrated == 1) "已校准" else "未校准", "status=$raw，右移后=${raw shr 2}", "($raw >> 2) & 0x01 = $calibrated")
        }
        one("工作模式", 5, "bit1～bit0 为工作模式编码，编码 0 为无效模式") { raw ->
            val mode = raw and 3
            Calculation(modes[mode], "status=$raw，模式编码=$mode", "$raw & 0x03 = $mode")
        }
        sensorFields(6)
        listOf("平均活动强度", "当前活动强度").forEachIndexed { index, name ->
            one(name, 11 + index, "bit7 保留，bit6～bit0 为 0～100，原始值 255 无效") { raw ->
                val value = (raw and 0x7F).takeIf { raw != 255 && it <= 100 }
                Calculation(value?.toString(), "raw=$raw，bit7=${raw shr 7}", "$raw & 0x7F = ${raw and 0x7F}")
            }
        }
        listOf("疲劳值", "压力值").forEachIndexed { index, name ->
            one(name, 13 + index, "有效范围 0～100，255 为协议无效值") { raw ->
                Calculation(raw.takeIf { it in 0..100 }?.toString(), "raw=$raw", "$raw ∈ [0, 100]：${raw in 0..100}")
            }
        }
        if (protocol == 0x03) {
            one("电压", 15, "2.00～3.30 V，每档 0.01 V") { raw ->
                val voltage = String.format(Locale.ROOT, "%.2f V", 2 + raw * 0.01)
                Calculation(voltage.takeIf { raw <= 130 }, "raw=$raw", "2 + $raw × 0.01 = $voltage")
            }
            one("运行时间百分比", 16, "有效范围 0～100，单位为 %") { raw ->
                Calculation(if (raw in 0..100) "$raw%" else null, "raw=$raw", "$raw ∈ [0, 100]：${raw in 0..100}")
            }
        }
    }.traces

    fun decodeAlarm(protocol: Int, custom: ByteArray): List<FieldTrace> = Fields(custom).apply {
        mac(0)
        if (protocol == 1) {
            sensorFields(4)
            unsignedShort("跌倒失重值", 9, 65534)
            unsignedShort("跌倒冲击力值", 11, 65534)
        } else {
            field("报警标志位", 4, 2, "bit0 跌倒，bit1 趴卧，bit2 睡醒，bit3 起床，bit4～15 保留") { bytes ->
                val flags = bytes[0].unsigned() * 256 + bytes[1].unsigned()
                val alarms = listOf("跌倒", "趴卧", "睡醒", "起床").filterIndexed { bit, _ -> flags and (1 shl bit) != 0 }
                val reserved = flags and 0xFFF0
                val value = when {
                    reserved != 0 -> (alarms + "保留标志 0x%04X".format(Locale.ROOT, reserved)).joinToString("、")
                    alarms.isEmpty() -> "无报警标志"
                    else -> alarms.joinToString("、")
                }
                Calculation(value, "0x${bytes.hex().replace(" ", "")}", null)
            }
            unsignedShort("跌倒失重值", 6, 65534)
            unsignedShort("跌倒冲击力值", 8, 65534)
            one("睡醒报警参数", 10, "保留，按原样显示") { raw ->
                Calculation(null, "raw=$raw", null, FieldStatus.RESERVED)
            }
            field("保留字段", 11, 2, "保留，按原样显示") { bytes ->
                Calculation(null, bytes.hex(), null, FieldStatus.RESERVED)
            }
        }
    }.traces

    private fun Fields.sensorFields(offset: Int) {
        field("温度", offset, 2, "高字节为 X，低字节 bit7 为温度区间标志，标志为 0 时 X < 200") { bytes ->
            val x = bytes[0].unsigned()
            val low = bytes[1].unsigned()
            val flag = (low shr 7) and 1
            val humidity = low and 0x7F
            val temperature = String.format(Locale.ROOT, "%.1f", x / 10.0 + 20 * flag)
            val formula = if (flag == 1) "$x / 10.0 + 20" else "$x / 10.0"
            Calculation("$temperature ℃".takeIf { x != 255 && (flag == 1 || x < 200) }, "X=$x，低字节=$low，bit7=($low >> 7) & 0x01 = $flag，湿度原始值=$humidity", "$formula = $temperature ℃")
        }
        field("湿度", offset, 2, "低字节 bit6～bit0 为湿度，有效范围 0～100%") { bytes ->
            val low = bytes[1].unsigned()
            val humidity = low and 0x7F
            Calculation("$humidity%".takeIf { humidity <= 100 }, "低字节=$low，湿度原始值=$humidity", "$low & 0x7F = $humidity")
        }
        one("电量", offset + 2, "bit7～bit4 为电量编码，编码 0～10 每档 10%") { raw ->
            val code = (raw shr 4) and 0x0F
            val value = if (code <= 10) "${code * 10}%" else null
            Calculation(value, "data=$raw，电量编码=$code", "($raw >> 4) & 0x0F = $code；" + if (value != null) "$code × 10% = $value" else "编码超出 0～10")
        }
        one("活动状态", offset + 2, "bit3～bit0 为活动状态编码") { raw ->
            val code = raw and 0x0F
            Calculation(
                activities.getOrNull(code),
                "data=$raw，活动编码=$code", "$raw & 0x0F = $code，查状态表",
                if (code >= activities.size && raw != 255) FieldStatus.RESERVED else FieldStatus.INVALID,
            )
        }
        unsignedShort("日活动量", offset + 3, 65_534)
    }
}
