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
        field(result, "活动状态", 8, "FB", "保留 / 未定义（11）")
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
            field(result, "活动状态", 8, raw, activities.getOrNull(code) ?: "保留 / 未定义（$code）")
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
        assertTrue(sm02.errors.any { it.contains("缺少 SM02 协议定义") })
        val withoutVendor = ProtocolDecoder.decode("SM02", ad)
        assertNull(withoutVendor.protocol)
        assertEquals(PacketStatus.UNSUPPORTED, withoutVendor.status)
    }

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
