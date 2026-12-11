package com.example.vs_sc

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.vs_sc.data.ble.Advertisement
import com.example.vs_sc.data.ble.compactHex
import com.example.vs_sc.data.mqtt.DEFAULT_MQTT_TOPIC
import com.example.vs_sc.data.mqtt.MqttBroker
import com.example.vs_sc.data.mqtt.MqttClientManager
import com.example.vs_sc.data.mqtt.MqttForwarder
import com.example.vs_sc.data.mqtt.MqttTargets
import com.example.vs_sc.data.mqtt.MqttPayload
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.eclipse.paho.client.mqttv3.MqttClient
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.Locale

@RunWith(AndroidJUnit4::class)
class MqttBrokerInstrumentedTest {
    @Test
    fun androidPublisherDeliversSelectedDeviceToBrokerSubscriber() = runBlocking {
        // Pass -e mqttTestBroker 127.0.0.1:<port> with adb reverse to a dedicated test broker.
        val broker = InstrumentationRegistry.getArguments().getString("mqttTestBroker")?.let(MqttBroker::parse)
        assumeNotNull(broker)
        checkNotNull(broker)
        val messages = Channel<Pair<String, MqttMessage>>(Channel.BUFFERED)
        val subscriber = MqttClient(broker.clientUri, "test-${UUID.randomUUID().toString().take(16)}", MemoryPersistence())
        val owner = CoroutineScope(Dispatchers.Main + SupervisorJob())
        val mqtt = MqttClientManager(owner, broker)
        val forward = MqttForwarder(owner, mqtt, elapsedMillis = SystemClock::elapsedRealtime)
        try {
            subscriber.connect(MqttConnectOptions().apply { connectionTimeout = 5 })
            subscriber.subscribe(DEFAULT_MQTT_TOPIC, 0) { topic, message -> messages.trySend(topic to message) }
            withContext(Dispatchers.Main) { mqtt.connect(broker, "", "") }
            withTimeout(5_000) { mqtt.state.first { it.connected } }

            val first = "48:52:01:00:06:3D"
            val second = "48:52:01:00:06:3E"
            val adBytes = byteArrayOf(2, 1, 6, 5, 9, 0x53, 0x43, 0x30, 0x32, 4, 0xFF.toByte(), 0x56, 0x53, 0x02)
            fun packet(address: String) = Advertisement(address, -56, System.currentTimeMillis(), SystemClock.elapsedRealtime(), adBytes)
            for ((selected, other) in listOf(first to second, second to first)) {
                forward.select(MqttTargets(sc02 = selected))
                withContext(Dispatchers.Main) { forward.offer(packet(other)) }
                assertNull(withTimeoutOrNull(250) { messages.receive() })
                forward.setEnabled(true, MqttTargets(sc02 = selected))
                withContext(Dispatchers.Main) {
                    forward.offer(packet(other))
                    forward.offer(packet(selected))
                }

                val (topic, message) = withTimeout(5_000) { messages.receive() }
                assertEquals(DEFAULT_MQTT_TOPIC, topic)
                assertEquals(0, message.qos)
                assertFalse(message.isRetained)
                val payload = JSONObject(message.payload.toString(Charsets.UTF_8))
                assertEquals("4851FFFFFF01", payload.getString("usbmac"))
                val devices = payload.getJSONArray("device")
                assertEquals(1, devices.length())
                val device = devices.getJSONObject(0)
                assertEquals(selected.lowercase(Locale.ROOT), device.getString("mac"))
                assertEquals("-56", device.get("rssi"))
                assertEquals(adBytes.compactHex(), device.getString("adv"))
                assertEquals(MqttPayload.deviceNameHex(selected), device.getString("blename"))
                assertNull(withTimeoutOrNull(300) { messages.receive() })
            }
            val sm02 = "C4:D1:04:00:00:7D"
            val targets = MqttTargets(sc02 = first, sm02 = sm02)
            val sm02Bytes = adBytes.copyOf().apply {
                this[6] = 0x4D
                this[13] = 0x01
            }
            forward.select(targets)
            forward.setEnabled(true, targets)
            withContext(Dispatchers.Main) {
                forward.offer(packet(first))
                forward.offer(Advertisement(sm02, -63, System.currentTimeMillis(), SystemClock.elapsedRealtime(), sm02Bytes))
            }
            val dual = mutableListOf<JSONObject>()
            withTimeout(5_000) {
                while (dual.size < 2) {
                    val (topic, message) = messages.receive()
                    assertEquals(DEFAULT_MQTT_TOPIC, topic)
                    val devices = JSONObject(message.payload.toString(Charsets.UTF_8)).getJSONArray("device")
                    for (index in 0 until devices.length()) dual.add(devices.getJSONObject(index))
                }
            }
            assertEquals(listOf(first.lowercase(Locale.ROOT), sm02.lowercase(Locale.ROOT)), dual.map { it.getString("mac") })
            assertEquals(sm02Bytes.compactHex(), dual[1].getString("adv"))
            assertNull(withTimeoutOrNull(300) { messages.receive() })
        } finally {
            withContext(Dispatchers.Main) { mqtt.close() }
            owner.cancel()
            if (subscriber.isConnected) subscriber.disconnect()
            subscriber.close()
        }
    }
}
