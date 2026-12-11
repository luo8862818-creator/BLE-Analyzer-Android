package com.example.vs_sc

import com.example.vs_sc.data.ble.Advertisement
import com.example.vs_sc.domain.PacketMetrics
import com.example.vs_sc.domain.PacketPipeline
import com.example.vs_sc.domain.ParseTrace
import com.example.vs_sc.domain.ScanSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import java.util.concurrent.locks.LockSupport

class PacketPipelineTest {
    @Test
    fun rejectsOverflowAndClosedInputContinuesAfterDecoderExceptionInOrder() = runBlocking {
        var now = 2_000_000_000L
        val metrics = PacketMetrics()
        val pipeline = PacketPipeline({ ++now }, metrics, capacity = 3)
        val traces = mutableMapOf<Long, ParseTrace>()
        val processed = mutableListOf<Long>()
        for (index in 1L..4) {
            val packet = ad(index, now)
            metrics.receive(packet)
            pipeline.offer(packet) { traces[index] = it }
        }
        assertEquals(3, pipeline.queueStats().pending)
        assertEquals(3, pipeline.queueStats().peak)
        assertEquals(1L, pipeline.queueStats().overflow)
        pipeline.close()
        pipeline.offer(ad(5L, now)) { traces[5L] = it }
        pipeline.run { packet, _ ->
            processed += packet.appSequence
            if (packet.appSequence == 2L) error("simulated decoder error")
            null
        }
        assertEquals(listOf(1L, 2L, 3L), processed)
        assertEquals(0, pipeline.queueStats().pending)
        assertEquals(1L, pipeline.queueStats().closed)
        assertEquals("QUEUE_FULL", traces[4]?.status)
        assertEquals("QUEUE_CLOSED", traces[5]?.status)
        assertEquals("EXCEPTION", traces[2]?.status)
        assertEquals(3L, metrics.snapshot(now).processed)
        assertTrue(traces[1]!!.startNanos!! >= traces[1]!!.enqueueNanos!!)
    }

    @Test
    fun latencyWindowsUseActualSamplesAndCountMonotonicClockAnomalies() {
        val metrics = PacketMetrics(sampleLimit = 4)
        val now = 80_000_000_000L
        val times = listOf(1L, 25L, 72L, 75L, 78L, 79L)
        for ((index, seconds) in times.withIndex()) {
            val at = seconds * 1_000_000_000L
            val delay = (index + 1L) * 1_000_000
            val packet = ad(index.toLong(), at, at - delay)
            metrics.receive(packet)
            metrics.processed(packet, at, at + delay, at + delay * 2, "SUCCESS")
        }
        metrics.receive(ad(7, now - 100_000_000, now + 1))
        metrics.receive(ad(8, now - 10_000_000, now - 12_000_000_000))
        val snapshot = metrics.snapshot(now)
        assertEquals(8L, snapshot.received)
        assertEquals(2L, snapshot.receivedLastSecond)
        assertEquals(1L, snapshot.invalidTimestamp)
        assertEquals(1L, snapshot.outOfOrder)
        assertEquals(6L, snapshot.session.queue?.count)
        assertEquals(4, snapshot.session.queue?.percentileSamples)
        assertEquals(3.5, snapshot.session.queue!!.averageMs, 0.0)
        assertEquals(4.0, snapshot.last10.queue!!.p50Ms, 0.0)
        assertEquals(6.0, snapshot.last60.queue!!.p95Ms, 0.0)
        assertEquals(4, snapshot.last10.callback?.percentileSamples)
        metrics.reset(now)
        assertEquals(0L, metrics.snapshot(now).received)
    }

    @Test
    fun advertisementOwnsItsRawBytes() {
        val source = byteArrayOf(1, 2, 3, 0)
        val packet = Advertisement(ADDRESS, -60, 10, 10, source)
        source[0] = 99
        packet.raw[1] = 99
        assertTrue(packet.raw.contentEquals(byteArrayOf(1, 2, 3, 0)))
    }

    @Test
    fun mixedDevicePacketLoadAt1x2x5x() = runBlocking {
        val processStart = System.nanoTime()
        fun now() = System.nanoTime() - processStart + 1_000_000_000L
        for (multiplier in listOf(1, 2, 5)) {
            val rate = 200 * multiplier
            val metrics = PacketMetrics()
            val pipeline = PacketPipeline(::now, metrics)
            val session = ScanSession(publishDiscoveryOnPacket = false)
            val started = now()
            session.setScanning(true)
            session.receive(ad(0, started))
            session.receive(ad(0, started, address = "C4:D1:04:00:00:7D", raw = SM02))
            session.select(ADDRESS, started / 1_000_000)
            session.select("C4:D1:04:00:00:7D", started / 1_000_000)
            session.goTo(com.example.vs_sc.domain.Screen.LIVE)
            val initialHeap = heapUsed()
            val worker = launch(Dispatchers.Default) {
                pipeline.run { packet, start -> session.process(packet, start / 1_000_000).first }
            }
            val interval = 1_000_000_000L / rate
            for (index in 1L..rate.toLong()) {
                val due = started + index * interval
                while (now() < due) LockSupport.parkNanos(due - now())
                val packet = when ((index % 4).toInt()) {
                    0 -> ad(index, now())
                    1 -> ad(index, now(), address = "48:52:01:00:06:3E")
                    2 -> ad(index, now(), address = "C4:D1:04:00:00:7D", raw = SM02)
                    else -> ad(index, now(), address = "C4:D1:04:00:00:7E", raw = SM02)
                }
                metrics.receive(packet)
                pipeline.offer(packet)
                if (index % (rate / 10) == 0L) pipeline.tick { session.publishLive(now() / 1_000_000, 0, index) }
            }
            pipeline.close()
            withTimeout(5_000) { worker.join() }
            val heapDelta = heapUsed() - initialHeap
            val stats = pipeline.queueStats()
            val snapshot = metrics.snapshot(now())
            val wait = snapshot.session.queue!!
            val parse = snapshot.session.parse!!
            println(String.format(Locale.ROOT,
                "SIMULATED %dx rate=%d input=%d enqueued=%d processed=%d peak=%d waitMaxMs=%.3f waitP95Ms=%.3f parseAvgMs=%.3f parseP95Ms=%.3f overflow=%d heapDeltaBytes=%d",
                multiplier, rate, snapshot.received, stats.enqueued, snapshot.processed, stats.peak,
                wait.maxMs, wait.p95Ms, parse.averageMs, parse.p95Ms, stats.overflow, heapDelta))
            assertEquals(rate.toLong(), snapshot.received)
            assertEquals(rate.toLong(), stats.enqueued)
            assertEquals(rate.toLong(), snapshot.processed)
            assertEquals(rate.toLong(), snapshot.statuses["SUCCESS"])
            assertEquals(0L, stats.overflow)
            assertEquals(0, stats.pending)
            session.publishLive(now() / 1_000_000, 0, rate.toLong())
            assertEquals(setOf(ADDRESS, "C4:D1:04:00:00:7D"), session.state.liveDevices.map { it.key.address }.toSet())
        }
    }

    private fun heapUsed(): Long = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }

    private fun ad(
        sequence: Long, callback: Long, seen: Long = callback, address: String = ADDRESS, raw: ByteArray = RAW,
    ) = Advertisement(
        address, -55, 1_700_000_000_000L, seen / 1_000_000, raw, sequence, null, seen, callback,
    )

    private companion object {
        const val ADDRESS = "48:52:01:00:06:3D"
        val RAW = "02 01 06 05 09 53 43 30 32 13 FF 56 53 02 01 01 00 06 3D A5 85 AE 90 00 10 20 10 05 00"
            .split(' ').map { it.toInt(16).toByte() }.toByteArray()
        val SM02 = "02 01 06 05 09 53 4D 30 32 15 FF 56 53 01 03 19 06 FF FF 15 14 36 64 42 48 42 10 52 76 4C 50"
            .split(' ').map { it.toInt(16).toByte() }.toByteArray()
    }
}
