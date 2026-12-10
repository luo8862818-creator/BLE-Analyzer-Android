package com.example.vs_sc.data.protocol

import com.example.vs_sc.data.ble.AdParseResult
import com.example.vs_sc.data.ble.AdStructure
import com.example.vs_sc.data.ble.hexByte
import com.example.vs_sc.data.ble.unsigned

data class ManufacturerData(val structure: AdStructure) {
    val identifier: ByteArray get() = structure.data.take(2).toByteArray()
    val isVs: Boolean get() = identifier.contentEquals(byteArrayOf(0x56, 0x53))
    val protocol: Int? get() = if (isVs) structure.data.getOrNull(2)?.unsigned() else null
    val custom: ByteArray get() = structure.data.drop(3).toByteArray()
}

fun AdParseResult.manufacturers(): List<ManufacturerData> =
    structures.filter { it.type == 0xFF }.map(::ManufacturerData)

enum class BroadcastFormat(val label: String, val isTelemetry: Boolean = false) {
    MANUFACTURER("普通传感广播", true),
    WINDOWS("Windows 模拟传感广播", true),
    ALARM("报警数据广播"),
    ALARM_BEACON("报警 iBeacon"),
    SM02_TELEMETRY("SM02 传感广播", true),
}

data class BroadcastPayload(val structure: AdStructure, val format: BroadcastFormat) {
    val protocol: Int? get() = structure.data.getOrNull(2)?.unsigned()
    val bytes: ByteArray get() = structure.data.drop(3).toByteArray()
    val offset: Int get() = structure.offset + 5
    val dataType: Int? get() = if (format == BroadcastFormat.SM02_TELEMETRY) {
        structure.data.getOrNull(3)?.unsigned()
    } else null
}

enum class PacketStatus(val label: String) {
    SUCCESS("解析成功"),
    PARTIAL("部分解析"),
    ERROR("解析失败"),
    UNSUPPORTED("不支持的协议"),
    NO_DATA("仅广播信息"),
}

enum class FieldStatus(val label: String) {
    VALID("有效"),
    INVALID("协议定义的无效值"),
    MISSING("字节缺失"),
    RESERVED("协议保留"),
    OUT_OF_RANGE("超出协议范围"),
    NOT_SUPPORTED("无血压功能"),
    UNCONFIRMED("待研发确认"),
}

data class FieldTrace(
    val name: String,
    val offset: Int,
    val size: Int,
    val rawHex: String,
    val binary: String,
    val rule: String,
    val intermediate: String?,
    val formula: String?,
    val value: String?,
    val status: FieldStatus,
    val assessment: String? = null,
) {
    val offsetLabel: String get() = if (size == 1) "Byte $offset" else "Byte $offset–${offset + size - 1}"
}

data class ProtocolResult(
    val ad: AdParseResult,
    val manufacturers: List<ManufacturerData>,
    val protocol: Int?,
    val status: PacketStatus,
    val fields: List<FieldTrace> = emptyList(),
    val errors: List<String> = emptyList(),
    val warnings: List<String> = emptyList(),
    val length: CustomLength? = null,
    val payload: BroadcastPayload? = null,
    val format: BroadcastFormat? = payload?.format,
) {
    val isTelemetry: Boolean get() = format?.isTelemetry == true
    val dataType: Int? get() = payload?.dataType
}

data class CustomLength(val actual: Int, val fieldTotal: Int, val documented: Int)

object ProtocolDecoder {
    internal fun serviceFormat(structure: AdStructure): BroadcastFormat? {
        if (structure.type != 0x16 || structure.data.size < 2) return null
        val first = structure.data[0].unsigned()
        val second = structure.data[1].unsigned()
        return when {
            first == 0x53 && second == 0x43 -> BroadcastFormat.ALARM
            first == 0x56 && second == 0x53 -> BroadcastFormat.WINDOWS
            first == 0x53 && second == 0x56 -> BroadcastFormat.WINDOWS
            else -> null
        }
    }

    fun decode(deviceType: String, ad: AdParseResult): ProtocolResult {
        val manufacturers = ad.manufacturers()
        val matches = manufacturers.filter { it.isVs }
        if (deviceType == "SM02") return decodeSm02(ad, manufacturers, matches)
        val servicePayloads = if (deviceType == "SC02") {
            ad.structures.mapNotNull { structure -> serviceFormat(structure)?.let { BroadcastPayload(structure, it) } }
        } else emptyList()
        val payload = matches.singleOrNull()?.let { BroadcastPayload(it.structure, BroadcastFormat.MANUFACTURER) }
            ?: servicePayloads.singleOrNull()?.takeIf { matches.isEmpty() }
        val protocol = payload?.protocol
        val errors = ad.errors.toMutableList()
        val base = ProtocolResult(ad, manufacturers, protocol, PacketStatus.ERROR, errors = errors, payload = payload)
        if (payload == null && matches.isEmpty() && servicePayloads.isEmpty() && errors.isEmpty()) {
            if (deviceType == "SC02" && manufacturers.any { it.isSc02AlarmBeacon() }) {
                return base.copy(status = PacketStatus.SUCCESS, format = BroadcastFormat.ALARM_BEACON)
            }
            if (ad.structures.all { it.type in 0x01..0x0A }) {
                return base.copy(status = PacketStatus.NO_DATA)
            }
        }
        when {
            matches.size > 1 -> errors += "存在多条 VS 厂商数据，无法确定协议对应的字段"
            payload == null && servicePayloads.size > 1 -> errors += "存在多条 SC02 服务数据，无法确定协议对应的字段"
            payload == null && manufacturers.isNotEmpty() -> errors += "厂商标识不匹配（预期 56 53，即 VS）"
            payload == null && errors.isEmpty() -> errors += "未找到 SC02 传感或报警数据"
            payload != null && protocol == null -> errors += "${payload.format.label}缺少协议号"
        }
        if (payload == null || protocol == null) return base
        if (payload.format == BroadcastFormat.ALARM) {
            return decodeAlarm(base, protocol, payload.bytes)
        }
        val definition = Sc02Decoder.definitions[protocol]
        if (deviceType != "SC02" || definition == null) {
            return base.copy(
                status = PacketStatus.UNSUPPORTED,
                errors = errors + "不支持的协议号 0x${protocol.hexByte()}",
            )
        }

        val custom = payload.bytes
        val length = CustomLength(custom.size, definition.fieldTotal, definition.documented)
        val warnings = mutableListOf(
            "协议文档声明长度与字段长度合计不一致（声明 ${length.documented} 字节，字段合计 ${length.fieldTotal} 字节）",
        )
        if (length.actual != length.fieldTotal && length.actual != length.documented) {
            errors += "Custom Data 长度不匹配（实际 ${length.actual} 字节，字段合计 ${length.fieldTotal} 字节，文档声明 ${length.documented} 字节）"
        }
        if (length.actual > length.fieldTotal) {
            val extra = custom.copyOfRange(length.fieldTotal, custom.size)
            warnings += "Byte ${length.fieldTotal} 起的字节无字段定义，保留在 Custom Data 中（共 ${extra.size} 字节）"
        }
        val fields = Sc02Decoder.decode(protocol, custom)
        val status = when {
            errors.isEmpty() -> PacketStatus.SUCCESS
            fields.any { it.status != FieldStatus.MISSING } -> PacketStatus.PARTIAL
            else -> PacketStatus.ERROR
        }
        return base.copy(status = status, fields = fields, errors = errors, warnings = warnings, length = length)
    }

    private fun decodeSm02(
        ad: AdParseResult,
        manufacturers: List<ManufacturerData>,
        matches: List<ManufacturerData>,
    ): ProtocolResult {
        val payload = matches.singleOrNull()?.let { BroadcastPayload(it.structure, BroadcastFormat.SM02_TELEMETRY) }
        val protocol = payload?.protocol
        val base = ProtocolResult(ad, manufacturers, protocol, PacketStatus.ERROR,
            errors = ad.errors, payload = payload, format = null)
        if (payload == null) {
            val error = when {
                matches.size > 1 -> "存在多条 VS 厂商数据，无法确定 SM02 广播内容"
                manufacturers.isNotEmpty() -> "厂商标识不匹配（预期 56 53，即 VS）"
                ad.structures.any { it.type !in 0x01..0x0A } -> "未找到 SM02 的 VS 厂商数据"
                else -> null
            }
            return when {
                error != null -> base.copy(errors = base.errors + error)
                base.errors.isEmpty() -> base.copy(status = PacketStatus.NO_DATA)
                else -> base
            }
        }
        if (protocol == null) return base.copy(errors = base.errors + "SM02 广播缺少协议号")
        if (protocol != Sm02Decoder.PROTOCOL) {
            return base.copy(status = PacketStatus.UNSUPPORTED,
                errors = base.errors + "不支持的 SM02 协议号 0x${protocol.hexByte()}")
        }
        val dataType = payload.dataType
        if (dataType != null && dataType != Sm02Decoder.DATA_TYPE) {
            return base.copy(status = PacketStatus.UNSUPPORTED,
                errors = base.errors + "不支持的 SM02 Data Type 0x${dataType.hexByte()}")
        }
        val bytes = payload.bytes
        val expected = Sm02Decoder.PAYLOAD_LENGTH
        val errors = base.errors.toMutableList()
        val warnings = mutableListOf<String>()
        when {
            dataType == null -> errors += "SM02 广播缺少 Data Type"
            bytes.size < expected -> errors += "SM02 Data Value 长度不足（实际 ${bytes.size - 1} 字节，预期 ${expected - 1} 字节）"
            bytes.size > expected -> warnings += "额外的 ${bytes.size - expected} 字节保留在原始广播中"
        }
        val fields = if (dataType == null) emptyList() else Sm02Decoder.decode(bytes)
        if (bytes.getOrNull(10)?.unsigned() in 0 until Sm02Decoder.DEFAULT_QUALITY_THRESHOLD) {
            warnings += Sm02Decoder.LOW_QUALITY
        }
        val status = when {
            errors.isEmpty() -> PacketStatus.SUCCESS
            fields.any { it.status != FieldStatus.MISSING } -> PacketStatus.PARTIAL
            else -> PacketStatus.ERROR
        }
        return base.copy(status = status, fields = fields, errors = errors, warnings = warnings,
            length = CustomLength(bytes.size, expected, expected),
            format = payload.format.takeIf { dataType != null })
    }

    private fun decodeAlarm(base: ProtocolResult, protocol: Int, custom: ByteArray): ProtocolResult {
        if (protocol !in 1..2) {
            return base.copy(
                status = PacketStatus.UNSUPPORTED,
                errors = base.errors + "不支持的报警协议号 0x${protocol.hexByte()}",
            )
        }
        val errors = if (custom.size == 13) base.errors else
            base.errors + "报警数据长度不匹配（实际 ${custom.size} 字节，预期 13 字节）"
        val fields = Sc02Decoder.decodeAlarm(protocol, custom)
        val status = when {
            errors.isEmpty() -> PacketStatus.SUCCESS
            fields.any { it.status != FieldStatus.MISSING } -> PacketStatus.PARTIAL
            else -> PacketStatus.ERROR
        }
        return base.copy(status = status, fields = fields, errors = errors, length = CustomLength(custom.size, 13, 13))
    }

    private fun ManufacturerData.isSc02AlarmBeacon(): Boolean {
        val data = structure.data
        // The UUID is configurable. The iBeacon header, Major, Minor and power are fixed in §1.4.
        return data.size == 25 && data.copyOfRange(0, 4).contentEquals(byteArrayOf(0x4C, 0, 2, 0x15)) &&
            data.copyOfRange(20, 25).contentEquals(byteArrayOf(0, 1, 0, 1, 0xC5.toByte()))
    }
}
