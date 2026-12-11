package com.example.vs_sc

import com.example.vs_sc.data.ble.Advertisement
import com.example.vs_sc.data.history.ExportFormat
import com.example.vs_sc.data.history.PacketExport
import com.example.vs_sc.data.protocol.PacketStatus
import com.example.vs_sc.data.protocol.BroadcastFormat
import com.example.vs_sc.domain.ScanSession
import com.example.vs_sc.domain.Screen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.StringWriter

class ScanSessionTest {
    @Test
    fun discoveryUpdatesOnReceiveDeduplicatesAndAcceptsShortName() {
        val session = ScanSession()
        session.setScanning(true)
        session.receive(ad("a", 1, -75))
        assertEquals(listOf("a"), session.state.devices.map { it.address })
        session.receive(ad("b", 2, -60, shortSm02))
        session.receive(ad("a", 3, -40))
        session.receive(ad("c", 4, -15, bytes("05 09 53 43 30 31")))
        val devices = session.state.devices
        assertEquals(listOf("a", "b"), devices.map { it.address })
        assertEquals(listOf("SC02", "SM02"), devices.map { it.type })
        assertEquals(-40, devices.first().rssi)
        assertEquals(2L, devices.first().receivedCount)
        assertEquals("VS", devices.first().manufacturer)
        assertEquals(2, devices.first().protocol)
        session.receive(ad("a", 751, -90, bytes(SC02_SAMPLE).copyOfRange(9, 29)))
        assertEquals(listOf("b", "a"), session.state.devices.map { it.address })
        assertEquals(3L, session.state.devices.last().receivedCount)
    }

    @Test
    fun selectionStaysOnDiscoveryAndReplacesOnlyTheMatchingType() {
        val session = ScanSession()
        session.setScanning(true)
        session.receive(ad("a", 1))
        session.receive(ad("b", 2))
        session.receive(ad("sm", 3, raw = sm02Raw()))
        session.select("a", 4)
        session.select("sm", 4)
        assertEquals(Screen.DEVICES, session.state.screen)
        assertEquals(setOf("a", "sm"), session.state.targets.keys)
        session.receive(ad("a", 5))
        session.receive(ad("sm", 6, raw = sm02Raw()))
        session.receive(ad("b", 7))
        session.goTo(Screen.MQTT)
        session.refreshDiscovery(8)
        session.goTo(Screen.DEVICES)
        session.select("b", 8)
        assertEquals(setOf("b", "sm"), session.state.targets.keys)
        assertNull(session.state.targets.getValue("b").latest)
        assertEquals(1L, session.state.targets.getValue("sm").received)
        session.receive(ad("b", 9, raw = bytes("02 01 06")))
        assertEquals(PacketStatus.NO_DATA, session.state.target?.latest?.result?.status)
        session.select("b", 10)
        assertEquals(setOf("sm"), session.state.targets.keys)
        session.debugDevice(com.example.vs_sc.domain.LiveDeviceKey("SM02", "SM"))
        assertEquals(Screen.DEBUG, session.state.screen)
        assertEquals("sm", session.state.target?.device?.address)
    }

    @Test
    fun timeoutStopAndHistoryInspectionDoNotResurfaceCachedValuesAsFresh() {
        val session = ScanSession()
        session.setHistoryLimit(2)
        session.setScanning(true)
        session.receive(ad("a", 1))
        session.select("a", 2)
        session.receive(ad("a", 3))
        val first = session.state.target!!.latest!!
        session.inspect(first.id)
        session.receive(ad("a", 4, raw = bytes("02 01 06")))
        session.receive(ad("a", 5))
        assertEquals(2, session.state.target?.history?.size)
        assertEquals(first.id, session.state.target?.inspected?.id)
        assertTrue(session.state.target!!.fresh)
        session.tick(10_005)
        assertFalse(session.state.target!!.fresh)
        assertNull(session.state.target?.live)
        assertEquals(5L, session.state.target?.latest?.advertisement?.receivedAtMillis)
        session.inspect(null)
        assertEquals(session.state.target?.latest, session.state.target?.inspected)
        session.receive(ad("a", 10_006))
        assertTrue(session.state.target!!.fresh)
        assertEquals(10_006L, session.state.target?.live?.advertisement?.receivedAtMillis)
        session.setScanning(false)
        session.receive(ad("a", 10_007))
        assertFalse(session.state.target!!.fresh)
        assertEquals(4L, session.state.target?.received)
        session.setScanning(true)
        assertFalse(session.state.target!!.fresh)
    }

    @Test
    fun newerBroadcastUpdatesLiveMeasurementEvenWhileDebugInspectsHistory() {
        val session = ScanSession()
        session.setScanning(true)
        session.receive(ad("a", 1))
        session.select("a", 2)
        session.receive(ad("a", 3))
        val first = session.state.target!!.latest!!
        session.inspect(first.id)
        val newRaw = bytes(SC02_SAMPLE.replace("85 AE", "8F AE"))
        session.receive(ad("a", 5, raw = newRaw))
        session.receive(ad("a", 4))
        assertEquals("34.3 ℃", session.state.target?.live?.result?.fields?.single { it.name == "温度" }?.value)
        session.receive(ad("a", 6), nowElapsed = 10_006)
        val target = session.state.target!!
        assertEquals(4L, target.received)
        assertEquals(listOf(6L, 4L, 5L, 3L), target.history.map { it.advertisement.receivedAtMillis })
        assertEquals(first.id, target.inspected?.id)
        assertEquals(6L, target.latest?.advertisement?.receivedAtMillis)
        assertNull(target.live)
        session.inspect(null)
        assertEquals(target.latest, session.state.target?.inspected)
    }

    @Test
    fun latestPartialTelemetryReplacesPreviousValues() {
        val session = ScanSession()
        session.setScanning(true)
        session.receive(ad("a", 1))
        session.select("a", 2)
        session.receive(ad("a", 3))
        val partial = bytes(SC02_SAMPLE.replace("85 AE", "22 B9")).copyOf(22)
        session.receive(ad("a", 4, raw = partial))
        val telemetry = session.state.target!!.liveTelemetry!!
        assertEquals(session.state.target?.inspected, telemetry)
        assertEquals(PacketStatus.PARTIAL, telemetry.result.status)
        assertEquals("23.4 ℃", telemetry.result.fields.single { it.name == "温度" }.value)
        assertNull(telemetry.result.fields.single { it.name == "压力值" }.value)
        session.receive(ad("a", 5, raw = bytes(SC02_ALARM_SAMPLE)))
        assertNull(session.state.target?.liveTelemetry)
    }

    @Test
    fun alternatingAlarmAndBeaconRetainOnlyTheLastValidTimestamp() {
        val session = ScanSession()
        session.setHistoryLimit(1)
        session.setScanning(true)
        session.receive(ad("a", 1))
        session.select("a", 2)
        val telemetryV3 = sc02Raw(3, bytes("14 01 00 06 3D A6 85 AE AA 18 DC 0F 00 0F 02 32 64"))
        session.receive(ad("a", 3, raw = telemetryV3))
        session.receive(ad("a", 4, -62, bytes(SC02_ALARM_SAMPLE).copyOf(62)))
        assertEquals(2, session.state.target?.latest?.result?.protocol)
        assertEquals(3, session.state.target?.device?.protocol)
        assertEquals(-62, session.state.target?.device?.rssi)
        assertNull(session.state.target?.liveTelemetry)
        assertEquals(3L, session.state.target?.lastValidDataAtMillis)
        assertEquals(1, session.state.target?.history?.size)
        session.receive(ad("a", 9_999, -52, bytes(SC02_ALARM_BEACON)))
        session.receive(ad("a", 10_000, raw = bytes("05 09 53 43 30 32")))
        assertEquals(0L, session.state.target?.failed)
        assertEquals("VS", session.state.target?.device?.manufacturer)
        assertEquals(3, session.state.target?.device?.protocol)
        session.tick(10_003)
        assertTrue(session.state.target!!.fresh)
        assertNull(session.state.target?.liveTelemetry)
        session.receive(ad("a", 10_004))
        assertEquals(2, session.state.target?.liveTelemetry?.result?.protocol)
        session.setScanning(false)
        assertNull(session.state.target?.liveTelemetry)
    }

    @Test
    fun alarmOnlyDeviceMatchesParseableFilterWithoutClaimingTelemetrySupport() {
        val session = ScanSession()
        session.setScanning(true)
        session.receive(ad("a", 1, raw = bytes(SC02_ALARM_SAMPLE)))
        session.tick(2)
        val device = session.state.devices.single()
        assertNull(device.protocol)
        assertEquals(2, device.alarmProtocol)
        assertTrue(device.supportsParsing)
    }

    @Test
    fun expiredDiscoveryMovesToHistoryAndReappearsWhenBroadcastReturns() {
        val session = ScanSession()
        session.setScanning(true)
        session.receive(ad("a", 1))
        session.tick(10_001)
        assertTrue(session.state.devices.isEmpty())
        assertEquals(listOf("a"), session.state.previousDevices.map { it.address })
        session.receive(ad("a", 10_002))
        session.tick(10_002)
        assertEquals(listOf("a"), session.state.devices.map { it.address })
        assertTrue(session.state.previousDevices.isEmpty())
        session.refreshDiscovery(10_003)
        assertTrue(session.state.devices.isEmpty())
        assertEquals(listOf("a"), session.state.previousDevices.map { it.address })
    }

    @Test
    fun csvContainsOnlySelectedHistoryWithRawAndParseDiagnostics() {
        val session = ScanSession()
        session.setScanning(true)
        session.receive(ad("visible-a", 1))
        session.receive(ad("visible-b", 2))
        session.select("visible-a", 3)
        session.receive(ad("visible-b", 4))
        session.receive(ad("visible-a", 5, raw = bytes(SC02_SAMPLE).copyOf(28)))
        val output = StringWriter()
        PacketExport.write(output, session.state.target!!.history, ExportFormat.CSV)
        val csv = output.toString()
        assertTrue(csv.startsWith("time_utc,time_millis,address,device_type,rssi_dbm,raw_hex,protocol,status,errors,warnings"))
        assertTrue(csv.contains("1970-01-01T00:00:00.005Z"))
        assertTrue(csv.contains("visible-a"))
        assertFalse(csv.contains("visible-b"))
        assertTrue(csv.contains("02 01 06"))
        assertTrue(csv.contains("AD 结构长度错误"))
        assertTrue(csv.contains("MANUFACTURER"))
        assertFalse(csv.lineSequence().first().contains("fields_json"))
    }

    @Test
    fun sm02DiscoveryRequiresMatchingManufacturerProtocolAndType() {
        val session = ScanSession()
        session.setScanning(true)
        session.receive(ad("valid", 1, raw = sm02Raw()))
        session.receive(ad("wrong-type", 2, raw = sm02Raw(0 to 4)))
        session.receive(ad("name-only", 3, raw = shortSm02))
        session.receive(ad("valid", 4, raw = shortSm02))
        val devices = session.state.devices.associateBy { it.address }
        assertEquals(setOf("valid", "wrong-type", "name-only"), devices.keys)
        assertEquals(2L, devices.getValue("valid").receivedCount)
        assertEquals(3, devices.getValue("valid").dataType)
        assertEquals(4, devices.getValue("wrong-type").dataType)
        assertEquals(listOf("valid"), devices.values.filter { it.supportsParsing }.map { it.address })
        session.receive(ad("valid", 5, raw = sm02Raw().apply { this[11] = 0x53 }))
        assertFalse(session.state.devices.first { it.address == "valid" }.supportsParsing)
    }

    @Test
    fun sm02UsesAndroidAddressAndClearsExpiredTelemetryEvenWhileOtherPacketsArrive() {
        val session = ScanSession()
        session.setScanning(true)
        session.receive(ad("sm-a", 1, raw = sm02Raw()))
        session.receive(ad("sm-b", 2, raw = sm02Raw()))
        session.receive(ad("sc", 3))
        session.select("sm-a", 4)
        session.receive(ad("sm-b", 5, raw = sm02Raw(11 to 99)))
        session.receive(ad("sc", 6))
        assertTrue(session.state.target!!.history.isEmpty())
        session.receive(ad("sm-a", 7, raw = sm02Raw(11 to 70)))
        val first = session.state.target!!.liveTelemetry!!
        session.inspect(first.id)
        session.receive(ad("sm-a", 8, raw = sm02Raw(11 to 90)))
        val newest = session.state.target!!.liveTelemetry!!
        assertEquals(BroadcastFormat.SM02_TELEMETRY, newest.result.format)
        assertEquals("90 bpm", newest.result.fields.single { it.name == "心率" }.value)
        assertEquals(first, session.state.target?.inspected)
        session.receive(ad("sm-a", 9, raw = sm02Raw(0 to 4)))
        session.receive(ad("sm-a", 10, raw = sm02Raw().copyOf(30)))
        session.receive(ad("sm-a", 10_007, raw = shortSm02))
        assertNull(session.state.target?.liveTelemetry)
        assertEquals(8L, session.state.target?.lastValidDataAtMillis)
        session.tick(10_008)
        val target = session.state.target!!
        assertTrue(target.fresh)
        assertNull(target.liveTelemetry)
        assertEquals(2L, target.success)
        assertEquals(1L, target.failed)
        assertEquals(1L, target.unsupported)
        assertEquals(5, target.history.size)
        session.setScanning(false)
        assertFalse(session.state.target!!.fresh)
        session.setScanning(true)
        assertNull(session.state.target?.liveTelemetry)
        session.showDevices()
        session.select("sm-b", 10_009)
        assertEquals("sm-b", session.state.target?.device?.address)
        assertTrue(session.state.target!!.history.isEmpty())
        assertNull(session.state.target?.inspected)
    }

    @Test
    fun sm02CsvRetainsDataTypeRawHexAndFieldTrace() {
        val session = ScanSession()
        session.setScanning(true)
        session.receive(ad("sm", 1, raw = sm02Raw()))
        session.select("sm", 2)
        session.receive(ad("sm", 3, raw = sm02Raw()))
        val output = StringWriter()
        PacketExport.write(output, session.state.target!!.history, ExportFormat.CSV)
        val csv = output.toString()
        assertTrue(csv.lineSequence().first().endsWith("data_type,payload_offset,fields_json"))
        assertTrue(csv.contains(SM02_SAMPLE))
        assertTrue(csv.contains("\"SM02_TELEMETRY\",\"0x03\",\"14\""))
        assertTrue(csv.contains("2380 mV"))
        assertTrue(csv.contains("仓储模式，体征有效性待研发确认"))
    }

    private val shortSm02 = bytes("05 08 53 4D 30 32")

    private fun ad(address: String, time: Long, rssi: Int = -70, raw: ByteArray = bytes(SC02_SAMPLE)) =
        Advertisement(address, rssi, time, time, raw)
}
