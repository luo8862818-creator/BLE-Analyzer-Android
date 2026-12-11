package com.example.vs_sc.domain

import com.example.vs_sc.data.ble.Advertisement
import kotlin.math.ceil

private const val SECOND = 1_000_000_000L
private const val MILLIS = 1_000_000.0

internal data class Distribution(
    val count: Long,
    val percentileSamples: Int,
    val averageMs: Double,
    val p50Ms: Double,
    val p95Ms: Double,
    val p99Ms: Double,
    val maxMs: Double,
    val minMs: Double,
)

internal fun latencyDistribution(values: List<Long>): Distribution? {
    if (values.isEmpty()) return null
    val ordered = values.sorted()
    fun percentile(fraction: Double) = ordered[ceil(ordered.size * fraction).toInt() - 1] / MILLIS
    return Distribution(
        ordered.size.toLong(), ordered.size, ordered.average() / MILLIS, percentile(0.50), percentile(0.95), percentile(0.99),
        ordered.last() / MILLIS, ordered.first() / MILLIS,
    )
}

internal data class LatencyWindow(
    val callback: Distribution?,
    val queue: Distribution?,
    val parse: Distribution?,
    val total: Distribution?,
    val ui: Distribution? = null,
    val callbackToParse: Distribution? = null,
    val draw: Distribution? = null,
)

internal data class PacketMetricsSnapshot(
    val received: Long,
    val receivedLastSecond: Long,
    val rate10: Double,
    val rate60: Double,
    val lastWallMillis: Long?,
    val rssi: Int?,
    val intervals: Distribution?,
    val processed: Long,
    val statuses: Map<String, Long>,
    val late: Long,
    val outOfOrder: Long,
    val invalidTimestamp: Long,
    val slowProcessing: Long,
    val last10: LatencyWindow,
    val last60: LatencyWindow,
    val session: LatencyWindow,
    val processedLastSecond: Long,
)

internal class PacketMetrics(private val sampleLimit: Int = 8_192) {
    private data class SampleSnapshot(
        val points: List<Pair<Long, Long>>,
        val count: Long,
        val sum: Double,
        val min: Long,
        val max: Long,
    )

    private class Samples(private val limit: Int) {
        private val points = ArrayDeque<Pair<Long, Long>>(limit)
        private var count = 0L
        private var sum = 0.0
        private var min = Long.MAX_VALUE
        private var max = Long.MIN_VALUE

        fun add(at: Long, value: Long) {
            if (points.size == limit) points.removeFirst()
            points.addLast(at to value)
            count++
            sum += value
            min = minOf(min, value)
            max = maxOf(max, value)
        }

        fun copy() = SampleSnapshot(points.toList(), count, sum, min, max)

        fun clear() {
            points.clear()
            count = 0
            sum = 0.0
            min = Long.MAX_VALUE
            max = Long.MIN_VALUE
        }
    }

    private val lock = Any()
    private val callback = Samples(sampleLimit)
    private val queue = Samples(sampleLimit)
    private val parse = Samples(sampleLimit)
    private val total = Samples(sampleLimit)
    private val interval = Samples(sampleLimit)
    private val ui = Samples(sampleLimit)
    private val callbackToParse = Samples(sampleLimit)
    private val draw = Samples(sampleLimit)
    private val lastByAddress = LinkedHashMap<String, Long>(128, 0.75f, true)
    private val statuses = mutableMapOf<String, Long>()
    // 100 ms buckets keep rate counts exact per bucket even after latency samples roll over.
    private val rateTimes = LongArray(601) { -1 }
    private val rateCounts = LongArray(rateTimes.size)
    private val parseRateTimes = LongArray(11) { -1 }
    private val parseRateCounts = LongArray(parseRateTimes.size)
    private var since = 0L
    private var received = 0L
    private var processed = 0L
    private var late = 0L
    private var outOfOrder = 0L
    private var invalid = 0L
    private var slow = 0L
    private var lastWall: Long? = null
    private var lastRssi: Int? = null

    fun receive(ad: Advertisement) = synchronized(lock) {
        val at = ad.callbackElapsedNanos
        received++
        lastWall = ad.callbackWallTimeMillis
        lastRssi = ad.rssi
        val bucket = at / (SECOND / 10)
        val index = (bucket % rateTimes.size).toInt()
        if (rateTimes[index] != bucket) {
            rateTimes[index] = bucket
            rateCounts[index] = 0
        }
        rateCounts[index]++
        val seen = ad.scanTimestampNanos
        if (seen <= 0 || seen > at) {
            invalid++
        } else {
            callback.add(at, at - seen)
            val previous = lastByAddress[ad.address]
            if (previous == null || seen >= previous) {
                if (previous != null) interval.add(at, seen - previous)
                lastByAddress[ad.address] = seen
                if (lastByAddress.size > 1_024) lastByAddress.remove(lastByAddress.keys.first())
            } else {
                outOfOrder++
            }
        }
    }

    fun processed(ad: Advertisement, entered: Long, start: Long, end: Long, status: String) = synchronized(lock) {
        if (ad.callbackElapsedNanos < since) return@synchronized
        processed++
        val bucket = end / (SECOND / 10)
        val index = (bucket % parseRateTimes.size).toInt()
        if (parseRateTimes[index] != bucket) {
            parseRateTimes[index] = bucket
            parseRateCounts[index] = 0
        }
        parseRateCounts[index]++
        statuses[status] = (statuses[status] ?: 0) + 1
        if (start >= ad.callbackElapsedNanos && start >= entered) {
            queue.add(end, start - ad.callbackElapsedNanos)
        } else invalid++
        if (end >= start) {
            parse.add(end, end - start)
            if (end - start >= SECOND) slow++
        } else invalid++
        if (end >= ad.callbackElapsedNanos) callbackToParse.add(end, end - ad.callbackElapsedNanos)
        val seen = ad.scanTimestampNanos
        if (seen in 1..ad.callbackElapsedNanos && end >= seen) {
            total.add(end, end - seen)
            if (start - seen >= BROADCAST_TIMEOUT_MS * 1_000_000L) late++
        }
    }

    fun reset(now: Long) = synchronized(lock) {
        since = now
        received = 0
        processed = 0
        late = 0
        outOfOrder = 0
        invalid = 0
        slow = 0
        lastWall = null
        lastRssi = null
        statuses.clear()
        rateTimes.fill(-1)
        rateCounts.fill(0)
        parseRateTimes.fill(-1)
        parseRateCounts.fill(0)
        lastByAddress.clear()
        listOf(callback, queue, parse, total, interval, ui, callbackToParse, draw).forEach { it.clear() }
    }

    fun publishedToUi(ad: Advertisement, now: Long) = synchronized(lock) {
        if (ad.callbackElapsedNanos in since..now) ui.add(now, now - ad.callbackElapsedNanos)
    }

    fun drawnOnUi(ad: Advertisement, now: Long) = synchronized(lock) {
        if (ad.callbackElapsedNanos in since..now) draw.add(now, now - ad.callbackElapsedNanos)
    }

    fun lastSeenMillis(address: String): Long? = synchronized(lock) {
        lastByAddress[address]?.div(1_000_000L)
    }

    fun snapshot(now: Long): PacketMetricsSnapshot {
        val (counts, samples) = synchronized(lock) {
            val bucket = now / (SECOND / 10)
            fun count(buckets: Long): Long = rateTimes.indices.sumOf {
                if (rateTimes[it] >= 0 && bucket - rateTimes[it] in 0 until buckets) rateCounts[it] else 0L
            }
            PacketMetricsSnapshot(
                received, count(10), count(100) / 10.0, count(600) / 60.0, lastWall, lastRssi, null,
                processed, statuses.toMap(), late, outOfOrder, invalid, slow,
                EMPTY_WINDOW, EMPTY_WINDOW, EMPTY_WINDOW, parseRateTimes.indices.sumOf {
                    if (parseRateTimes[it] >= 0 && bucket - parseRateTimes[it] in 0..9) parseRateCounts[it] else 0L
                },
            ) to listOf(callback.copy(), queue.copy(), parse.copy(), total.copy(), interval.copy(), ui.copy(),
                callbackToParse.copy(), draw.copy())
        }
        fun summarize(index: Int, from: Long): Distribution? {
            val sample = samples[index]
            val values = sample.points.asSequence().filter { it.first > from }.map { it.second }.toList()
            val distribution = latencyDistribution(values) ?: return null
            return if (from != Long.MIN_VALUE) distribution else distribution.copy(
                count = sample.count, averageMs = sample.sum / sample.count / MILLIS,
                maxMs = sample.max / MILLIS, minMs = sample.min / MILLIS,
            )
        }
        fun window(from: Long) = LatencyWindow(
            summarize(0, from), summarize(1, from), summarize(2, from), summarize(3, from), summarize(5, from),
            summarize(6, from), summarize(7, from),
        )
        return counts.copy(
            intervals = summarize(4, now - 60 * SECOND),
            last10 = window(now - 10 * SECOND),
            last60 = window(now - 60 * SECOND),
            session = window(Long.MIN_VALUE),
        )
    }

    private companion object {
        val EMPTY_WINDOW = LatencyWindow(null, null, null, null)
    }
}
