package com.example.vs_sc

import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.vs_sc.data.ble.AdStructureParser
import com.example.vs_sc.data.ble.Advertisement
import com.example.vs_sc.data.ble.hex
import com.example.vs_sc.data.history.ExportFormat
import com.example.vs_sc.data.history.PacketExport
import com.example.vs_sc.data.protocol.ProtocolDecoder
import com.example.vs_sc.domain.CapturedPacket
import com.example.vs_sc.domain.DiscoveredDevice
import com.example.vs_sc.domain.AnalyzerState
import com.example.vs_sc.domain.ScanSession
import com.example.vs_sc.domain.Screen
import com.example.vs_sc.domain.TargetSession
import com.example.vs_sc.ui.LiveDashboard
import com.example.vs_sc.ui.ProtocolDebugScreen
import com.example.vs_sc.ui.theme.Vs_scTheme
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.StringWriter

@RunWith(AndroidJUnit4::class)
class AnalyzerInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val raw = "02 01 06 05 09 53 43 30 32 13 FF 56 53 02 14 01 00 06 3D A6 85 AE AA 18 DC 0F 00 0F 02"
    private val ad = Advertisement(
        "01:02:03:04:05:06", -51, 1_700_000_000_000, 100,
        raw.split(" ").map { it.toInt(16).toByte() }.toByteArray(),
    )
    private val result = ProtocolDecoder.decode("SC02", AdStructureParser.parse(ad.raw))
    private val packet = CapturedPacket(1, ad, "SC02", result)
    private val target = TargetSession(
        DiscoveredDevice(ad.address, "SC02", ad.rssi, ad.receivedAtMillis, 1, "VS", 2),
        history = listOf(packet), received = 1, success = 1, fresh = true,
    )

    @Test
    fun liveScreenDisplaysIndependentCardsAndFilters() {
        val sm = sm02Target(mode = 0x36, quality = 72).latest!!.advertisement
        val otherAddress = "C4:D1:04:00:00:7D"
        val second = Advertisement(otherAddress, sm.rssi, sm.receivedAtMillis, sm.receivedAtElapsedMillis, sm.raw)
        show { dashboard(live(ad, second)) }
        compose.onNodeWithText(ad.address).assertIsDisplayed()
        compose.onNodeWithText("仅 SC02").performClick()
        val list = compose.onNode(hasScrollAction())
        list.performScrollToNode(hasText("33.3 ℃"))
        compose.onNodeWithText("33.3 ℃").assertIsDisplayed()
        compose.onNodeWithText(otherAddress).assertDoesNotExist()
        list.performScrollToNode(hasText("仅 SM02"))
        compose.onNodeWithText("仅 SM02").performClick()
        list.performScrollToNode(hasText("72 bpm"))
        compose.onNodeWithText("72 bpm").assertIsDisplayed()
        compose.onNodeWithText(otherAddress).assertIsDisplayed()
        compose.onNodeWithText(ad.address).assertDoesNotExist()
    }

    @Test
    fun debuggerDisplaysRawAndTemperatureFormula() {
        show { ProtocolDebugScreen(target, 200, {}, {}, {}) }
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("原始广播数据（29 字节）"))
        compose.onNodeWithText(raw).assertIsDisplayed()
        val formula = "133 / 10.0 + 20 = 33.3 ℃"
        compose.onNode(hasScrollAction()).performScrollToNode(hasText(formula, substring = true))
        compose.onNodeWithText(formula, substring = true).assertIsDisplayed()
    }

    @Test
    fun liveScreenClearsExpiredValues() {
        show { dashboard(live(ad, now = 11_000)) }
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("广播超时"))
        compose.onNodeWithText("广播超时").assertIsDisplayed()
        compose.onNodeWithText("33.3 ℃").assertDoesNotExist()
    }

    @Test
    fun liveScreenShowsAlarmAndClearsEarlierTelemetry() {
        val alarm = alarmPacket()
        show { dashboard(live(ad, alarm.advertisement)) }
        val list = compose.onNode(hasScrollAction())
        compose.onNodeWithText("33.3 ℃").assertDoesNotExist()
        list.performScrollToNode(hasText("SC02 事件", substring = true))
        compose.onNodeWithText("SC02 事件", substring = true).performClick()
        list.performScrollToNode(hasText("跌倒"))
        compose.onNodeWithText("跌倒").assertIsDisplayed()
    }

    @Test
    fun debuggerDisplaysAlarmProtocolAndScreenshotFieldValues() {
        show { ProtocolDebugScreen(target.copy(history = listOf(alarmPacket())), 200, {}, {}, {}) }
        compose.onNodeWithText("报警数据广播（协议 0x02）").assertIsDisplayed()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("报警标志位", substring = true))
        compose.onNodeWithText("跌倒").assertIsDisplayed()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("2234"))
        compose.onNodeWithText("2234").assertIsDisplayed()
    }

    @Test
    fun debuggerFollowsNewPacketsAndDistinguishesPaddingFromAdBytes() {
        val current = mutableStateOf(target)
        show { ProtocolDebugScreen(current.value, 200, {}, {}, {}) }
        compose.onNodeWithText("最新广播 · 第 1 包", substring = true).assertIsDisplayed()
        val alarm = alarmPacket()
        compose.runOnIdle { current.value = target.copy(history = listOf(alarm, packet), received = 2) }
        compose.onNodeWithText("报警数据广播（协议 0x02）").assertIsDisplayed()
        compose.onNodeWithText("最新广播 · 第 2 包", substring = true).assertIsDisplayed()
        compose.onNodeWithText("原始广播数据（31 字节）").assertIsDisplayed()
        compose.onNodeWithText("AD 数据 31 字节 · Android 返回 62 字节（含 31 字节补零）").assertIsDisplayed()
        compose.onNodeWithText("原始数据").performClick()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("原始广播数据（62 字节）"))
        compose.onNodeWithText(alarm.advertisement.raw.hex()).assertIsDisplayed()
    }

    private fun alarmPacket(): CapturedPacket {
        val raw = "02 01 06 05 09 53 43 30 32 03 03 53 43 11 16 53 43 02 01 00 06 3D 00 01 00 7A 08 BA FF FF FF"
        val alarm = Advertisement(
            address = ad.address,
            rssi = ad.rssi,
            receivedAtMillis = ad.receivedAtMillis + 1,
            receivedAtElapsedMillis = ad.receivedAtElapsedMillis,
            raw = raw.split(" ").map { it.toInt(16).toByte() }.toByteArray().copyOf(62),
        )
        return CapturedPacket(2, alarm, "SC02", ProtocolDecoder.decode("SC02", AdStructureParser.parse(alarm.raw)))
    }

    private fun show(content: @Composable () -> Unit) {
        compose.setContent { Vs_scTheme(content) }
    }

    @Test
    fun jsonExportIncludesRawDiagnosticsAndFieldTrace() {
        val output = StringWriter()
        PacketExport.write(output, listOf(packet), ExportFormat.JSON)
        val record = JSONArray(output.toString()).getJSONObject(0)
        assertEquals(ad.address, record.getString("address"))
        assertEquals(ad.rssi, record.getInt("rssiDbm"))
        assertEquals("2023-11-14T22:13:20.000Z", record.getString("timeUtc"))
        assertEquals(ad.raw.hex(), record.getString("rawHex"))
        assertEquals(2, record.getInt("protocol"))
        assertTrue(record.getJSONArray("warnings").getString(0).contains("不一致"))
        assertEquals(0, record.getJSONArray("errors").length())
        val fields = record.getJSONArray("fields")
        val temperature = (0 until fields.length()).map(fields::getJSONObject)
            .single { it.getString("name") == "温度" }
        assertEquals(6, temperature.getInt("offset"))
        assertEquals("85 AE", temperature.getString("rawHex"))
        assertEquals("33.3 ℃", temperature.getString("value"))
    }

    @Test
    fun sm02LiveScreenDisplaysModeSpecificValuesAndKeepsProtocolMacSeparate() {
        val current = mutableStateOf(live(sm02Target().latest!!.advertisement))
        show { dashboard(current.value) }
        compose.onNodeWithText(ad.address).assertIsDisplayed()
        val list = compose.onNode(hasScrollAction())
        list.performScrollToNode(hasText("72 bpm"))
        compose.onNodeWithText("72 bpm").assertIsDisplayed()
        list.performScrollToNode(hasText("高级信息", substring = true))
        compose.onNodeWithText("高级信息", substring = true).performClick()
        list.performScrollToNode(hasText("2380 mV"))
        compose.onNodeWithText("2380 mV").assertIsDisplayed()
        list.performScrollToNode(hasText("C4:D1:06:FF:FF:15"))
        compose.onNodeWithText("C4:D1:06:FF:FF:15").assertIsDisplayed()
        list.performScrollToNode(hasText("UTC+05:00"))
        compose.onNodeWithText("UTC+05:00").assertIsDisplayed()
        compose.runOnIdle { current.value = live(sm02Target(mode = 0x36).latest!!.advertisement) }
        list.performScrollToNode(hasText("HRV 数据质量"))
        compose.onNodeWithText("HRV 数据质量").assertIsDisplayed()
        compose.onNodeWithText("2380 mV").assertDoesNotExist()
    }

    @Test
    fun sm02ShowsCurrentInvalidFieldsAndClearsThePreviousReading() {
        val sample = sm02Target(mode = 0x36, quality = 34, heartRate = 255, pressure = 254).latest!!.advertisement
        val current = mutableStateOf(live(sample))
        show { dashboard(current.value) }
        val list = compose.onNode(hasScrollAction())
        list.performScrollToNode(hasText("信号质量偏低（<35）"))
        compose.onNodeWithText("信号质量偏低（<35）").assertIsDisplayed()
        compose.onNodeWithText("72 bpm").assertDoesNotExist()
        list.performScrollToNode(hasText("无血压功能", substring = true))
        compose.onNodeWithText("无血压功能", substring = true).assertIsDisplayed()
        compose.runOnIdle { current.value = live(sample, now = 11_000) }
        list.performScrollToNode(hasText("广播超时"))
        compose.onNodeWithText("广播超时").assertIsDisplayed()
    }

    @Test
    fun sm02DebuggerShowsAbsoluteOffsetAndDataTypeSeparateFromDataValue() {
        val target = sm02Target()
        show { ProtocolDebugScreen(target, 200, {}, {}, {}) }
        compose.onNodeWithText("SM02 传感广播（协议 0x01）").assertIsDisplayed()
        val list = compose.onNode(hasScrollAction())
        val deviceCode = hasText("Data[1] 固件代号", substring = true)
        list.performScrollToNode(deviceCode)
        compose.onNode(hasText("15") and hasAnySibling(deviceCode)).assertIsDisplayed()
        list.performScrollToNode(hasText("38 × 10 + 2000 = 2380 mV", substring = true))
        compose.onNodeWithText("38 × 10 + 2000 = 2380 mV", substring = true).assertIsDisplayed()
        compose.onNodeWithText("原始数据").performClick()
        list.performScrollToNode(hasText("Data Type 0x03"))
        compose.onNodeWithText("Data Type 0x03").assertIsDisplayed()
        list.performScrollToNode(hasText("Data Value（16 字节）"))
        compose.onNodeWithText("Data Value（16 字节）").assertIsDisplayed()
    }

    @Test
    fun sm02JsonExportRetainsPayloadOffsetAndAssessment() {
        val packet = sm02Target().latest!!
        val output = StringWriter()
        PacketExport.write(output, listOf(packet), ExportFormat.JSON)
        val record = JSONArray(output.toString()).getJSONObject(0)
        assertEquals(packet.advertisement.raw.hex(), record.getString("rawHex"))
        assertEquals(3, record.getInt("dataType"))
        assertEquals(14, record.getInt("payloadOffset"))
        assertEquals("SM02_TELEMETRY", record.getString("broadcastFormat"))
        val fields = record.getJSONArray("fields")
        val heartRate = (0 until fields.length()).map(fields::getJSONObject).single { it.getString("name") == "心率" }
        assertEquals(11, heartRate.getInt("offset"))
        assertEquals("48", heartRate.getString("rawHex"))
        assertEquals("72 bpm", heartRate.getString("value"))
        assertEquals("仓储模式，体征有效性待研发确认", heartRate.getString("assessment"))
    }

    private fun sm02Target(mode: Int = 0x35, quality: Int = 33, heartRate: Int = 72, pressure: Int = 106): TargetSession {
        val raw = "02 01 06 05 09 53 4D 30 32 15 FF 56 53 01 03 19 06 FF FF 15 14 35 64 43 21 48 0E 3F 6A 44 26"
            .split(" ").map { it.toInt(16).toByte() }.toByteArray().apply {
                this[21] = mode.toByte()
                this[24] = quality.toByte()
                this[25] = heartRate.toByte()
                this[28] = pressure.toByte()
            }
        val sm02 = Advertisement(ad.address, ad.rssi, ad.receivedAtMillis, ad.receivedAtElapsedMillis, raw)
        val result = ProtocolDecoder.decode("SM02", AdStructureParser.parse(raw))
        val packet = CapturedPacket(1, sm02, "SM02", result)
        return TargetSession(
            DiscoveredDevice(ad.address, "SM02", ad.rssi, ad.receivedAtMillis, 1, "VS", 1, dataType = 3),
            history = listOf(packet), received = 1, success = 1, fresh = true, liveTelemetry = packet,
        )
    }

    private fun live(vararg reports: Advertisement, now: Long = 100): AnalyzerState =
        ScanSession().apply {
            setScanning(true)
            reports.distinctBy { it.address }.forEach {
                receive(it)
                select(it.address, it.receivedAtElapsedMillis)
            }
            goTo(Screen.LIVE)
            reports.forEach { receive(it) }
            publishLive(now, 0, reports.size.toLong())
        }.state

    @Composable
    private fun dashboard(state: AnalyzerState) = LiveDashboard(
        state, emptyMap(), {}, {}, {}, { _, _ -> }, {}, { _, _ -> },
    )
}
