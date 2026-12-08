package com.example.vs_sc

import com.example.vs_sc.data.mqtt.MqttBroker
import com.example.vs_sc.data.mqtt.MqttClientManager
import com.example.vs_sc.data.mqtt.MqttStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException

class MqttConnectionTest {
    @Test
    fun parsesBrokerAddressAndRejectsUnsupportedOrAmbiguousInputs() {
        assertEquals("mqtt://example.test:1883", MqttBroker.parse(" example.test ")?.address)
        assertEquals("tcp://192.168.1.100:2883", MqttBroker.parse("192.168.1.100:2883")?.clientUri)
        assertEquals("mqtt://[::1]:1883", MqttBroker.parse("mqtt://[::1]")?.address)
        for (bad in listOf("", "host:", "host:0", "host:-1", "host:65536", "host:no", "mqtt://",
            "mqt ts://broker", "http://broker", "mqtt://host/path", "mqtt://host?x=1", "mqtt://u:p@host", "host name")) {
            assertNull(bad, MqttBroker.parse(bad))
        }
    }

    @Test
    fun waitsForConnackReconnectsAndHonorsManualDisconnect() = runBlocking {
        MqttTestBroker().use { broker ->
            val endpoint = MqttBroker.parse(broker.address)!!
            val manager = MqttClientManager(this, endpoint)
            try {
                assertEquals(MqttStatus.IDLE, manager.state.value.status)
                manager.connect(endpoint, "", "")
                broker.accept().use { peer ->
                    peer.connect(accept = false)
                    assertEquals(MqttStatus.CONNECTING, manager.state.value.status)
                    peer.connack()
                    val connected = withTimeout(5_000) { manager.state.first { it.connected } }
                    assertNotNull(connected.connectedAt)
                }
                val lost = withTimeout(5_000) { manager.state.first { it.status == MqttStatus.RECONNECTING } }
                assertNotNull(lost.disconnectedAt)
                broker.accept().use { peer ->
                    peer.connect()
                    withTimeout(5_000) { manager.state.first { it.connected } }
                    manager.disconnect()
                    assertEquals(MqttStatus.DISCONNECTED, manager.state.value.status)
                    assertEquals(0xE0, peer.readPacket().first)
                }
                assertNotNull(assertThrows(SocketTimeoutException::class.java) {
                    runBlocking { broker.accept(1_200).close() }
                })
            } finally {
                manager.close()
            }
        }
    }

    @Test
    fun reportsRejectedAuthenticationWithoutExposingCredentials() = runBlocking {
        MqttTestBroker().use { broker ->
            val endpoint = MqttBroker.parse(broker.address)!!
            val manager = MqttClientManager(this, null)
            try {
                assertEquals(MqttStatus.UNCONFIGURED, manager.state.value.status)
                manager.connect(endpoint, "tester", "private-test-value")
                broker.accept().use { it.connect(code = 4) }
                val failure = withTimeout(5_000) { manager.state.first { it.status == MqttStatus.FAILED } }
                assertTrue(failure.error.orEmpty().contains("认证失败"))
                assertTrue(!failure.toString().contains("private-test-value"))
            } finally {
                manager.close()
            }
        }
    }
}
