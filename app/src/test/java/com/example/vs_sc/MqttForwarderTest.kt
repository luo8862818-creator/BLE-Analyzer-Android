package com.example.vs_sc

import com.example.vs_sc.data.ble.Advertisement
import com.example.vs_sc.data.ble.advertisementLength
import com.example.vs_sc.data.ble.compactHex
import com.example.vs_sc.data.mqtt.MqttBroker
import com.example.vs_sc.data.mqtt.MqttClientManager
import com.example.vs_sc.data.mqtt.MqttConnection
import com.example.vs_sc.data.mqtt.MqttLatency
import com.example.vs_sc.data.mqtt.MqttForwarder
import com.example.vs_sc.data.mqtt.MqttTargets
import com.example.vs_sc.data.mqtt.MqttPayload
import com.example.vs_sc.data.mqtt.MqttStatus
import com.example.vs_sc.domain.ScanSession
import com.example.vs_sc.domain.Screen
import com.example.vs_sc.domain.PacketMetrics
import com.example.vs_sc.domain.PacketPipeline
import com.google.gson.JsonParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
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
import java.util.concurrent.locks.LockSupport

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
                forward.select(MqttTargets(sc02 = FIRST))
                forward.setEnabled(true, MqttTargets(sc02 = FIRST))
                assertFalse(forward.state.value.enabled)
                mqtt.connect(endpoint, "", "")
                broker.accept().use { peer ->
                    peer.connect()
                    withTimeout(5_000) { mqtt.state.first { it.connected } }
                    forward.setEnabled(true, MqttTargets(sc02 = FIRST))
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
                    forward.select(MqttTargets(sc02 = SECOND))
                    now++
                    assertNull(scan.receive(ad(FIRST, now)))
                    forward.offer(ad(FIRST, now))
                    forward.offer(ad(SECOND, now))
                    peer.assertNoPublish()
                    assertEquals(0L, forward.state.value.attempts)
                    forward.setEnabled(true, MqttTargets(sc02 = SECOND))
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
                    forward.select(MqttTargets(sc02 = FIRST))
                    forward.setEnabled(true, MqttTargets(sc02 = FIRST))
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
                    forward.select(MqttTargets(sc02 = FIRST))
                    forward.setEnabled(true, MqttTargets(sc02 = FIRST))
                    repeat(70) { forward.offer(ad(FIRST, 1_001L + it)) }
                    assertEquals(64, forward.sessionStats().pending)
                    assertEquals(64, forward.sessionStats().peak)
                    assertEquals(6L, forward.sessionStats().busy)
                    forward.select(MqttTargets(sc02 = SECOND))
                    forward.offer(ad(SECOND, 1_100))
                    gate.countDown()
                    withTimeout(5_000) {
                        while (forward.sessionStats().cancelled < 64L) kotlinx.coroutines.delay(10)
                    }
                    assertEquals(0L, forward.sessionStats().attempts)
                    forward.setEnabled(true, MqttTargets(sc02 = SECOND))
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

    @Test
    fun forwardsSm02AloneAndPairsBroadcastsOnceWithoutDroppingRepeatedInputs() = runBlocking {
        withForwarder { forward, _, peer, now ->
            val sm02 = MqttTargets(sm02 = SM02)
            val dual = MqttTargets(sc02 = FIRST, sm02 = SM02)
            forward.select(sm02)
            forward.setEnabled(true, sm02)
            val rawSm02 = sm02Ad(SM02, now(), -73, invalid = true)
            forward.offer(ad(FIRST, now()))
            forward.offer(rawSm02)
            val one = peer.readPublish().second.gatewayDevices().single()
            assertEquals(rawSm02.raw.compactHex(rawSm02.raw.advertisementLength()), one.get("adv").asString)
            assertEquals(setOf("mac", "rssi", "adv", "blename"), one.keySet())
            assertEquals(MqttPayload.deviceNameHex(SM02), one.get("blename").asString)
            assertEquals(SM02.lowercase(), one.get("mac").asString)

            forward.select(dual)
            forward.setEnabled(true, dual)
            val at = now()
            forward.offer(ad(SECOND, at, -90))
            forward.offer(sm02Ad(OTHER_SM02, at, -91))
            forward.offer(ad(FIRST, at, -41))
            forward.offer(ad(FIRST, at, -42))
            forward.offer(sm02Ad(SM02, at, -71))
            forward.offer(sm02Ad(SM02, at, -72))
            forward.offer(ad(FIRST, at, -43))
            val paired = List(2) { peer.readPublish() }
            for ((index, result) in paired.withIndex()) {
                assertEquals("VS/UPLINK/GE/BROADCAST/4851FFFFFF01", result.first)
                assertEquals(listOf(FIRST.lowercase(), SM02.lowercase()),
                    result.second.gatewayDevices().map { it.get("mac").asString })
                assertEquals(listOf((-41 - index).toString(), (-71 - index).toString()),
                    result.second.gatewayDevices().map { it.get("rssi").asString })
            }
            assertEquals("-43", peer.readPublish().second.gatewayDevices().single().get("rssi").asString)
            // The preceding SC02 packet already timed out. A later SM02 must be sent by itself.
            forward.offer(sm02Ad(SM02, now(), -74))
            assertEquals("-74", peer.readPublish().second.gatewayDevices().single().get("rssi").asString)
            withTimeout(5_000) { forward.state.first { it.stats.completedBroadcasts == 6L } }
            assertEquals(2L, forward.state.value.stats.merged)
            assertEquals(0, forward.state.value.stats.pending)
            assertTrue(forward.latencySnapshot().getValue(MqttLatency.AGGREGATION)!!.maxMs in 0.0..100.0)
            peer.assertNoPublish()
        }
    }

    @Test
    fun replacingEitherMemberOrClearingSelectionCancelsQueuedBroadcastsAndRequiresEnabling() = runBlocking {
        withForwarder { forward, _, peer, now ->
            val dual = MqttTargets(sc02 = FIRST, sm02 = SM02)
            val replacedSc02 = dual.copy(sc02 = SECOND)
            val replacedSm02 = replacedSc02.copy(sm02 = OTHER_SM02)
            forward.select(dual)
            forward.setEnabled(true, dual)
            forward.offer(sm02Ad(SM02, now(), -70))
            forward.select(replacedSc02)
            forward.offer(ad(SECOND, now()))
            assertFalse(forward.state.value.enabled)
            assertEquals(0, forward.sessionStats().pending)
            peer.assertNoPublish()
            forward.setEnabled(true, replacedSc02)
            forward.offer(ad(SECOND, now(), -47))
            forward.select(replacedSm02)
            forward.offer(sm02Ad(OTHER_SM02, now(), -78))
            assertFalse(forward.state.value.enabled)
            peer.assertNoPublish()
            forward.setEnabled(true, replacedSm02)
            val at = now()
            forward.offer(ad(FIRST, at, -97))
            forward.offer(sm02Ad(SM02, at, -98))
            forward.offer(ad(SECOND, at, -48))
            forward.offer(sm02Ad(OTHER_SM02, at, -79))
            assertEquals(listOf("-48", "-79"), peer.readPublish().second.gatewayDevices().map { it.get("rssi").asString })
            forward.offer(ad(SECOND, now()))
            forward.select(MqttTargets(sc02 = SECOND))
            forward.offer(ad(SECOND, now()))
            forward.select(MqttTargets())
            forward.setEnabled(true, MqttTargets())
            assertFalse(forward.state.value.enabled)
            peer.assertNoPublish()
        }
    }

    @Test
    fun unexpectedPublishExceptionReleasesPendingAndTheNextBroadcastStillPublishes() = runBlocking {
        var calls = 0
        withForwarder(
            publish = { _, _, _, completion ->
                if (++calls == 1) throw IllegalStateException("synthetic publish failure")
                completion(null)
                true
            },
        ) { forward, _, _, now ->
            val selection = MqttTargets(sc02 = FIRST)
            forward.select(selection)
            forward.setEnabled(true, selection)
            forward.offer(ad(FIRST, now()))
            forward.offer(ad(FIRST, now()))
            withTimeout(5_000) { forward.state.first { it.stats.completed == 1L } }
            val state = forward.state.value
            assertEquals(0, state.stats.pending)
            assertEquals(1L, state.failed)
            assertEquals(1L, state.stats.submitted)
            assertEquals("synthetic publish failure", state.records.last().reason)
        }
    }

    @Test
    fun reconnectRejectsPreConnectionTimestampsAndKeepsPendingBounded() = runBlocking {
        withForwarder { forward, broker, peer, now ->
            val dual = MqttTargets(sc02 = FIRST, sm02 = SM02)
            forward.select(dual)
            forward.setEnabled(true, dual)
            val before = now()
            forward.offer(ad(FIRST, before))
            peer.close()
            withTimeout(5_000) { forward.state.first { it.unavailable >= 1L || it.failed >= 1L } }
            forward.offer(sm02Ad(SM02, now(), -98))
            broker.accept().use { newPeer ->
                newPeer.connect()
                newPeer.assertNoPublish()
                forward.offer(sm02Ad(SM02, before, -99))
                newPeer.assertNoPublish()
                val fresh = now()
                forward.offer(ad(FIRST, fresh, -51))
                forward.offer(sm02Ad(SM02, fresh, -52))
                assertEquals(listOf("-51", "-52"),
                    newPeer.readPublish().second.gatewayDevices().map { it.get("rssi").asString })
                withTimeout(5_000) { forward.state.first { it.stats.completedBroadcasts == 2L } }
                assertEquals(0, forward.sessionStats().pending)
                assertTrue(forward.sessionStats().unavailable >= 2)
            }
        }
    }

    @Test
    fun pacedDualDevicePipelineSubmitsEachBroadcastOnceAtThreeRates() = runBlocking {
        val sc02Raw = bytes(SC02_SAMPLE)
        val sm02Raw = bytes(SM02_SAMPLE)
        for (rate in listOf(200, 400, 1000)) MqttTestBroker().use { broker ->
            val owner = CoroutineScope(coroutineContext + Job())
            val origin = System.nanoTime() - 1_000_000_000
            val clock = { System.nanoTime() - origin }
            val mqtt = MqttClientManager(owner, MqttBroker.parse(broker.address), clock)
            val forward = MqttForwarder(owner, mqtt, elapsedNanos = clock, elapsedMillis = { clock() / 1_000_000 })
            val metrics = PacketMetrics()
            val pipeline = PacketPipeline(clock, metrics)
            val scan = ScanSession(publishDiscoveryOnPacket = false).apply { setScanning(true) }
            val worker = launch(Dispatchers.Default) { pipeline.run { ad, now -> scan.process(ad, now / 1_000_000).first } }
            try {
                mqtt.connect(MqttBroker.parse(broker.address)!!, "", "")
                broker.accept().use { peer ->
                    peer.connect()
                    withTimeout(5_000) { mqtt.state.first { it.connected } }
                    val selection = MqttTargets(sc02 = FIRST, sm02 = SM02)
                    forward.select(selection)
                    forward.setEnabled(true, selection)
                    val reader = async(Dispatchers.IO) {
                        var received = 0
                        while (received < rate) received += peer.readPublish().second.gatewayDevices().size
                        received
                    }
                    val started = clock()
                    val step = 1_000_000_000L / rate
                    for (i in 1..rate) {
                        val deadline = started + i * step
                        while (clock() < deadline) LockSupport.parkNanos(deadline - clock())
                        val at = clock()
                        val sc02 = i % 2 == 1
                        val packet = Advertisement(
                            if (sc02) FIRST else SM02, -60, System.currentTimeMillis(), at / 1_000_000,
                            if (sc02) sc02Raw else sm02Raw, i.toLong(), if (sc02) "SC02" else "SM02",
                            scanTimestampNanos = at, callbackElapsedNanos = at,
                        )
                        metrics.receive(packet)
                        pipeline.offer(packet)
                        forward.offer(packet)
                    }
                    pipeline.close()
                    withTimeout(5_000) { worker.join() }
                    val state = withTimeout(5_000) { forward.state.first { it.stats.completedBroadcasts == rate.toLong() } }
                    val rx = metrics.snapshot(clock())
                    val parseQueue = pipeline.queueStats()
                    val tx = state.stats
                    val delays = forward.latencySnapshot()
                    println("DUAL rate=$rate input=${rx.received} enqueued=${parseQueue.enqueued} processed=${rx.processed} " +
                        "parsePeak=${parseQueue.peak} parseWaitP95=${rx.session.queue?.p95Ms} parseP95=${rx.session.parse?.p95Ms} " +
                        "overflow=${parseQueue.overflow} submittedAds=${tx.submittedBroadcasts} completedAds=${tx.completedBroadcasts} " +
                        "messages=${tx.completed} merged=${tx.merged} busy=${tx.busy} mqttPeak=${tx.peak} " +
                        delays.entries.joinToString(" ") { (phase, delay) ->
                            "${phase.name}=P50:${delay?.p50Ms}/P95:${delay?.p95Ms}/max:${delay?.maxMs}"
                        })
                    assertEquals(rate, withTimeout(5_000) { reader.await() })
                    assertEquals(rate.toLong(), rx.statuses["SUCCESS"])
                    assertEquals(0L, parseQueue.overflow)
                    assertEquals(0L, tx.failed)
                    assertEquals(0L, tx.skipped)
                }
            } finally {
                pipeline.close()
                forward.stop()
                mqtt.close()
                owner.cancel()
            }
        }
    }

    private suspend fun withForwarder(
        publish: ((String, ByteArray, MqttConnection, (String?) -> Unit) -> Boolean)? = null,
        verify: suspend (MqttForwarder, MqttTestBroker, MqttTestBroker.Peer, () -> Long) -> Unit,
    ) {
        MqttTestBroker().use { broker ->
            val owner = CoroutineScope(currentCoroutineContext() + Job())
            val origin = System.nanoTime()
            val millis = { 1_000L + (System.nanoTime() - origin) / 1_000_000 }
            val endpoint = MqttBroker.parse(broker.address)!!
            val mqtt = MqttClientManager(owner, endpoint) { millis() * 1_000_000 }
            val forward = MqttForwarder(owner, mqtt, publish = publish ?: mqtt::publish, elapsedMillis = millis)
            try {
                mqtt.connect(endpoint, "", "")
                broker.accept().use { peer ->
                    peer.connect()
                    withTimeout(5_000) { mqtt.state.first { it.connected } }
                    verify(forward, broker, peer, millis)
                }
            } finally {
                forward.stop()
                mqtt.close()
                owner.cancel()
            }
        }
    }

    private fun String.gatewayDevices() = JsonParser.parseString(this).asJsonObject.getAsJsonArray("device").map { it.asJsonObject }

    private fun sm02Ad(address: String, seen: Long, rssi: Int, invalid: Boolean = false): Advertisement =
        Advertisement(address, rssi, 1_700_000_000_000, seen,
            sm02Raw(11 to if (invalid) 0xFF else 72).copyOf(62))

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
        const val SM02 = "C4:D1:04:00:00:7D"
        const val OTHER_SM02 = "C4:D1:04:00:00:7E"
    }
}
