package com.example.vs_sc

import com.example.vs_sc.data.ble.Advertisement
import com.example.vs_sc.data.protocol.FieldStatus
import com.example.vs_sc.domain.BroadcastReception
import com.example.vs_sc.domain.LiveDevice
import com.example.vs_sc.domain.LiveDeviceKey
import com.example.vs_sc.domain.ScanSession
import com.example.vs_sc.domain.Screen
import org.junit.Assert.*
import org.junit.Test

class LiveDevicesTest {
    @Test fun singleModelsAndMultipleDevicesKeepSeparateStateAcrossTabs() {
        val session = scanning()
        session.receive(ad("sc-a", 100, sc02()))
        assertEquals(listOf("SC02"), session.live(100).map { it.key.type })
        session.goTo(Screen.MQTT)
        session.receive(ad("sm-a", 200, sm02(heart = 66)))
        session.receive(ad("sc-b", 300, sc02(protocol = 3, temperature = "8F")))
        session.receive(ad("sm-b", 400, sm02(heart = 81)))
        session.receive(ad("sm-a", 500, sm02(heart = 72)))
        session.receive(ad("sc-a", 600, sc02(temperature = "7B")))
        val devices = session.live(600).associateBy { it.key.address }
        assertEquals(setOf("SC-A", "SC-B", "SM-A", "SM-B"), devices.keys)
        assertEquals("32.3 ℃", devices.getValue("SC-A").value("温度"))
        assertEquals("34.3 ℃", devices.getValue("SC-B").value("温度"))
        assertEquals("72 bpm", devices.getValue("SM-A").value("心率"))
        assertEquals("81 bpm", devices.getValue("SM-B").value("心率"))
        assertEquals(3L, session.state.liveStats.sc02)
        assertEquals(3L, session.state.liveStats.sm02)
        val onlySm02 = scanning()
        onlySm02.receive(ad("sm-a", 200, sm02()))
        assertEquals(listOf("SM02"), onlySm02.live(200).map { it.key.type })
    }

    @Test fun absentFieldsAreRetainedButInvalidAndVersionSpecificFieldsAreHandled() {
        val session = scanning()
        session.receive(ad("sc", 100, sc02(protocol = 3)))
        assertEquals("2.93 V", session.live(100).single().value("电压"))
        session.receive(ad("sc", 200, sc02(protocol = 3, temperature = "FF").copyOf(24)))
        var device = session.live(200).single()
        assertEquals(FieldStatus.INVALID, device.fields["温度"]?.field?.status)
        assertEquals("2.93 V", device.value("电压"))
        assertEquals(100L, device.fields["电压"]?.elapsedMillis)
        session.receive(ad("sc", 300, sc02()))
        device = session.live(300).single()
        assertEquals(2, device.protocol)
        assertFalse(device.fields.containsKey("电压"))
        session.receive(ad("sc", 400, sc02().apply { this[12] = 0x66 }))
        assertEquals(2, session.live(400).single().protocol)

        session.receive(ad("sm", 500, sm02(heart = 75)))
        session.receive(ad("sm", 600, sm02().copyOf(25)))
        assertEquals("75 bpm", session.live(600).single { it.key.type == "SM02" }.value("心率"))
        session.receive(ad("sm", 700, sm02(heart = 255, pressure = 254)))
        device = session.live(700).single { it.key.type == "SM02" }
        assertEquals(FieldStatus.INVALID, device.fields["心率"]?.field?.status)
        assertEquals(FieldStatus.NOT_SUPPORTED, device.fields["收缩压"]?.field?.status)
    }

    @Test fun unrelatedOrOutOfOrderPacketsDoNotReplaceReadings() {
        val session = scanning()
        session.receive(ad("same", 100, sc02()))
        session.receive(ad("same", 200, sm02()))
        session.receive(ad("same", 150, sm02(heart = 80)), 300)
        session.receive(ad("unknown", 300, bytes("05 09 4F 54 48 52")))
        val devices = session.live(300).associateBy { it.key.type }
        assertEquals(2, devices.size)
        assertEquals("33.3 ℃", devices.getValue("SC02").value("温度"))
        assertEquals("66 bpm", devices.getValue("SM02").value("心率"))
    }

    @Test fun timeoutsStopAndRecoveryAreIndependent() {
        val session = scanning()
        session.receive(ad("sc", 100, sc02()))
        assertEquals(BroadcastReception.WAITING, session.live(4_000).single().reception)
        session.receive(ad("sm", 12_000, sm02()))
        assertEquals(BroadcastReception.TIMED_OUT, session.live(12_000).first().reception)
        session.receive(ad("sm", 31_000, sm02()))
        assertEquals(listOf(BroadcastReception.OFFLINE, BroadcastReception.RECEIVING),
            session.live(31_000).map { it.reception })
        session.setScanning(false)
        assertTrue(session.live(31_100).all { it.reception == BroadcastReception.STOPPED })
        session.setScanning(true)
        session.receive(ad("sc", 31_200, sc02()))
        assertEquals(BroadcastReception.RECEIVING, session.live(31_200).first().reception)
    }

    @Test fun eventSourcesAndAcknowledgmentAreDeduplicatedIndependently() {
        val session = scanning()
        session.receive(ad("sc", 100, sc02(batteryActivity = "A1")))
        repeat(3) { session.receive(ad("sc", 200L + it, sc02(batteryActivity = "96"))) }
        val alarm = bytes("02 01 06 05 09 53 43 30 32 03 03 53 43 11 16 53 43 02 01 00 06 3D 00 0F 00 7A 08 BA FF FF FF")
        repeat(3) { session.receive(ad("sc", 300L + it, alarm)) }
        val device = session.live(304).single()
        assertEquals(
            setOf("电量下降", "疑似跌倒", "跌倒", "趴卧", "睡醒", "起床"),
            device.events.map { it.type }.toSet(),
        )
        assertEquals(6, device.events.size)
        assertEquals("33.3 ℃", device.value("温度"))
        session.acknowledgeLiveEvent(LiveDeviceKey("SC02", "SC"), device.events.first().id)
        assertTrue(session.live(305).single().events.first().acknowledged)
    }

    @Test fun receivesNamelessAlarmBeforeItsDeviceHasBeenSelected() {
        val session = scanning()
        val alarm = bytes("11 16 53 43 02 01 00 06 3D 00 08 00 7A 08 BA FF FF FF")
        session.receive(ad("sc", 100, alarm))
        val device = session.live(100).single()
        assertEquals("SC02", device.key.type)
        assertEquals("起床", device.events.single().type)
        assertNull(device.protocol)
    }

    private fun scanning() = ScanSession(publishDiscoveryOnPacket = false).apply { setScanning(true) }

    private fun ScanSession.live(now: Long): List<LiveDevice> {
        goTo(Screen.LIVE)
        tick(now)
        publishLive(now, 0, 0)
        return state.liveDevices
    }

    private fun LiveDevice.value(name: String) = fields[name]?.field?.value
    private fun ad(address: String, elapsed: Long, bytes: ByteArray) =
        Advertisement(address, -60, 1_700_000_000_000L + elapsed, elapsed, bytes)
    private fun sc02(protocol: Int = 2, temperature: String = "85", batteryActivity: String = "A1"): ByteArray {
        val suffix = if (protocol == 3) " 5D 62" else ""
        val length = if (protocol == 3) "15" else "13"
        return bytes("02 01 06 05 09 53 43 30 32 $length FF 56 53 0$protocol 14 01 00 06 3D A6 $temperature AE $batteryActivity 18 DC 0F 00 0F 02$suffix")
    }
    private fun sm02(heart: Int = 66, pressure: Int = 118) =
        bytes("02 01 06 05 09 53 4D 30 32 15 FF 56 53 01 03 19 06 FF FF 15 14 36 64 42 48 42 10 52 76 4C 50")
            .apply { this[25] = heart.toByte(); this[28] = pressure.toByte() }
    private fun bytes(value: String) = value.split(" ").map { it.toInt(16).toByte() }.toByteArray()
}
