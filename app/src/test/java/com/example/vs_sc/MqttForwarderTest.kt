package com.example.vs_sc

import com.example.vs_sc.data.ble.Advertisement
import com.example.vs_sc.data.ble.advertisementLength
import com.example.vs_sc.data.mqtt.MqttBroker
import com.example.vs_sc.data.mqtt.MqttClientManager
import com.example.vs_sc.data.mqtt.MqttForwarder
import com.example.vs_sc.data.mqtt.MqttPayload
import com.example.vs_sc.data.mqtt.MqttStatus
import com.example.vs_sc.domain.ScanSession
import com.example.vs_sc.domain.Screen
import com.google.gson.JsonParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

class MqttForwarderTest {
    @Test
    fun payloadMatchesSingleDeviceGatewaySchemaAndRemovesOnlyAndroidPadding() {
        val advertisement = ad(FIRST, 1_000)
        val alias = MqttPayload.deviceNameHex(advertisement.address)
        val json = MqttPayload.encode(advertisement, advertisement.raw.advertisementLength(), alias)
        val payload = JsonParser.parseString(json).asJsonObject
        assertEquals(setOf("usbmac", "device"), payload.keySet())
        assertEquals("4851FFFFFF01", payload.get("usbmac").asString)
        val devices = payload.getAsJsonArray("device")
        assertEquals(1, devices.size())
        val device = devices[0].asJsonObject
        assertEquals(setOf("mac", "rssi", "adv", "blename"), device.keySet())
        assertEquals("48:52:01:00:06:3d", device.get("mac").asString)
        assertTrue(device.get("rssi").asJsonPrimitive.isString)
        assertEquals("-56", device.get("rssi").asString)
        assertEquals("02010605095343303213ff565302010100063da585ae90001020100500", device.get("adv").asString)
        assertEquals("424c452d343835323031303030363344", device.get("blename").asString)
        assertEquals(alias, MqttPayload.deviceNameHex("48:52:01:00:06:3d"))
        assertTrue(alias != MqttPayload.deviceNameHex(SECOND))
        assertEquals(4, byteArrayOf(6, 0xFF.toByte(), 1, 0).advertisementLength())
    }

    @Test
    fun filtersBySelectedAddressAndDoesNotReplayAcrossSelectionOrReconnect() = runBlocking {
        MqttTestBroker().use { broker ->
            val owner = CoroutineScope(coroutineContext + Job())
            val endpoint = MqttBroker.parse(broker.address)!!
            val mqtt = MqttClientManager(owner, endpoint)
            var now = 1_000L
            val forward = MqttForwarder(owner, mqtt) { now }
            val scan = ScanSession().apply {
                setScanning(true)
                receive(ad(FIRST, 997))
                receive(ad(SECOND, 998))
                select(FIRST, 999)
            }
            try {
                forward.select(FIRST)
                forward.setEnabled(true, FIRST)
                assertFalse(forward.state.value.enabled)
                mqtt.connect(endpoint, "", "")
                broker.accept().use { peer ->
                    peer.connect()
                    withTimeout(5_000) { mqtt.state.first { it.connected } }
                    forward.setEnabled(true, FIRST)
                    assertTrue(forward.state.value.enabled)
                    now++
                    val empty = Advertisement(FIRST, -56, 1_700_000_000_000, now, byteArrayOf())
                    forward.offer(empty)
                    withTimeout(5_000) { forward.state.first { it.invalid == 1L } }
                    assertNull(scan.receive(ad(SECOND, now)))
                    forward.offer(ad(SECOND, now))
                    forward.offer(ad(FIRST, now))
                    val defaultTopic = "VS/UPLINK/GE/BROADCAST/4851FFFFFF01"
                    assertEquals(defaultTopic, peer.readPublish().first)
                    withTimeout(5_000) { forward.state.first { it.records.size == 1 } }
                    assertEquals(defaultTopic, forward.state.value.records.first().topic)
                    for (invalid in listOf("  ", "VS/+/data", "VS/#", "VS/\u0000/data", "VS/嗨".repeat(12_000), "VS/\uD800")) {
                        assertTrue(forward.setTopic(invalid) != null)
                        assertEquals(defaultTopic, forward.topic.value)
                    }

                    val customTopic = "team/ble/broadcast"
                    assertNull(forward.setTopic(" $customTopic "))
                    assertTrue(forward.state.value.enabled)
                    now += 200
                    forward.offer(ad(FIRST, now))
                    assertEquals(customTopic, peer.readPublish().first)
                    withTimeout(5_000) { forward.state.first { it.records.size == 2 } }
                    assertEquals(customTopic, forward.state.value.records.first().topic)

                    scan.showDevices()
                    assertEquals(FIRST, scan.state.target?.device?.address)
                    scan.select(SECOND, now)
                    assertEquals(Screen.LIVE, scan.state.screen)
                    forward.select(SECOND)
                    now++
                    assertNull(scan.receive(ad(FIRST, now)))
                    forward.offer(ad(FIRST, now))
                    forward.offer(ad(SECOND, now))
                    peer.assertNoPublish()
                    assertEquals(0L, forward.state.value.attempts)
                    forward.setEnabled(true, SECOND)
                    now++
                    forward.offer(ad(SECOND, now))
                    assertEquals(customTopic, peer.readPublish().first)
                    withTimeout(5_000) { forward.state.first { it.records.size == 1 } }
                }
                withTimeout(5_000) { mqtt.state.first { it.status == MqttStatus.RECONNECTING } }
                assertTrue(forward.state.value.enabled)
                now += 300
                forward.offer(ad(SECOND, now))
                assertEquals(1L, forward.state.value.unavailable)
                broker.accept().use { peer ->
                    peer.connect()
                    withTimeout(5_000) { mqtt.state.first { it.connected } }
                    peer.assertNoPublish()
                    assertEquals(1L, forward.state.value.attempts)
                    now++
                    forward.offer(ad(SECOND, now))
                    assertEquals("team/ble/broadcast", peer.readPublish().first)
                    withTimeout(5_000) { forward.state.first { it.records.size == 2 } }
                    forward.stop()
                    now += 300
                    forward.offer(ad(SECOND, now))
                    peer.assertNoPublish()
                }
            } finally {
                mqtt.close()
                owner.cancel()
            }
        }
    }

    @Test
    fun sendsBurstsWithoutRateLimitingAndKeepsOnlyThirtyRecentRecords() = runBlocking {
        MqttTestBroker().use { broker ->
            val owner = CoroutineScope(coroutineContext + Job())
            val endpoint = MqttBroker.parse(broker.address)!!
            val mqtt = MqttClientManager(owner, null)
            var now = 1_000L
            val savedTopic = "test/previously-saved-topic"
            val forward = MqttForwarder(owner, mqtt, savedTopic) { now }
            try {
                mqtt.connect(endpoint, "", "")
                broker.accept().use { peer ->
                    peer.connect()
                    withTimeout(5_000) { mqtt.state.first { it.connected } }
                    forward.select(FIRST)
                    forward.setEnabled(true, FIRST)
                    val stale = ad(FIRST, now - 1)
                    forward.offer(stale)
                    repeat(32) { index ->
                        forward.offer(ad(FIRST, ++now, rssi = -50 - index))
                    }
                    repeat(32) { index ->
                        val (topic, json) = peer.readPublish()
                        assertEquals(savedTopic, topic)
                        val device = JsonParser.parseString(json).asJsonObject.getAsJsonArray("device")[0].asJsonObject
                        assertEquals((-50 - index).toString(), device.get("rssi").asString)
                    }
                    withTimeout(5_000) { forward.state.first { it.stats.completed == 32L } }
                    peer.assertNoPublish()
                    val stats = forward.state.value
                    assertEquals(32L, stats.attempts)
                    assertEquals(32L, stats.submitted)
                    assertEquals(0L, stats.skipped)
                    assertEquals(0L, stats.failed)
                    assertEquals(30, stats.records.size)
                }
            } finally {
                mqtt.close()
                owner.cancel()
            }
        }
    }

    @Test
    fun saturatedHandoffCancelsOldTargetAndTracksClientSubmissionFailure() = runBlocking {
        MqttTestBroker().use { broker ->
            val owner = CoroutineScope(coroutineContext + Job())
            val endpoint = MqttBroker.parse(broker.address)!!
            val mqtt = MqttClientManager(owner, endpoint)
            val executor = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
            val gate = CountDownLatch(1)
            executor.executor.execute { gate.await() }
            val forward = MqttForwarder(owner, mqtt, dispatcher = executor,
                publish = { _, _, _, _ -> false }, elapsedMillis = { 1_000L })
            try {
                mqtt.connect(endpoint, "", "")
                broker.accept().use { peer ->
                    peer.connect()
                    withTimeout(5_000) { mqtt.state.first { it.connected } }
                    forward.select(FIRST)
                    forward.setEnabled(true, FIRST)
                    repeat(70) { forward.offer(ad(FIRST, 1_001L + it)) }
                    assertEquals(64, forward.sessionStats().pending)
                    assertEquals(64, forward.sessionStats().peak)
                    assertEquals(6L, forward.sessionStats().busy)
                    forward.select(SECOND)
                    forward.offer(ad(SECOND, 1_100))
                    gate.countDown()
                    withTimeout(5_000) {
                        while (forward.sessionStats().cancelled < 64L) kotlinx.coroutines.delay(10)
                    }
                    assertEquals(0L, forward.sessionStats().attempts)
                    forward.setEnabled(true, SECOND)
                    forward.offer(ad(SECOND, 1_101))
                    withTimeout(5_000) { forward.state.first { it.records.isNotEmpty() } }
                    val stats = forward.sessionStats()
                    assertEquals(64L, stats.cancelled)
                    assertEquals(1L, stats.attempts)
                    assertEquals(1L, stats.failed)
                    assertEquals(0L, stats.submitted)
                    assertEquals(0L, stats.completed)
                    assertEquals(0, stats.pending)
                    peer.assertNoPublish()
                }
            } finally {
                gate.countDown()
                mqtt.close()
                owner.cancel()
                executor.close()
            }
        }
    }

    private suspend fun MqttTestBroker.Peer.readPublish(): Pair<String, String> {
        val (header, body) = readPacket()
        assertEquals(0x30, header) // PUBLISH, QoS 0, retain false.
        val message = DataInputStream(body.inputStream())
        return message.readUTF() to message.readBytes().toString(Charsets.UTF_8)
    }

    private suspend fun MqttTestBroker.Peer.assertNoPublish() {
        try {
            val (header, _) = readPacket(250)
            error("Unexpected MQTT packet with header $header")
        } catch (_: SocketTimeoutException) {
            // No packets on the wire.
        }
    }

    private fun ad(address: String, seen: Long, rssi: Int = -56): Advertisement {
        val sample = "02 01 06 05 09 53 43 30 32 13 FF 56 53 02 01 01 00 06 3D A5 85 AE 90 00 10 20 10 05 00"
        val bytes = sample.split(' ').map { it.toInt(16).toByte() }.toByteArray().copyOf(62)
        bytes[61] = 0xFF.toByte()
        return Advertisement(address, rssi, 1_700_000_000_000, seen, bytes)
    }

    private companion object {
        const val FIRST = "48:52:01:00:06:3D"
        const val SECOND = "48:52:01:00:06:3E"
    }
}
