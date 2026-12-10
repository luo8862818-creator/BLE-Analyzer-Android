package com.example.vs_sc.data.mqtt

import com.example.vs_sc.data.ble.Advertisement
import com.example.vs_sc.data.ble.advertisementLength
import com.example.vs_sc.data.ble.hex
import com.example.vs_sc.domain.Distribution
import com.example.vs_sc.domain.latencyDistribution
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal const val DEFAULT_MQTT_MERGE_WINDOW_MS = 100L
private const val NANOS_PER_MS = 1_000_000L

internal const val DEFAULT_MQTT_TOPIC = "VS/UPLINK/GE/BROADCAST/$MQTT_USB_MAC"

private fun topicError(topic: String): String? = when {
    topic.isBlank() -> "请输入发布主题"
    '+' in topic || '#' in topic -> "发布主题不能包含通配符 + 或 #"
    topic.any { it.isISOControl() } || !Charsets.UTF_8.newEncoder().canEncode(topic) -> "发布主题包含无效字符"
    topic.toByteArray(Charsets.UTF_8).size > 65_535 -> "发布主题不能超过 65535 字节"
    else -> null
}

internal enum class PublishStatus(val label: String) {
    COMPLETED("客户端已完成"), FAILED("失败"),
}

internal data class PublishRecord(
    val time: Long,
    val topic: String,
    val broadcasts: List<MqttPayload.Broadcast>,
    val json: String,
    val status: PublishStatus,
    val reason: String? = null,
)

internal fun MqttPayload.Broadcast.hexSummary(): String =
    if (raw.size <= 20) raw.hex() else "${raw.copyOf(20).hex()} …"

internal enum class MqttLatency(val label: String) {
    ENQUEUE("回调 → MQTT 入队"),
    AGGREGATION("双设备合并等待"),
    QUEUE("可发送 → 开始编码"),
    ENCODE("JSON 编码"),
    SUBMIT("publish 调用"),
    COMPLETE("提交 → 客户端回调"),
}

internal data class MqttTargets(val sc02: String? = null, val sm02: String? = null) {
    val addresses: Set<String> = listOfNotNull(sc02, sm02).toSet()
    val dual get() = addresses.size == 2
}

internal data class MqttPublishStats(
    val attempts: Long = 0,
    val submitted: Long = 0,
    val completed: Long = 0,
    val failed: Long = 0,
    val busy: Long = 0,
    val unavailable: Long = 0,
    val invalid: Long = 0,
    val cancelled: Long = 0,
    val pending: Int = 0,
    val peak: Int = 0,
    val submittedBroadcasts: Long = 0,
    val completedBroadcasts: Long = 0,
    val merged: Long = 0,
) {
    val skipped get() = busy + unavailable + invalid + cancelled
}

internal data class MqttForwarding(
    val targets: MqttTargets = MqttTargets(),
    val enabled: Boolean = false,
    val stats: MqttPublishStats = MqttPublishStats(),
    val lastAttemptAt: Long? = null,
    val records: List<PublishRecord> = emptyList(),
    val lastFailure: String? = null,
) {
    val attempts get() = stats.attempts
    val submitted get() = stats.submitted
    val failed get() = stats.failed
    val busy get() = stats.busy
    val unavailable get() = stats.unavailable
    val invalid get() = stats.invalid
    val skipped get() = stats.skipped
}

internal class MqttForwarder(
    scope: CoroutineScope,
    private val mqtt: MqttClientManager,
    savedTopic: String? = null,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val publish: (String, ByteArray, MqttConnection, (String?) -> Unit) -> Boolean = mqtt::publish,
    private val elapsedNanos: (() -> Long)? = null,
    private val elapsedMillis: () -> Long,
) {
    private class Work(
        val ad: Advertisement,
        val topic: String,
        val deviceNameHex: String,
        val connection: MqttConnection,
        val selection: Long,
        val activation: Long,
        val enqueuedAt: Long,
    )

    private class Publication(
        val works: List<Work>,
        val record: PublishRecord,
        val startedAt: Long,
    ) {
        val first get() = works.first()
        var returned = false
        var callbackAt: Long? = null
        var callbackError: String? = null
    }

    private data class Batch(val works: List<Work>, val readyAt: Long)

    private val lock = Any()
    private val forwarding = MutableStateFlow(MqttForwarding())
    val state = forwarding.asStateFlow()
    private val publishTopic = MutableStateFlow(savedTopic?.takeIf { topicError(it) == null } ?: DEFAULT_MQTT_TOPIC)
    val topic = publishTopic.asStateFlow()
    private var enabledSince: Long? = null
    private var selection = 0L
    private var activation = 0L
    private var deviceNames = emptyMap<String, String>()
    private val pending = mutableSetOf<Work>()
    private val waiting = ArrayDeque<Work>(MAX_PENDING_PUBLISHES)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val inFlight = mutableSetOf<Publication>()
    private val latencies = MqttLatency.entries.associateWith { ArrayDeque<Long>(1024) }
    private var totals = MqttPublishStats()

    init {
        scope.launch(dispatcher) { drain() }
        scope.launch {
            mqtt.state.collect {
                synchronized(lock) {
                    discardDisconnected()
                    inFlight.filter { it.returned && it.first.connection !== mqtt.state.value }.forEach {
                        finish(it, "连接已断开，客户端未报告发布完成")
                    }
                    wake.trySend(Unit)
                }
            }
        }
    }

    fun select(targets: MqttTargets) = synchronized(lock) {
        if (targets == forwarding.value.targets) return@synchronized
        stopLocked()
        selection++
        deviceNames = targets.addresses.associateWith(MqttPayload::deviceNameHex)
        forwarding.value = MqttForwarding(targets)
    }

    fun setTopic(input: String): String? {
        val newTopic = input.trim()
        val error = topicError(newTopic)
        if (error == null) synchronized(lock) { publishTopic.value = newTopic }
        return error
    }

    fun setEnabled(enabled: Boolean, targets: MqttTargets): Unit = synchronized(lock) {
        val current = forwarding.value
        val connection = mqtt.state.value
        if (!enabled) {
            stopLocked()
        } else if (targets.addresses.isNotEmpty() && current.targets == targets && connection.connected && enabledSince == null) {
            enabledSince = nowNanos()
            forwarding.value = current.copy(enabled = true)
        }
    }

    fun stop(): Unit = synchronized(lock) { stopLocked() }

    private fun stopLocked() {
        enabledSince = null
        activation++
        while (waiting.isNotEmpty()) skip(waiting.removeFirst()) { copy(cancelled = cancelled + 1) }
        if (forwarding.value.enabled) forwarding.value = forwarding.value.copy(enabled = false)
        wake.trySend(Unit)
    }

    fun offer(ad: Advertisement): Unit = synchronized(lock) {
        val startedAt = enabledSince ?: return
        val name = deviceNames[ad.address] ?: return
        val receivedAt = ad.scanTimestampNanos.takeIf { it in 1..ad.callbackElapsedNanos } ?: ad.callbackElapsedNanos
        if (receivedAt < startedAt) return
        val connection = mqtt.state.value
        if (!connection.connected || receivedAt < (connection.connectedAtElapsedNanos ?: 0)) {
            count(selection) { copy(unavailable = unavailable + 1) }
            return
        }
        if (pending.size >= MAX_PENDING_PUBLISHES) {
            count(selection) { copy(busy = busy + 1) }
            return
        }
        val enqueued = nowNanos()
        val work = Work(ad, publishTopic.value, name, connection, selection, activation, enqueued)
        pending.add(work)
        waiting.addLast(work)
        sample(MqttLatency.ENQUEUE, enqueued - ad.callbackElapsedNanos)
        count(selection) { copy(pending = pending + 1, peak = maxOf(peak, pending + 1)) }
        wake.trySend(Unit)
    }

    fun sessionStats(): MqttPublishStats = synchronized(lock) { totals }

    fun latencySnapshot(): Map<MqttLatency, Distribution?> =
        synchronized(lock) { latencies.mapValues { it.value.toList() } }.mapValues { latencyDistribution(it.value) }

    private suspend fun drain() {
        while (true) {
            var waitNanos: Long? = null
            val batch = synchronized(lock) {
                discardDisconnected()
                val first = waiting.firstOrNull() ?: return@synchronized null
                if (!forwarding.value.targets.dual) {
                    return@synchronized Batch(listOf(waiting.removeFirst()), first.enqueuedAt)
                }
                val deadline = first.ad.callbackElapsedNanos + DEFAULT_MQTT_MERGE_WINDOW_MS * NANOS_PER_MS
                val partnerIndex = waiting.indexOfFirst {
                    it.ad.address != first.ad.address && it.topic == first.topic &&
                        it.ad.callbackElapsedNanos in first.ad.callbackElapsedNanos..deadline
                }
                if (partnerIndex >= 0) {
                    val partner = waiting.removeAt(partnerIndex)
                    Batch(listOf(waiting.removeFirst(), partner), maxOf(first.enqueuedAt, partner.enqueuedAt))
                } else {
                    val remaining = deadline - nowNanos()
                    if (remaining > 0) {
                        waitNanos = remaining
                        null
                    } else {
                        Batch(listOf(waiting.removeFirst()), maxOf(first.enqueuedAt, deadline))
                    }
                }
            }
            val timeoutNanos = waitNanos
            when {
                batch != null -> send(batch)
                timeoutNanos != null -> withTimeoutOrNull((timeoutNanos + NANOS_PER_MS - 1) / NANOS_PER_MS) { wake.receive() }
                else -> wake.receive()
            }
        }
    }

    private fun send(batch: Batch) {
        val started = nowNanos()
        val valid = mutableListOf<Work>()
        val broadcasts = mutableListOf<MqttPayload.Broadcast>()
        val payload: ByteArray
        val json: String
        try {
            for (work in batch.works) {
                val raw = work.ad.raw
                val length = raw.advertisementLength()
                if (length == 0) {
                    synchronized(lock) { skip(work) { copy(invalid = invalid + 1) } }
                } else {
                    valid.add(work)
                    broadcasts.add(MqttPayload.Broadcast(work.ad, raw, length, work.deviceNameHex))
                }
            }
            if (valid.isEmpty()) return
            json = MqttPayload.encode(broadcasts)
            payload = json.toByteArray(Charsets.UTF_8)
        } catch (error: CancellationException) {
            synchronized(lock) { batch.works.forEach { skip(it) { copy(cancelled = cancelled + 1) } } }
            throw error
        } catch (error: Exception) {
            synchronized(lock) {
                batch.works.forEach { skip(it) { copy(failed = failed + 1) } }
                failure(batch.works.first().selection, error.message ?: "MQTT 广播编码失败")
            }
            return
        }
        val first = valid.first()
        val publication = synchronized(lock) {
            if (first.activation != activation) {
                valid.forEach { skip(it) { copy(cancelled = cancelled + 1) } }
                return
            }
            if (first.connection !== mqtt.state.value) {
                valid.forEach { skip(it) { copy(unavailable = unavailable + 1) } }
                return
            }
            val submitting = nowNanos()
            for (work in valid) {
                if (forwarding.value.targets.dual) sample(MqttLatency.AGGREGATION, batch.readyAt - work.enqueuedAt)
                sample(MqttLatency.QUEUE, started - maxOf(batch.readyAt, work.enqueuedAt))
            }
            sample(MqttLatency.ENCODE, submitting - started)
            val time = System.currentTimeMillis()
            val record = PublishRecord(time, first.topic, broadcasts, json, PublishStatus.COMPLETED)
            count(first.selection) { copy(attempts = attempts + 1) }
            forwarding.value = forwarding.value.copy(lastAttemptAt = time)
            Publication(valid, record, submitting).also(inFlight::add)
        }
        var rejection = "MQTT 客户端未能提交广播"
        val accepted = try {
            publish(first.topic, payload, first.connection) { error ->
                val at = nowNanos()
                synchronized(lock) {
                    if (publication in inFlight && publication.callbackAt == null) {
                        publication.callbackAt = at
                        publication.callbackError = error
                        if (publication.returned) finish(publication, error)
                    }
                }
            }
        } catch (error: CancellationException) {
            synchronized(lock) {
                inFlight.remove(publication)
                valid.forEach { skip(it) { copy(cancelled = cancelled + 1) } }
            }
            throw error
        } catch (error: Exception) {
            rejection = error.message ?: rejection
            false
        }
        val ended = nowNanos()
        synchronized(lock) {
            sample(MqttLatency.SUBMIT, ended - publication.startedAt)
            publication.returned = true
            if (accepted) count(first.selection) {
                copy(submitted = submitted + 1, submittedBroadcasts = submittedBroadcasts + valid.size,
                    merged = merged + if (valid.size == 2) 1 else 0)
            }
            when {
                !accepted -> finish(publication, rejection)
                publication.callbackAt != null -> finish(publication, publication.callbackError)
                first.connection !== mqtt.state.value -> finish(publication, "连接已断开，客户端未报告发布完成")
            }
        }
    }

    private fun nowNanos(): Long = elapsedNanos?.invoke() ?: elapsedMillis() * NANOS_PER_MS

    private fun discardDisconnected() {
        val connection = mqtt.state.value
        val iterator = waiting.iterator()
        while (iterator.hasNext()) {
            val work = iterator.next()
            if (work.connection !== connection) {
                iterator.remove()
                skip(work) { copy(unavailable = unavailable + 1) }
            }
        }
    }

    private fun sample(phase: MqttLatency, nanos: Long) {
        if (nanos < 0) return
        val values = latencies.getValue(phase)
        if (values.size == 1024) values.removeFirst()
        values.addLast(nanos)
    }

    private fun count(selected: Long, change: MqttPublishStats.() -> MqttPublishStats) {
        totals = change(totals)
        if (selection == selected) {
            val current = forwarding.value
            forwarding.value = current.copy(stats = change(current.stats))
        }
    }

    private fun release(work: Work): Boolean {
        if (!pending.remove(work)) return false
        count(work.selection) { copy(pending = pending - 1) }
        return true
    }

    private fun skip(work: Work, change: MqttPublishStats.() -> MqttPublishStats) {
        if (release(work)) count(work.selection, change)
    }

    private fun failure(selected: Long, reason: String) {
        if (selection == selected) forwarding.value = forwarding.value.copy(lastFailure = reason)
    }

    private fun finish(publication: Publication, reason: String?) {
        if (!inFlight.remove(publication)) return
        val selected = publication.first.selection
        publication.works.forEach(::release)
        publication.callbackAt?.let { sample(MqttLatency.COMPLETE, it - publication.startedAt) }
        count(selected) {
            if (reason == null) copy(completed = completed + 1, completedBroadcasts = completedBroadcasts + publication.works.size)
            else copy(failed = failed + 1)
        }
        if (selection != selected) return
        val current = forwarding.value
        val status = if (reason == null) PublishStatus.COMPLETED else PublishStatus.FAILED
        forwarding.value = current.copy(
            lastFailure = reason ?: current.lastFailure,
            records = listOf(publication.record.copy(status = status, reason = reason)) + current.records.take(MAX_RECORDS - 1),
        )
    }

    private companion object {
        const val MAX_PENDING_PUBLISHES = 64
        const val MAX_RECORDS = 30
    }
}
