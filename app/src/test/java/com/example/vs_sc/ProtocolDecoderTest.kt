package com.example.vs_sc

import com.example.vs_sc.data.ble.AdStructureParser
import com.example.vs_sc.data.ble.hex
import com.example.vs_sc.data.protocol.BroadcastFormat
import com.example.vs_sc.data.protocol.FieldStatus
import com.example.vs_sc.data.protocol.PacketStatus
import com.example.vs_sc.data.protocol.ProtocolDecoder
import com.example.vs_sc.data.protocol.ProtocolResult
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal const val SC02_SAMPLE =
    "02 01 06 05 09 53 43 30 32 13 FF 56 53 02 14 01 00 06 3D A6 85 AE AA 18 DC 0F 00 0F 02"

internal const val SC02_ALARM_SAMPLE =
    "02 01 06 05 09 53 43 30 32 03 03 53 43 11 16 53 43 02 01 00 06 3D 00 01 00 7A 08 BA FF FF FF"

internal const val SC02_ALARM_BEACON =
    "02 01 06 1A FF 4C 00 02 15 4F 21 C9 49 BF A0 4F BC 90 74 1D 65 AA 38 45 C4 00 01 00 01 C5"

internal const val SM02_SAMPLE =
    "02 01 06 05 09 53 4D 30 32 15 FF 56 53 01 03 19 06 FF FF 15 14 35 64 43 21 48 0E 3F 6A 44 26"

internal fun sm02Raw(vararg changes: Pair<Int, Int>): ByteArray = bytes(SM02_SAMPLE).apply {
    for ((offset, value) in changes) this[14 + offset] = value.toByte()
}

internal fun bytes(hex: String): ByteArray = hex.trim().split(Regex("\\s+"))
    .map { it.toInt(16).toByte() }.toByteArray()

internal fun sc02Raw(protocol: Int, custom: ByteArray): ByteArray =
    bytes("02 01 06 05 09 53 43 30 32") +
        byteArrayOf((custom.size + 4).toByte(), 0xFF.toByte(), 0x56, 0x53, protocol.toByte()) + custom

class ProtocolDecoderTest {
    private val sampleCustom = bytes("14 01 00 06 3D A6 85 AE AA 18 DC 0F 00 0F 02")

    @Test
    fun paddedTelemetryFromReportUsesAdLengthAndKeepsInternalZeros() {
        val raw = bytes("02 01 06 05 09 53 43 30 32 13 FF 56 53 02 14 01 00 06 3D A6 22 B9 AA 00 08 2D 00 00 07")
            .copyOf(62)
        val result = decode(raw)
        assertEquals(29, result.ad.paddingOffset)
        assertEquals(BroadcastFormat.MANUFACTURER, result.format)
        assertEquals(PacketStatus.SUCCESS, result.status)
        assertEquals(15, result.length?.actual)
        field(result, "温度", 6, "22 B9", "23.4 ℃")
        field(result, "湿度", 6, "22 B9", "57%")
        field(result, "日活动量", 9, "00 08", "8")
        field(result, "当前活动强度", 12, "00", "0")
        field(result, "压力值", 14, "07", "7")
    }

    @Test
    fun screenshotIsAlarmV2AndDoesNotDecodeTelemetry() {
        val result = decode(bytes(SC02_ALARM_SAMPLE).copyOf(62))
        assertEquals(31, result.ad.paddingOffset)
        assertEquals(18, result.payload?.offset)
        assertEquals(BroadcastFormat.ALARM, result.format)
        assertEquals(2, result.protocol)
        assertEquals(PacketStatus.SUCCESS, result.status)
        assertTrue(result.manufacturers.isEmpty())
        assertTrue(result.errors.isEmpty())
        field(result, "报警标志位", 4, "00 01", "跌倒")
        field(result, "跌倒失重值", 6, "00 7A", "122")
        field(result, "跌倒冲击力值", 8, "08 BA", "2234")
        field(result, "睡醒报警参数", 10, "FF", null, FieldStatus.RESERVED)
        field(result, "保留字段", 11, "FF FF", null, FieldStatus.RESERVED)
        assertTrue(result.fields.none { it.name == "温度" || it.name == "湿度" || it.name == "电量" })
    }

    @Test
    fun alarmV1ReusesSensorRulesAtAlarmOffsetsAndHandlesMissingData() {
        val v1 = decode(bytes("11 16 53 43 01 01 00 06 3D 85 AE AA 18 DC FF FF 00 05"))
        assertEquals(PacketStatus.SUCCESS, v1.status)
        field(v1, "温度", 4, "85 AE", "33.3 ℃")
        field(v1, "电量", 6, "AA", "100%")
        field(v1, "跌倒失重值", 9, "FF FF", null, FieldStatus.INVALID)
        field(v1, "跌倒冲击力值", 11, "00 05", "5")
        val truncated = decode(bytes(SC02_ALARM_SAMPLE).copyOf(27))
        assertEquals(PacketStatus.PARTIAL, truncated.status)
        assertTrue(truncated.errors.any { it.contains("报警数据长度不匹配") })
        field(truncated, "跌倒冲击力值", 8, "08", null, FieldStatus.MISSING)
        assertEquals(PacketStatus.UNSUPPORTED, decode(bytes("04 16 53 43 07")).status)
    }

    @Test
    fun windowsServiceUsesTelemetrySchemaAndBeaconHasNoSensorFields() {
        for (identifier in listOf("56 53", "53 56")) {
            val result = decode(bytes("13 16 $identifier 02") + sampleCustom)
            assertEquals(BroadcastFormat.WINDOWS, result.format)
            assertEquals(PacketStatus.SUCCESS, result.status)
            assertEquals(decode(bytes(SC02_SAMPLE)).fields, result.fields)
        }
        val unrelated = decode(bytes("13 16 54 43 02") + sampleCustom)
        assertEquals(PacketStatus.ERROR, unrelated.status)
        assertTrue(unrelated.fields.isEmpty())

        val beacon = decode(bytes(SC02_ALARM_BEACON))
        assertEquals(BroadcastFormat.ALARM_BEACON, beacon.format)
        assertEquals(PacketStatus.SUCCESS, beacon.status)
        assertTrue(beacon.fields.isEmpty())
        assertTrue(beacon.errors.isEmpty())
    }

    @Test
    fun capturedV2AdvertisementMatchesEveryFieldAndOffset() {
        val result = decode(bytes(SC02_SAMPLE))
        assertEquals("SC02", result.ad.localName)
        assertEquals(listOf(0, 3, 9), result.ad.structures.map { it.offset })
        assertEquals(listOf(2, 5, 19), result.ad.structures.map { it.length })
        assertEquals(listOf(1, 9, 255), result.ad.structures.map { it.type })
        val vendor = result.manufacturers.single()
        assertTrue(vendor.isVs)
        assertArrayEquals(bytes("56 53"), vendor.identifier)
        assertArrayEquals(sampleCustom, vendor.custom)
        assertEquals(2, result.protocol)
        assertEquals(PacketStatus.SUCCESS, result.status)
        assertEquals(15, result.length?.actual)
        assertEquals(15, result.length?.fieldTotal)
        assertEquals(16, result.length?.documented)
        assertTrue(result.warnings.single().contains("不一致"))

        field(result, "固件版本", 0, "14", "20")
        field(result, "设备 MAC 携带字段", 1, "01 00 06 3D", "01 00 06 3D")
        field(result, "时区 ID", 5, "A6", "20（UTC+8 北京时区）")
        field(result, "时间校准", 5, "A6", "已校准")
        field(result, "工作模式", 5, "A6", "性能")
        field(result, "温度", 6, "85 AE", "33.3 ℃")
        field(result, "湿度", 6, "85 AE", "46%")
        field(result, "电量", 8, "AA", "100%")
        field(result, "活动状态", 8, "AA", "右侧身")
        field(result, "日活动量", 9, "18 DC", "6364")
        field(result, "平均活动强度", 11, "0F", "15")
        field(result, "当前活动强度", 12, "00", "0")
        field(result, "疲劳值", 13, "0F", "15")
        field(result, "压力值", 14, "02", "2")
        val temperature = result.fields.single { it.name == "温度" }
        assertEquals("10000101 10101110", temperature.binary)
        assertTrue(temperature.intermediate.orEmpty().contains("bit7=(174 >> 7) & 0x01 = 1"))
        assertEquals("133 / 10.0 + 20 = 33.3 ℃", temperature.formula)
        assertEquals("24 × 256 + 220 = 6364", result.fields.single { it.name == "日活动量" }.formula)
    }

    @Test
    fun v3DecodesAdditionalFieldsAndKeepsExtraDocumentedByteUninterpreted() {
        val custom = sampleCustom + bytes("32 64")
        val result = decode(sc02Raw(3, custom))
        assertEquals(PacketStatus.SUCCESS, result.status)
        assertEquals(17, result.length?.fieldTotal)
        assertEquals(18, result.length?.documented)
        assertTrue(result.warnings.single().contains("不一致"))
        field(result, "电压", 15, "32", "2.50 V")
        field(result, "运行时间百分比", 16, "64", "100%")
        val documentary = decode(sc02Raw(3, custom + bytes("AB")))
        assertEquals(PacketStatus.SUCCESS, documentary.status)
        assertTrue(documentary.errors.isEmpty())
        assertTrue(documentary.warnings.any { it.contains("Byte 17") })
        assertEquals("AB", documentary.manufacturers.single().custom.takeLast(1).toByteArray().hex())
        assertEquals(result.fields, documentary.fields)
        assertEquals(PacketStatus.SUCCESS, decode(sc02Raw(2, sampleCustom + bytes("88"))).status)
    }

    @Test
    fun invalidValuesAndValidZeroAreDistinguished() {
        val custom = bytes("FF 01 00 06 3D 00 00 00 FB FF FF FF 80 FF 65 FF FF")
        val result = decode(sc02Raw(3, custom))
        assertEquals(PacketStatus.SUCCESS, result.status)
        field(result, "固件版本", 0, "FF", "255")
        field(result, "时区 ID", 5, "00", "0")
        field(result, "时间校准", 5, "00", "未校准")
        field(result, "工作模式", 5, "00", null, FieldStatus.INVALID)
        field(result, "温度", 6, "00 00", "0.0 ℃")
        field(result, "湿度", 6, "00 00", "0%")
        field(result, "电量", 8, "FB", null, FieldStatus.INVALID)
        field(result, "活动状态", 8, "FB", null, FieldStatus.RESERVED)
        field(result, "日活动量", 9, "FF FF", null, FieldStatus.INVALID)
        field(result, "平均活动强度", 11, "FF", null, FieldStatus.INVALID)
        field(result, "当前活动强度", 12, "80", "0")
        field(result, "疲劳值", 13, "FF", null, FieldStatus.INVALID)
        field(result, "压力值", 14, "65", null, FieldStatus.INVALID)
        field(result, "电压", 15, "FF", null, FieldStatus.INVALID)
        field(result, "运行时间百分比", 16, "FF", null, FieldStatus.INVALID)
    }

    @Test
    fun dailyActivityAcceptsAllUnsignedValuesExceptTheSentinel() {
        for (protocol in listOf(2, 3)) {
            val template = if (protocol == 2) sampleCustom else sampleCustom + bytes("32 64")
            for (value in listOf(0, 64_999, 65_000, 65_001, 65_534, 65_535)) {
                val custom = template.copyOf()
                custom[9] = (value ushr 8).toByte()
                custom[10] = value.toByte()
                val valid = value != 65_535
                field(decode(sc02Raw(protocol, custom)), "日活动量", 9, custom.copyOfRange(9, 11).hex(),
                    value.toString().takeIf { valid }, if (valid) FieldStatus.VALID else FieldStatus.INVALID)
            }
        }
    }

    @Test
    fun activityAndBatteryLookupCoversEveryNibbleAndTemperatureUsesBothRanges() {
        val activities = listOf("安静", "走路", "跑步", "平躺", "跌倒", "未知状态", "疑似跌倒", "倒立", "趴着", "左侧身", "右侧身")
        for (code in 0..15) {
            val custom = sampleCustom.copyOf()
            custom[8] = (code * 17).toByte()
            custom[7] = 0x2E
            val result = decode(sc02Raw(2, custom))
            val raw = byteArrayOf(custom[8]).hex()
            field(result, "电量", 8, raw, if (code <= 10) "${code * 10}%" else null,
                if (code <= 10) FieldStatus.VALID else FieldStatus.INVALID)
            val activityStatus = when {
                code < activities.size -> FieldStatus.VALID
                raw == "FF" -> FieldStatus.INVALID
                else -> FieldStatus.RESERVED
            }
            field(result, "活动状态", 8, raw, activities.getOrNull(code), activityStatus)
            field(result, "温度", 6, "85 2E", "13.3 ℃")
        }
    }

    @Test
    fun everyShortPayloadIsBoundsCheckedAndOnlyCompleteFieldsAreParsed() {
        for (protocol in listOf(2, 3)) {
            val custom = if (protocol == 2) sampleCustom else sampleCustom + bytes("AA BB")
            for (length in 0 until custom.size) {
                val result = decode(sc02Raw(protocol, custom.copyOf(length)))
                assertEquals("protocol=$protocol length=$length", if (length == 0) PacketStatus.ERROR else PacketStatus.PARTIAL, result.status)
                assertTrue(result.errors.any { it.contains("长度不匹配") })
                for (trace in result.fields) {
                    val missing = trace.offset + trace.size > length
                    assertEquals("${trace.name} at ${trace.offsetLabel} raw=${trace.rawHex}", missing, trace.status == FieldStatus.MISSING)
                }
            }
            val oversized = decode(sc02Raw(protocol, custom + bytes("AA BB CC")))
            assertEquals(PacketStatus.PARTIAL, oversized.status)
            assertTrue(oversized.errors.any { it.contains("长度不匹配") })
        }
    }

    @Test
    fun malformedAdAndUnsupportedOrMissingManufacturersRetainDiagnostics() {
        val truncated = decode(bytes(SC02_SAMPLE).dropLast(1).toByteArray())
        assertEquals(PacketStatus.PARTIAL, truncated.status)
        assertTrue(truncated.errors.any { it.contains("AD 结构长度错误") })
        field(truncated, "压力值", 14, "", null, FieldStatus.MISSING)
        assertTrue(decode(bytes("04")).errors.any { it.contains("AD 结构长度错误") })
        val flagsOnly = decode(bytes("02 01 06"))
        assertEquals(PacketStatus.NO_DATA, flagsOnly.status)
        assertTrue(flagsOnly.errors.isEmpty())
        assertTrue(decode(bytes("04 FF 12 34 02")).errors.any { it.contains("厂商标识不匹配") })
        assertEquals(PacketStatus.SUCCESS, decode(bytes("04 FF 12 34 02") + bytes(SC02_SAMPLE)).status)
        assertTrue(decode(bytes("03 FF 56 53")).errors.any { it.contains("缺少协议号") })
        assertTrue(decode(bytes(SC02_SAMPLE) + bytes("04 FF 56 53 03")).errors.any { it.contains("多条 VS") })
        val unknown = decode(sc02Raw(0xFE, sampleCustom))
        assertEquals(PacketStatus.UNSUPPORTED, unknown.status)
        assertEquals(0xFE, unknown.protocol)
        assertTrue(unknown.fields.isEmpty())
        assertTrue(unknown.errors.any { it.contains("0xFE") })
    }

    @Test
    fun supportsShortNamesPaddingAndSm02WithoutGuessingFields() {
        val shortName = bytes("05 08 53 4D 30 32 00 00 00")
        val ad = AdStructureParser.parse(shortName)
        assertEquals("SM02", ad.localName)
        assertEquals(6, ad.paddingOffset)
        assertFalse(ad.structures.isEmpty())
        val fullWins = AdStructureParser.parse(bytes("05 08 53 4D 30 32 05 09 53 43 30 32"))
        assertEquals("SC02", fullWins.localName)
        val sm02 = ProtocolDecoder.decode("SM02", AdStructureParser.parse(bytes(SC02_SAMPLE)))
        assertEquals(PacketStatus.UNSUPPORTED, sm02.status)
        assertTrue(sm02.fields.isEmpty())
        assertTrue(sm02.errors.any { it.contains("不支持的 SM02 协议号") })
        val withoutVendor = ProtocolDecoder.decode("SM02", ad)
        assertNull(withoutVendor.protocol)
        assertEquals(PacketStatus.NO_DATA, withoutVendor.status)
    }

    @Test
    fun sm02SampleMatchesEveryFieldAndPayloadOffset() {
        val raw = sm02Raw()
        val result = decodeSm02(raw)
        assertEquals(PacketStatus.SUCCESS, result.status)
        assertEquals(BroadcastFormat.SM02_TELEMETRY, result.format)
        assertEquals(1, result.protocol)
        assertEquals(3, result.dataType)
        assertEquals(17, result.length?.actual)
        assertEquals(14, result.payload?.offset)
        assertArrayEquals(raw.copyOfRange(14, 31), result.payload?.bytes)
        assertEquals(16, result.fields.size)
        field(result, "固件代号", 1, "19", "25")
        field(result, "协议 MAC", 2, "06 FF FF 15", "C4:D1:06:FF:FF:15")
        field(result, "时区", 6, "14", "UTC+05:00")
        field(result, "工作模式", 7, "35", "仓储模式")
        field(result, "时间同步", 7, "35", "已同步")
        field(result, "睡眠阶段", 7, "35", "浅睡")
        field(result, "电量", 8, "64", "100%")
        field(result, "产品类型", 9, "43", "睡眠带")
        field(result, "在离位状态", 9, "43", "体动")
        field(result, "BCG 信号质量", 10, "21", "33")
        field(result, "心率", 11, "48", "72 bpm")
        field(result, "呼吸率", 12, "0E", "14 次/分")
        field(result, "HRV SDNN", 13, "3F", "63")
        field(result, "收缩压", 14, "6A", "106 mmHg")
        field(result, "舒张压", 15, "44", "68 mmHg")
        field(result, "电压", 16, "26", "2380 mV")
        assertEquals("00110101", result.fields.single { it.name == "工作模式" }.binary)
        assertEquals("20 × 15 = 300 分钟", result.fields.single { it.name == "时区" }.formula)
        assertEquals("38 × 10 + 2000 = 2380 mV", result.fields.last().formula)
        assertTrue(result.warnings.any { it.contains("可靠性降低") })
        assertTrue(result.fields.filter { it.offset in 11..15 }.all { it.assessment?.contains("待研发确认") == true })
        for (trace in result.fields) {
            val absolute = result.payload!!.offset + trace.offset
            assertEquals(trace.rawHex, raw.copyOfRange(absolute, absolute + trace.size).hex())
        }
    }

    @Test
    fun sm02RejectsWrongIdentifiersAndDistinguishesMissingAndExtraBytes() {
        val wrongVendor = decodeSm02(sm02Raw().apply { this[11] = 0x53 })
        val wrongProtocol = decodeSm02(sm02Raw().apply { this[13] = 2 })
        val wrongType = decodeSm02(sm02Raw(0 to 2))
        val duplicate = decodeSm02(sm02Raw() + bytes("04 FF 56 53 01"))
        assertEquals(PacketStatus.ERROR, wrongVendor.status)
        assertEquals(PacketStatus.UNSUPPORTED, wrongProtocol.status)
        assertEquals(PacketStatus.UNSUPPORTED, wrongType.status)
        assertEquals(2, wrongType.dataType)
        assertEquals(PacketStatus.ERROR, duplicate.status)
        assertTrue(duplicate.errors.any { it.contains("多条 VS") })
        for (result in listOf(wrongVendor, wrongProtocol, wrongType, duplicate)) {
            assertFalse(result.isTelemetry)
            assertTrue(result.fields.isEmpty())
        }
        val noType = decodeSm02(sm02Raw().copyOf(14).apply { this[9] = 4 })
        assertEquals(PacketStatus.ERROR, noType.status)
        assertTrue(noType.errors.any { it.contains("缺少 Data Type") })
        val truncated = decodeSm02(sm02Raw().copyOf(18))
        assertEquals(PacketStatus.PARTIAL, truncated.status)
        field(truncated, "协议 MAC", 2, "06 FF", null, FieldStatus.MISSING)
        field(truncated, "模式相关字段", 16, "", null, FieldStatus.MISSING)
        val shortAd = decodeSm02(sm02Raw().copyOf(30).apply { this[9] = 0x14 })
        assertEquals(PacketStatus.PARTIAL, shortAd.status)
        field(shortAd, "电压", 16, "", null, FieldStatus.MISSING)
        val extra = decodeSm02((sm02Raw() + bytes("AB")).apply { this[9] = 0x16 })
        assertEquals(PacketStatus.SUCCESS, extra.status)
        assertEquals(18, extra.length?.actual)
        assertTrue(extra.warnings.any { it.contains("额外的 1 字节") })
        field(extra, "电压", 16, "26", "2380 mV")
    }

    @Test
    fun sm02NumericBoundariesDistinguishSentinelsAndOutOfRangeValues() {
        data class Bounds(val name: String, val offset: Int, val normal: IntRange, val invalid255: Boolean)
        val bounds = listOf(
            Bounds("电量", 8, 0..100, true), Bounds("BCG 信号质量", 10, 0..100, true),
            Bounds("心率", 11, 50..200, true), Bounds("呼吸率", 12, 0..100, true),
            Bounds("HRV SDNN", 13, 3..120, true), Bounds("收缩压", 14, 80..180, true),
            Bounds("舒张压", 15, 50..100, true), Bounds("HRV 数据质量", 16, 0..100, true),
        )
        for ((name, offset, normal, invalid255) in bounds) {
            val samples = listOf(normal.first - 1, normal.first, normal.last, normal.last + 1, 254, 255)
            for (sample in samples.filter { it >= 0 }) {
                val result = decodeSm02(sm02Raw(7 to 2, offset to sample))
                val field = result.fields.single { it.name == name }
                val expected = when {
                    sample in normal -> FieldStatus.VALID
                    sample == 254 && offset in 14..15 -> FieldStatus.NOT_SUPPORTED
                    sample == 255 && invalid255 -> FieldStatus.INVALID
                    else -> FieldStatus.OUT_OF_RANGE
                }
                assertEquals("$name raw=$sample", expected, field.status)
                assertEquals(expected == FieldStatus.VALID, field.value != null)
                assertEquals(PacketStatus.SUCCESS, result.status)
            }
        }
        for (quality in listOf(34, 35, 100)) {
            val result = decodeSm02(sm02Raw(7 to 2, 10 to quality))
            assertEquals(quality < 35, result.warnings.any { it.contains("可靠性降低") })
            assertEquals(quality < 35, result.fields.single { it.name == "心率" }.assessment != null)
        }
    }

    @Test
    fun sm02ModePresenceAndReservedCodesControlAssessment() {
        for ((mode, name) in listOf("无效模式", "仓储模式", "性能模式", "省电模式").withIndex()) {
            val result = decodeSm02(sm02Raw(7 to (0x48 or mode)))
            assertEquals(name, result.fields.single { it.name == "工作模式" }.value)
            assertEquals("未同步", result.fields.single { it.name == "时间同步" }.value)
            assertEquals("深睡", result.fields.single { it.name == "睡眠阶段" }.value)
            val last = result.fields.last()
            when (mode) {
                0 -> field(result, "模式相关字段", 16, "26", "原始值 38", FieldStatus.RESERVED)
                1 -> field(result, "电压", 16, "26", "2380 mV")
                else -> field(result, "HRV 数据质量", 16, "26", "38")
            }
            assertTrue(last.rule.contains(if (mode == 0) "未定义" else name))
        }
        for ((stage, name) in listOf(null, "清醒", "快速眼动", "浅睡", "深睡", null).withIndex()) {
            val result = decodeSm02(sm02Raw(7 to ((stage shl 4) or 2)))
            val trace = result.fields.single { it.name == "睡眠阶段" }
            assertEquals(name, trace.value)
            assertEquals(if (stage == 0) FieldStatus.INVALID else if (stage == 5) FieldStatus.RESERVED else FieldStatus.VALID, trace.status)
        }
        for (presence in listOf(0, 1, 2, 3, 4, 5, 15)) {
            val result = decodeSm02(sm02Raw(6 to 0xF0, 7 to 2, 9 to (0x90 or presence)))
            val presenceTrace = result.fields.single { it.name == "在离位状态" }
            assertEquals(if (presence == 5) FieldStatus.RESERVED else FieldStatus.VALID, presenceTrace.status)
            assertEquals(presence in listOf(0, 1, 5), result.fields.last().assessment != null)
            assertEquals(presence in listOf(0, 1, 5), result.fields.single { it.name == "HRV SDNN" }.assessment != null)
            field(result, "产品类型", 9, (0x90 or presence).toString(16).uppercase(), null, FieldStatus.RESERVED)
            field(result, "时区", 6, "F0", "UTC-04:00")
        }
        val missingQuality = decodeSm02(sm02Raw(7 to 2, 16 to 255))
        assertEquals("HRV 数据质量不可用", missingQuality.fields.single { it.name == "HRV SDNN" }.assessment)
    }

    private fun decodeSm02(raw: ByteArray) = ProtocolDecoder.decode("SM02", AdStructureParser.parse(raw))
    private fun decode(raw: ByteArray): ProtocolResult = ProtocolDecoder.decode("SC02", AdStructureParser.parse(raw))

    private fun field(result: ProtocolResult, name: String, offset: Int, raw: String, value: String?, status: FieldStatus = FieldStatus.VALID) {
        val field = result.fields.single { it.name == name }
        val details = "$name (expected Byte $offset [$raw], got ${field.offsetLabel} [${field.rawHex}]); expected=$value, actual=${field.value}"
        assertEquals(details, offset, field.offset)
        assertEquals(details, raw, field.rawHex)
        assertEquals(details, value, field.value)
        assertEquals(details, status, field.status)
    }
}
