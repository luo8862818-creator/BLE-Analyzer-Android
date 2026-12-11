package com.example.vs_sc

import com.example.vs_sc.data.ble.Advertisement
import com.example.vs_sc.data.ble.advertisementLength
import com.example.vs_sc.data.ble.compactHex
import com.example.vs_sc.data.history.RawRecorder
import com.example.vs_sc.data.history.RawRecordingStore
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
import kotlinx.coroutines.CoroutineDispatcher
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
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.DataInputStream
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import java.util.concurrent.locks.LockSupport

class MqttForwarderTest {
    @get:Rule val temp = TemporaryFolder()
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
                    assertEquals(Screen.DEVICES, scan.state.screen)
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
                publish = { _, _, _, _ -> false }, queueCapacity = 64, elapsedMillis = { 1_000L })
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
    fun forwardsSinglesImmediatelyAndPairsOnlyReadyBroadcasts() = runBlocking {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { worker ->
            withForwarder(dispatcher = worker) { forward, _, peer, now ->
                val dual = MqttTargets(sc02 = FIRST, sm02 = SM02)
                forward.select(dual)
                forward.setEnabled(true, dual)
                val rawSm02 = sm02Ad(SM02, now(), -73, invalid = true)
                forward.offer(ad(SECOND, now(), -90))
                forward.offer(rawSm02)
                val one = peer.readPublish().second.gatewayDevices().single()
                assertEquals(rawSm02.raw.compactHex(rawSm02.raw.advertisementLength()), one.get("adv").asString)
                assertEquals(MqttPayload.deviceNameHex(SM02), one.get("blename").asString)
                assertEquals(SM02.lowercase(), one.get("mac").asString)
                forward.offer(ad(FIRST, now(), -40))
                assertEquals("-40", peer.readPublish().second.gatewayDevices().single().get("rssi").asString)

                val gate = CountDownLatch(1)
                worker.executor.execute { gate.await(5, TimeUnit.SECONDS) }
                try {
                    val at = now()
                    forward.offer(ad(FIRST, at, -41))
                    forward.offer(ad(FIRST, at, -42))
                    forward.offer(sm02Ad(SM02, at, -71))
                    forward.offer(sm02Ad(SM02, at, -72))
                    forward.offer(ad(FIRST, at, -43))
                } finally {
                    gate.countDown()
                }
                repeat(2) { index ->
                    val (topic, json) = peer.readPublish()
                    assertEquals("VS/UPLINK/GE/BROADCAST/4851FFFFFF01", topic)
                    assertEquals(listOf(FIRST.lowercase(), SM02.lowercase()),
                        json.gatewayDevices().map { it.get("mac").asString })
                    assertEquals(listOf((-41 - index).toString(), (-71 - index).toString()),
                        json.gatewayDevices().map { it.get("rssi").asString })
                }
                assertEquals("-43", peer.readPublish().second.gatewayDevices().single().get("rssi").asString)
                withTimeout(5_000) { forward.state.first { it.stats.completedBroadcasts == 7L } }
                assertEquals(2L, forward.state.value.stats.merged)
                assertEquals(3L, forward.state.value.stats.single)
                assertEquals(0.0, forward.latencySnapshot().getValue(MqttLatency.AGGREGATION)!!.maxMs, 0.0)
                peer.assertNoPublish()
            }
        }
    }

    @Test
    fun deviceChangeAndStopCancelWorkAlreadyTakenByTheEncoder() = runBlocking {
        val entering = CountDownLatch(1)
        val continueEncoding = CountDownLatch(1)
        withForwarder(encode = { broadcasts ->
            entering.countDown()
            check(continueEncoding.await(5, TimeUnit.SECONDS))
            MqttPayload.encode(broadcasts)
        }) { forward, _, peer, now ->
            val dual = MqttTargets(sc02 = FIRST, sm02 = SM02)
            val replacement = dual.copy(sc02 = SECOND)
            forward.select(dual)
            forward.setEnabled(true, dual)
            forward.offer(ad(FIRST, now()))
            try {
                assertTrue(entering.await(5, TimeUnit.SECONDS))
                forward.offer(sm02Ad(SM02, now(), -70))
                forward.select(replacement)
                forward.offer(ad(SECOND, now(), -99))
                assertFalse(forward.state.value.enabled)
            } finally {
                continueEncoding.countDown()
            }
            peer.assertNoPublish()
            assertEquals(2L, forward.sessionStats().cancelled)
            assertEquals(0L, forward.sessionStats().submitted)
            forward.setEnabled(true, replacement)
            forward.offer(ad(SECOND, now(), -48))
            assertEquals("-48", peer.readPublish().second.gatewayDevices().single().get("rssi").asString)
            forward.stop()
            forward.offer(ad(SECOND, now(), -49))
            peer.assertNoPublish()
            assertEquals(1L, forward.sessionStats().submitted)
        }
    }

    @Test
    fun clientOwnedPublishesAreAccountedForAfterStopAndUnreturnedCallbacksExpire() = runBlocking {
        val callbacks = java.util.concurrent.LinkedBlockingQueue<(String?) -> Unit>()
        withForwarder(
            publish = { _, _, _, completion -> callbacks.add(completion) },
            completionTimeoutMs = 300,
        ) { forward, _, _, now ->
            val selected = MqttTargets(sc02 = FIRST)
            forward.select(selected)
            forward.setEnabled(true, selected)
            forward.offer(ad(FIRST, now()))
            val complete = checkNotNull(callbacks.poll(5, TimeUnit.SECONDS))
            forward.stop()
            assertEquals(1, forward.sessionStats().inFlightMessages)
            complete(null)
            assertEquals(1L, forward.sessionStats().completedBroadcasts)
            forward.setEnabled(true, selected)
            forward.offer(ad(FIRST, now()))
            val late = checkNotNull(callbacks.poll(5, TimeUnit.SECONDS))
            withTimeout(5_000) { forward.state.first { it.stats.failed == 1L } }
            late(null)
            assertEquals(0, forward.sessionStats().pending)
            assertEquals(1L, forward.sessionStats().completedBroadcasts)
            assertEquals(1L, forward.sessionStats().failedBroadcasts)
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
            peer.close()
            withTimeout(5_000) {
                while (forward.sessionStats().unavailable == 0L) {
                    forward.offer(sm02Ad(SM02, before, -98))
                    kotlinx.coroutines.delay(10)
                }
            }
            broker.accept().use { newPeer ->
                newPeer.connect()
                newPeer.assertNoPublish()
                forward.offer(sm02Ad(SM02, before, -99))
                newPeer.assertNoPublish()
                val fresh = now()
                forward.offer(ad(FIRST, fresh, -51))
                forward.offer(sm02Ad(SM02, fresh, -52))
                val first = newPeer.readPublish().second.gatewayDevices().map { it.get("rssi").asString }
                val next = if (first.size == 2) emptyList() else
                    newPeer.readPublish().second.gatewayDevices().map { it.get("rssi").asString }
                assertEquals(listOf("-51", "-52"), first + next)
                withTimeout(5_000) { forward.state.first { it.stats.completedBroadcasts == 2L } }
                assertEquals(0, forward.sessionStats().pending)
                assertTrue(forward.sessionStats().unavailable >= 2)
            }
        }
    }

    @Test
    fun pacedDualDevicePipelineSubmitsEachBroadcastOnceAtThreeRates() = runBlocking {
        val sc02Raw = bytes(SC02_SAMPLE).let { it.copyOf(it.advertisementLength()) }
        val sm02Raw = bytes(SM02_SAMPLE).let { it.copyOf(it.advertisementLength()) }
        val seconds = System.getenv("BLE_STRESS_SECONDS")?.toIntOrNull()?.coerceIn(1, 120) ?: 1
        for (rate in listOf(200, 400, 1000)) MqttTestBroker().use { broker ->
            val count = seconds * rate
            val random = Random(rate)
            val directory = if (seconds > 1) temp.newFolder() else null
            val recorder = directory?.let { RawRecorder(RawRecordingStore(it)) }
            val owner = CoroutineScope(coroutineContext + Job())
            val origin = System.nanoTime() - 1_000_000_000
            val clock = { System.nanoTime() - origin }
            val mqtt = MqttClientManager(owner, MqttBroker.parse(broker.address), clock)
            val forward = MqttForwarder(owner, mqtt, elapsedNanos = clock, elapsedMillis = { clock() / 1_000_000 })
            val metrics = PacketMetrics()
            val pipeline = PacketPipeline(clock, metrics)
            val scan = ScanSession(publishDiscoveryOnPacket = false).apply {
                setScanning(true)
                val now = clock() / 1_000_000
                receive(Advertisement(FIRST, -55, now, now, sc02Raw))
                receive(Advertisement(SM02, -66, now, now, sm02Raw))
                select(FIRST, now)
                select(SM02, now)
                goTo(Screen.LIVE)
            }
            val worker = launch(Dispatchers.Default) {
                pipeline.run(afterParse = { ad, end ->
                    val now = end / 1_000_000
                    scan.finishLiveProcessing(now)
                    scan.publishLive(now, pipeline.queueStats().overflow, 0)
                    if (scan.state.targets[ad.address]?.latest?.advertisement === ad) metrics.publishedToUi(ad, clock())
                }) { ad, now -> scan.process(ad, now / 1_000_000).first }
            }
            try {
                mqtt.connect(MqttBroker.parse(broker.address)!!, "", "")
                broker.accept().use { peer ->
                    peer.connect()
                    withTimeout(5_000) { mqtt.state.first { it.connected } }
                    val selection = MqttTargets(sc02 = FIRST, sm02 = SM02)
                    forward.select(selection)
                    forward.setEnabled(true, selection)
                    val reader = async(Dispatchers.IO) {
                        val received = BooleanArray(count + 1)
                        var objects = 0
                        while (objects < count) {
                            val json = try {
                                peer.readPublish().second
                            } catch (_: SocketTimeoutException) {
                                break
                            }
                            json.gatewayDevices().forEach { device ->
                                val id = device.get("adv").asString.takeLast(8).toInt(16)
                                check(id in 1..count && !received[id]) { "Unexpected Broker sequence $id" }
                                received[id] = true
                                objects++
                            }
                        }
                        objects
                    }
                    recorder?.let { assertTrue(it.start()) }
                    val started = clock()
                    val step = 1_000_000_000L / rate
                    for (i in 1..count) {
                        val profile = if (seconds == 1) 0 else ((i - 1) / (rate * 10)) % 6
                        val jitter = if (profile == 3) random.nextLong(step / 2) else 0L
                        val offset = if (profile == 4) (i / 8) * 8 * step else i * step
                        val deadline = started + offset + jitter
                        while (clock() < deadline) LockSupport.parkNanos(deadline - clock())
                        val at = clock()
                        val sc02 = when (profile) {
                            1 -> i % 8 != 0
                            2 -> i % 8 == 0
                            3 -> random.nextBoolean()
                            else -> i % 2 == 1
                        }
                        val seen = if (profile == 5 && i % 17 == 0) at - 20_000_000 else at
                        val raw = (if (sc02) sc02Raw else sm02Raw) + byteArrayOf(
                            5, 0x26, (i shr 24).toByte(), (i shr 16).toByte(), (i shr 8).toByte(), i.toByte(),
                        )
                        val packet = Advertisement(
                            if (sc02) FIRST else SM02, -60, System.currentTimeMillis(), seen / 1_000_000,
                            raw, i.toLong(), if (sc02) "SC02" else "SM02",
                            scanTimestampNanos = seen, callbackElapsedNanos = at,
                        )
                        forward.offer(packet)
                        metrics.receive(packet)
                        pipeline.offer(packet, recorder?.receive(packet))
                    }
                    val durationMs = (clock() - started) / 1_000_000
                    pipeline.close()
                    withTimeout(5_000) { worker.join() }
                    recorder?.stop()
                    val recovered = withTimeout(10_000) { reader.await() }
                    val state = withTimeout(5_000) { forward.state.first { it.stats.pending == 0 } }
                    val rx = metrics.snapshot(clock())
                    val parseQueue = pipeline.queueStats()
                    val tx = state.stats
                    val delays = forward.latencySnapshot()
                    val recording = recorder?.let { withTimeout(10_000) { it.status.first { status -> !status.finishing } } }
                    println("DUAL rate=$rate seconds=$seconds actualMs=$durationMs broker=$recovered recorded=${recording?.written} " +
                        "recordDrops=${recording?.overflow} traceDrops=${recording?.traceDrops} outOfOrder=${rx.outOfOrder} input=${rx.received} enqueued=${parseQueue.enqueued} processed=${rx.processed} " +
                        "parsePeak=${parseQueue.peak} PARSE_TOTAL=${rx.session.callbackToParse?.summary()} UI_STATE=${rx.session.ui?.summary()} " +
                        "overflow=${parseQueue.overflow} submittedAds=${tx.submittedBroadcasts} completedAds=${tx.completedBroadcasts} " +
                        "messages=${tx.completed} merged=${tx.merged} busy=${tx.busy} mqttPeak=${tx.peak} " +
                        delays.entries.joinToString(" ") { (phase, delay) ->
                            "${phase.name}=${delay?.summary()}"
                        })
                    assertEquals(count, recovered)
                    assertEquals(count.toLong(), rx.statuses["SUCCESS"])
                    assertEquals(count.toLong(), tx.submittedBroadcasts)
                    if (recording != null) {
                        assertTrue(recording.complete)
                        assertEquals(count.toLong(), recording.written)
                        val ids = mapOf("advertisement" to mutableSetOf<Int>(), "parse" to mutableSetOf())
                        directory!!.walkTopDown().filter { it.name.startsWith("packets-") }.forEach { file ->
                            file.useLines { lines -> lines.forEach { line ->
                                val row = JsonParser.parseString(line).asJsonObject
                                val id = row.get("appSequence").asInt
                                check(id in 1..count && ids.getValue(row.get("type").asString).add(id)) {
                                    "Unexpected recording sequence $id"
                                }
                            } }
                        }
                        ids.values.forEach { assertEquals(count, it.size) }
                    }
                    assertEquals(0L, parseQueue.overflow)
                    assertEquals(0L, tx.failed)
                    assertEquals(0L, tx.skipped)
                }
            } finally {
                pipeline.close()
                recorder?.close()
                forward.stop()
                mqtt.close()
                owner.cancel()
            }
        }
    }

    private fun com.example.vs_sc.domain.Distribution.summary() =
        "P50:$p50Ms/P95:$p95Ms/P99:$p99Ms/max:$maxMs"

    private suspend fun withForwarder(
        publish: ((String, ByteArray, MqttConnection, (String?) -> Unit) -> Boolean)? = null,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
        encode: (List<MqttPayload.Broadcast>) -> String = MqttPayload::encode,
        completionTimeoutMs: Long = 5_000,
        verify: suspend (MqttForwarder, MqttTestBroker, MqttTestBroker.Peer, () -> Long) -> Unit,
    ) {
        MqttTestBroker().use { broker ->
            val owner = CoroutineScope(currentCoroutineContext() + Job())
            val origin = System.nanoTime()
            val millis = { 1_000L + (System.nanoTime() - origin) / 1_000_000 }
            val endpoint = MqttBroker.parse(broker.address)!!
            val mqtt = MqttClientManager(owner, endpoint) { millis() * 1_000_000 }
            val forward = MqttForwarder(owner, mqtt, dispatcher = dispatcher, publish = publish ?: mqtt::publish,
                encode = encode, completionTimeoutMs = completionTimeoutMs, elapsedMillis = millis)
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
        val (header, body) = readApplicationPacket()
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
