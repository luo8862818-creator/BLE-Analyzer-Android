package com.example.vs_sc.domain

import com.example.vs_sc.data.ble.Advertisement
import com.example.vs_sc.data.protocol.PacketStatus
import com.example.vs_sc.data.protocol.ProtocolResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.atomic.AtomicBoolean

internal data class ParseTrace(
    val status: String,
    val protocol: Int?,
    val format: String?,
    val enqueueNanos: Long?,
    val startNanos: Long?,
    val endNanos: Long?,
)

internal data class ParseQueueStats(
    val capacity: Int,
    val pending: Int = 0,
    val peak: Int = 0,
    val enqueued: Long = 0,
    val overflow: Long = 0,
    val closed: Long = 0,
    val carriedIn: Int = 0,
)

internal class PacketPipeline(
    private val nowNanos: () -> Long,
    private val metrics: PacketMetrics,
    capacity: Int = 512,
) {
    private sealed interface Event {
        class Packet(
            val ad: Advertisement,
            val enqueuedAt: Long,
            val trace: ((ParseTrace) -> Unit)?,
        ) : Event
        class Control(val action: () -> Unit) : Event
    }

    private val queue = Channel<Event>(capacity + 32)
    private val lock = Any()
    private val tickPending = AtomicBoolean()
    private var stats = ParseQueueStats(capacity)

    fun queueStats(): ParseQueueStats = synchronized(lock) { stats }

    fun resetStats() = synchronized(lock) {
        stats = ParseQueueStats(stats.capacity, pending = stats.pending, peak = stats.pending, carriedIn = stats.pending)
    }

    fun tick(action: () -> Unit) {
        if (!tickPending.compareAndSet(false, true)) return
        val scheduled = queue.trySend(Event.Control {
            try { action() } finally { tickPending.set(false) }
        })
        if (!scheduled.isSuccess) tickPending.set(false)
    }

    fun offer(ad: Advertisement, trace: ((ParseTrace) -> Unit)? = null) {
        val rejected = synchronized(lock) {
            val full = stats.pending >= stats.capacity
            val sent = if (full) null else queue.trySend(Event.Packet(ad, nowNanos(), trace))
            when {
                sent?.isSuccess == true -> {
                    val pending = stats.pending + 1
                    stats = stats.copy(pending = pending, peak = maxOf(stats.peak, pending), enqueued = stats.enqueued + 1)
                    null
                }
                sent?.isClosed == true || stopped -> {
                    stats = stats.copy(closed = stats.closed + 1)
                    "QUEUE_CLOSED"
                }
                else -> {
                    stats = stats.copy(overflow = stats.overflow + 1)
                    "QUEUE_FULL"
                }
            }
        }
        if (rejected != null) trace?.invoke(ParseTrace(rejected, null, null, null, null, null))
    }

    suspend fun control(action: () -> Unit) {
        queue.send(Event.Control(action))
    }

    suspend fun run(
        afterParse: (Advertisement, Long) -> Unit = { _, _ -> },
        parse: (Advertisement, Long) -> ProtocolResult?,
    ) {
        for (event in queue) when (event) {
            is Event.Control -> event.action()
            is Event.Packet -> {
                synchronized(lock) { stats = stats.copy(pending = stats.pending - 1) }
                val start = nowNanos()
                val result = try {
                    parse(event.ad, start)
                } catch (error: CancellationException) {
                    event.trace?.invoke(ParseTrace("CANCELLED", null, null, event.enqueuedAt, start, nowNanos()))
                    throw error
                } catch (_: Exception) {
                    val end = nowNanos()
                    metrics.processed(event.ad, event.enqueuedAt, start, end, "EXCEPTION")
                    event.trace?.invoke(ParseTrace("EXCEPTION", null, null, event.enqueuedAt, start, end))
                    continue
                }
                val end = nowNanos()
                val status = result?.status?.name ?: PacketStatus.UNSUPPORTED.name
                metrics.processed(event.ad, event.enqueuedAt, start, end, status)
                afterParse(event.ad, end)
                event.trace?.invoke(ParseTrace(status, result?.protocol, result?.format?.name, event.enqueuedAt, start, end))
            }
        }
    }

    private var stopped = false

    fun close() = synchronized(lock) {
        stopped = true
        queue.close()
    }
}
