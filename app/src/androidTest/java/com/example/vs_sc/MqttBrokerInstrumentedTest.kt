package com.example.vs_sc

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.vs_sc.data.ble.Advertisement
import com.example.vs_sc.data.ble.hex
import com.example.vs_sc.data.ble.unsigned
import com.example.vs_sc.data.mqtt.DEFAULT_MQTT_TOPIC
import com.example.vs_sc.data.mqtt.MqttBroker
import com.example.vs_sc.data.mqtt.MqttClientManager
import com.example.vs_sc.data.mqtt.MqttForwarder
import com.example.vs_sc.domain.ScanSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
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
            val scan = ScanSession().apply {
                setScanning(true)
                receive(packet(first))
                receive(packet(second))
            }
            for ((selected, other) in listOf(first to second, second to first)) {
                scan.showDevices()
                scan.select(selected, SystemClock.elapsedRealtime())
                forward.select(selected)
                scan.receive(packet(other))?.let(forward::offer)
                assertNull(withTimeoutOrNull(250) { messages.receive() })
                forward.setEnabled(true, selected)
                delay(15)
                scan.receive(packet(other))?.let(forward::offer)
                scan.receive(packet(selected))?.let(forward::offer)

                val (topic, message) = withTimeout(5_000) { messages.receive() }
                assertEquals(DEFAULT_MQTT_TOPIC, topic)
                assertEquals(0, message.qos)
                assertFalse(message.isRetained)
                val payload = JSONObject(message.payload.toString(Charsets.UTF_8))
                assertEquals(selected, payload.getString("deviceAddress"))
                assertEquals("SC02", payload.getString("deviceType"))
                assertEquals(-56, payload.getInt("rssi"))
                assertEquals(adBytes.hex(), payload.getString("rawHex"))
                assertEquals(adBytes.map { it.unsigned() }, payload.getJSONArray("rawBytes").let { bytes ->
                    (0 until bytes.length()).map(bytes::getInt)
                })
                assertNull(withTimeoutOrNull(300) { messages.receive() })
            }
        } finally {
            withContext(Dispatchers.Main) { mqtt.close() }
            owner.cancel()
            if (subscriber.isConnected) subscriber.disconnect()
            subscriber.close()
        }
    }
}
