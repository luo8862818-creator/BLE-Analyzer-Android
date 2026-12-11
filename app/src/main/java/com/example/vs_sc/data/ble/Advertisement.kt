package com.example.vs_sc.data.ble

private const val HEX_DIGITS = "0123456789ABCDEF"
private const val LOWER_HEX_DIGITS = "0123456789abcdef"

fun Byte.unsigned(): Int = toInt() and 0xFF

fun Int.hexByte(): String = "${HEX_DIGITS[(this shr 4) and 15]}${HEX_DIGITS[this and 15]}"

fun ByteArray.hex(): String = joinToString(" ") { it.unsigned().hexByte() }

internal fun ByteArray.compactHex(length: Int = size): String = buildString(length * 2) {
    for (index in 0 until length) {
        val byte = this@compactHex[index].unsigned()
        append(LOWER_HEX_DIGITS[byte shr 4])
        append(LOWER_HEX_DIGITS[byte and 15])
    }
}

internal fun ByteArray.advertisementLength(): Int {
    var offset = 0
    while (offset < size) {
        val length = this[offset].unsigned()
        // Android can pad the record after the last AD structure. Zeros inside a field are data.
        if (length == 0) return offset
        offset += length + 1
    }
    return size
}

class Advertisement(
    val address: String,
    val rssi: Int,
    val receivedAtMillis: Long,
    val receivedAtElapsedMillis: Long,
    raw: ByteArray,
    val appSequence: Long = 0,
    val deviceName: String? = null,
    val scanTimestampNanos: Long = receivedAtElapsedMillis * 1_000_000L,
    val callbackElapsedNanos: Long = receivedAtElapsedMillis * 1_000_000L,
    val callbackWallTimeMillis: Long = receivedAtMillis,
) {
    private val bytes = raw.copyOf()
    val raw: ByteArray get() = bytes.copyOf()
    internal val observationNanos: Long
        get() = scanTimestampNanos.takeIf { it in 1..callbackElapsedNanos } ?: callbackElapsedNanos
}

data class AdStructure(val offset: Int, val length: Int, val type: Int, val data: ByteArray) {
    val meaning: String get() = when (type) {
        0x01 -> "标志（Flags）"
        0x02, 0x03 -> "16 位服务 UUID"
        0x04, 0x05 -> "32 位服务 UUID"
        0x06, 0x07 -> "128 位服务 UUID"
        0x08 -> "缩短本地名称"
        0x09 -> "完整本地名称"
        0x0A -> "发射功率"
        0x16, 0x20, 0x21 -> "服务数据"
        0xFF -> "厂商自定义数据"
        else -> "其他 AD 类型"
    }

    val localName: String? get() = if (type == 0x08 || type == 0x09) {
        data.toString(Charsets.UTF_8)
    } else null
}

data class AdParseResult(
    val structures: List<AdStructure>,
    val errors: List<String>,
    val paddingOffset: Int? = null,
) {
    val localName: String? get() {
        val complete = structures.firstOrNull { it.type == 0x09 && it.data.size == it.length - 1 }
        val shortened = structures.firstOrNull { it.type == 0x08 && it.data.size == it.length - 1 }
        return (complete ?: shortened)?.localName
    }
}

object AdStructureParser {
    fun parse(raw: ByteArray): AdParseResult {
        val structures = mutableListOf<AdStructure>()
        val errors = mutableListOf<String>()
        var offset = 0
        while (offset < raw.size) {
            val length = raw[offset].unsigned()
            if (length == 0) return AdParseResult(structures, errors, offset)

            val end = offset + 1 + length
            if (offset + 1 < raw.size) {
                structures += AdStructure(
                    offset, length, raw[offset + 1].unsigned(),
                    raw.copyOfRange(offset + 2, end.coerceAtMost(raw.size)),
                )
            }
            if (end > raw.size) {
                errors += "AD 结构长度错误（偏移 ${offset}）：Length=${length}，实际剩余 ${raw.size - offset - 1} 字节"
                break
            }
            offset = end
        }
        return AdParseResult(structures, errors)
    }
}
