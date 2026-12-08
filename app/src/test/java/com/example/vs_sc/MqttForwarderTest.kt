package com.example.vs_sc

import com.example.vs_sc.data.ble.AdStructureParser
import com.example.vs_sc.data.ble.Advertisement
import com.example.vs_sc.data.ble.hex
import com.example.vs_sc.data.ble.unsigned
import com.example.vs_sc.data.mqtt.MqttBroker
import com.example.vs_sc.data.mqtt.MqttClientManager
import com.example.vs_sc.data.mqtt.MqttForwarder
import com.example.vs_sc.data.mqtt.MqttPayload
import com.example.vs_sc.data.mqtt.MqttStatus
import com.example.vs_sc.data.protocol.ProtocolDecoder
import com.example.vs_sc.domain.CapturedPacket
import com.example.vs_sc.domain.ScanSession
import com.example.vs_sc.domain.Screen
import com.google.gson.JsonParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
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

class MqttForwarderTest {
    @Test
    fun payloadIncludesCompleteRawBytesAndOnlyIdentifiedProtocol() {
        val advertisement = ad(FIRST, 1_000)
        val payload = JsonParser.parseString(MqttPayload.from(capture(advertisement)).json).asJsonObject
        assertEquals("android_ble_app", payload.get("source").asString)
        assertEquals("SC02", payload.get("deviceName").asString)
        assertEquals(FIRST, payload.get("deviceAddress").asString)
        assertEquals(-56, payload.get("rssi").asInt)
        assertEquals("2023-11-14T22:13:20.000Z", payload.get("timestamp").asString)
        assertEquals("VS", payload.get("protocolVendor").asString)
        assertEquals("0x02", payload.get("protocolVersion").asString)
        assertEquals(advertisement.raw.hex(), payload.get("rawHex").asString)
        assertEquals(advertisement.raw.map { it.unsigned() }, payload.getAsJsonArray("rawBytes").map { it.asInt })

        val unsupported = advertisement.copy(raw = byteArrayOf(5, 9, 0x53, 0x4D, 0x30, 0x32))
        val sm02 = JsonParser.parseString(MqttPayload.from(capture(unsupported, "SM02")).json).asJsonObject
        assertTrue(sm02.get("protocolVersion").isJsonNull)
        assertTrue(sm02.get("protocolVendor").isJsonNull)
        assertFalse(sm02.has("parsedData"))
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
                    val empty = capture(ad(FIRST, now).copy(raw = byteArrayOf()))
                    forward.offer(empty)
                    assertEquals(1L, forward.state.value.invalid)
                    assertNull(scan.receive(ad(SECOND, now)))
                    forward.offer(capture(ad(SECOND, now))) // Also check the defensive publish-layer filter.
                    val firstPacket = checkNotNull(scan.receive(ad(FIRST, now)))
                    forward.offer(firstPacket)
                    forward.offer(firstPacket)
                    assertEquals(1L, forward.state.value.busy)
                    val defaultTopic = "VS/UPLINK/GE/BROADCAST/4851FFFFFF01"
                    assertEquals(defaultTopic, peer.readPublish().first)
                    withTimeout(5_000) { forward.state.first { it.submitted == 1L } }
                    assertEquals(defaultTopic, forward.state.value.records.first().topic)
                    for (invalid in listOf("  ", "VS/+/data", "VS/#", "VS/\u0000/data", "VS/嗨".repeat(12_000), "VS/\uD800")) {
                        assertTrue(forward.setTopic(invalid) != null)
                        assertEquals(defaultTopic, forward.topic.value)
                    }

                    val customTopic = "team/ble/broadcast"
                    assertNull(forward.setTopic(" $customTopic "))
                    assertTrue(forward.state.value.enabled)
                    now += 200
                    scan.receive(ad(FIRST, now))?.let(forward::offer)
                    assertEquals(customTopic, peer.readPublish().first)
                    withTimeout(5_000) { forward.state.first { it.submitted == 2L } }
                    assertEquals(customTopic, forward.state.value.records.first().topic)

                    now += 300
                    scan.receive(ad(FIRST, now))?.let(forward::offer)
                    scan.showDevices()
                    assertEquals(FIRST, scan.state.target?.device?.address)
                    scan.select(SECOND, now)
                    assertEquals(Screen.LIVE, scan.state.screen)
                    forward.select(SECOND) // A pending old packet must not publish after this.
                    now++
                    assertNull(scan.receive(ad(FIRST, now)))
                    scan.receive(ad(SECOND, now))?.let(forward::offer)
                    peer.assertNoPublish()
                    assertEquals(0L, forward.state.value.attempts)
                    forward.setEnabled(true, SECOND)
                    now++
                    scan.receive(ad(SECOND, now))?.let(forward::offer)
                    assertEquals(customTopic, peer.readPublish().first)
                    withTimeout(5_000) { forward.state.first { it.submitted == 1L } }
                }
                withTimeout(5_000) { mqtt.state.first { it.status == MqttStatus.RECONNECTING } }
                withTimeout(5_000) { forward.state.first { !it.enabled } }
                now += 300
                scan.receive(ad(SECOND, now))?.let(forward::offer)
                broker.accept().use { peer ->
                    peer.connect()
                    withTimeout(5_000) { mqtt.state.first { it.connected } }
                    peer.assertNoPublish()
                    assertEquals(1L, forward.state.value.attempts)
                    forward.setEnabled(true, SECOND)
                    now++
                    scan.receive(ad(SECOND, now))?.let(forward::offer)
                    assertEquals("team/ble/broadcast", peer.readPublish().first)
                    withTimeout(5_000) { forward.state.first { it.submitted == 2L } }
                    forward.stop()
                    now += 300
                    scan.receive(ad(SECOND, now))?.let(forward::offer)
                    peer.assertNoPublish()
                }
            } finally {
                mqtt.close()
                owner.cancel()
            }
        }
    }

    @Test
    fun rateLimitsAndKeepsOnlyThirtyRecentRecords() = runBlocking {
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
                    repeat(32) { index ->
                        now += 200
                        val packet = capture(ad(FIRST, now))
                        forward.offer(packet)
                        val (topic, json) = peer.readPublish()
                        assertEquals(savedTopic, topic)
                        assertEquals(packet.advertisement.raw.hex(), JsonParser.parseString(json).asJsonObject.get("rawHex").asString)
                        withTimeout(5_000) { forward.state.first { it.submitted == index + 1L } }
                        forward.offer(packet)
                    }
                    peer.assertNoPublish()
                    val stats = forward.state.value
                    assertEquals(32L, stats.attempts)
                    assertEquals(32L, stats.submitted)
                    assertEquals(32L, stats.rateLimited)
                    assertEquals(0L, stats.failed)
                    assertEquals(30, stats.records.size)
                }
            } finally {
                mqtt.close()
                owner.cancel()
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

    private fun capture(ad: Advertisement, type: String = "SC02") =
        CapturedPacket(1, ad, type, ProtocolDecoder.decode(type, AdStructureParser.parse(ad.raw)))

    private fun ad(address: String, seen: Long): Advertisement {
        val sample = "02 01 06 05 09 53 43 30 32 13 FF 56 53 02 01 01 00 06 3D A5 85 AE 90 00 10 20 10 05 2A"
        val bytes = sample.split(' ').map { it.toInt(16).toByte() }.toByteArray().copyOf(62)
        bytes[61] = 0xFF.toByte()
        return Advertisement(address, -56, 1_700_000_000_000, seen, bytes)
    }

    private companion object {
        const val FIRST = "48:52:01:00:06:3D"
        const val SECOND = "48:52:01:00:06:3E"
    }
}
