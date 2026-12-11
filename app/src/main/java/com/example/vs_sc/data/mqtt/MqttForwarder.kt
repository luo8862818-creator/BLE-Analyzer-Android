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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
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
    AGGREGATION("人为聚合等待"),
    QUEUE("MQTT 入队 → 开始编码"),
    ENCODE("JSON 编码"),
    SUBMIT("回调 → Publish 调用"),
    COMPLETE("回调 → 客户端完成"),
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
    val failedBroadcasts: Long = 0,
    val encodingFailures: Long = 0,
    val inFlightMessages: Int = 0,
    val inFlightBroadcasts: Int = 0,
    val merged: Long = 0,
) {
    val skipped get() = busy + unavailable + invalid + cancelled
    val single get() = submitted - merged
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
    private val encode: (List<MqttPayload.Broadcast>) -> String = MqttPayload::encode,
    private val elapsedNanos: (() -> Long)? = null,
    private val completionTimeoutMs: Long = 5_000,
    private val queueCapacity: Int = 1_024,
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
        val submittedAt: Long,
    ) {
        val first get() = works.first()
        var returned = false
        var callbackAt: Long? = null
        var callbackError: String? = null
    }

    private val lock = Any()
    // Only session changes and the client handoff use this gate. BLE offers use lock alone.
    private val submission = Any()
    private val forwarding = MutableStateFlow(MqttForwarding())
    val state = forwarding.asStateFlow()
    private val publishTopic = MutableStateFlow(savedTopic?.takeIf { topicError(it) == null } ?: DEFAULT_MQTT_TOPIC)
    val topic = publishTopic.asStateFlow()
    private var enabledSince: Long? = null
    private var selection = 0L
    private var activation = 0L
    private var deviceNames = emptyMap<String, String>()
    private val pending = mutableSetOf<Work>()
    private val waiting = ArrayDeque<Work>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val inFlight = mutableSetOf<Publication>()
    private val latencies = MqttLatency.entries.associateWith { ArrayDeque<Long>(1024) }
    private var totals = MqttPublishStats()

    init {
        scope.launch(dispatcher) { drain() }
        scope.launch(dispatcher) {
            while (true) {
                delay(minOf(250, completionTimeoutMs))
                val stalled = synchronized(lock) {
                    val now = nowNanos()
                    val expired = inFlight.filter { it.returned && now - it.submittedAt >= completionTimeoutMs * NANOS_PER_MS }
                    expired.forEach { finish(it, "等待 MQTT 客户端完成超时，发送结果未知") }
                    expired.firstOrNull()?.first?.connection
                }
                if (stalled != null) mqtt.recoverStalledPublish(stalled)
            }
        }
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

    fun select(targets: MqttTargets) = synchronized(submission) {
        synchronized(lock) {
            if (targets != forwarding.value.targets) {
                stopLocked()
                selection++
                deviceNames = targets.addresses.associateWith(MqttPayload::deviceNameHex)
                forwarding.value = MqttForwarding(targets)
            }
        }
    }

    fun setTopic(input: String): String? {
        val newTopic = input.trim()
        val error = topicError(newTopic)
        if (error == null) synchronized(lock) { publishTopic.value = newTopic }
        return error
    }

    fun setEnabled(enabled: Boolean, targets: MqttTargets) {
        if (!enabled) stop() else synchronized(lock) {
            val current = forwarding.value
            if (targets.addresses.isNotEmpty() && current.targets == targets && mqtt.state.value.connected && enabledSince == null) {
                enabledSince = nowNanos()
                forwarding.value = current.copy(enabled = true)
            }
        }
    }

    fun stop(): Unit = synchronized(submission) { synchronized(lock) { stopLocked() } }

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
        val receivedAt = ad.observationNanos
        if (receivedAt < startedAt) return
        val connection = mqtt.state.value
        if (!connection.connected || receivedAt < (connection.connectedAtElapsedNanos ?: 0)) {
            count(selection) { copy(unavailable = unavailable + 1) }
            return
        }
        if (pending.size >= queueCapacity) {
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
            val batch = synchronized(lock) {
                discardDisconnected()
                val first = waiting.removeFirstOrNull() ?: return@synchronized null
                val partnerIndex = waiting.indexOfFirst {
                    it.ad.address != first.ad.address && it.topic == first.topic && it.connection === first.connection
                }
                if (partnerIndex < 0) listOf(first) else listOf(first, waiting.removeAt(partnerIndex))
            }
            if (batch == null) wake.receive() else send(batch)
        }
    }

    private fun send(batch: List<Work>) {
        val started = nowNanos()
        val valid = mutableListOf<Work>()
        val broadcasts = mutableListOf<MqttPayload.Broadcast>()
        val payload: ByteArray
        val json: String
        try {
            for (work in batch) {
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
            json = encode(broadcasts)
            payload = json.toByteArray(Charsets.UTF_8)
        } catch (error: CancellationException) {
            synchronized(lock) { batch.forEach { skip(it) { copy(cancelled = cancelled + 1) } } }
            throw error
        } catch (error: Exception) {
            synchronized(lock) {
                batch.forEach { skip(it) { copy(encodingFailures = encodingFailures + 1) } }
                failure(batch.first().selection, error.message ?: "MQTT 广播编码失败")
            }
            return
        }
        synchronized(submission) { submit(valid, broadcasts, json, payload, started) }
    }

    private fun submit(
        valid: List<Work>,
        broadcasts: List<MqttPayload.Broadcast>,
        json: String,
        payload: ByteArray,
        started: Long,
    ) {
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
                sample(MqttLatency.AGGREGATION, 0)
                sample(MqttLatency.QUEUE, started - work.enqueuedAt)
                sample(MqttLatency.SUBMIT, submitting - work.ad.callbackElapsedNanos)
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
        synchronized(lock) {
            publication.returned = true
            if (accepted) count(first.selection) {
                copy(submitted = submitted + 1, submittedBroadcasts = submittedBroadcasts + valid.size,
                    merged = merged + if (valid.size == 2) 1 else 0,
                    inFlightMessages = inFlightMessages + 1, inFlightBroadcasts = inFlightBroadcasts + valid.size)
            }
            when {
                !accepted -> finish(publication, rejection, accepted = false)
                publication.callbackAt != null -> finish(publication, publication.callbackError)
                first.connection !== mqtt.state.value -> finish(publication, "连接已断开，客户端未报告发布完成")
            }
        }
    }

    private fun nowNanos(): Long = elapsedNanos?.invoke() ?: elapsedMillis() * NANOS_PER_MS

    private fun discardDisconnected() {
        val connection = mqtt.state.value
        if (waiting.firstOrNull()?.connection === connection) return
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

    private fun finish(publication: Publication, reason: String?, accepted: Boolean = true) {
        if (!inFlight.remove(publication)) return
        val selected = publication.first.selection
        publication.works.forEach(::release)
        publication.callbackAt?.let { at ->
            publication.works.forEach { sample(MqttLatency.COMPLETE, at - it.ad.callbackElapsedNanos) }
        }
        if (accepted) count(selected) {
            copy(inFlightMessages = inFlightMessages - 1, inFlightBroadcasts = inFlightBroadcasts - publication.works.size)
        }
        count(selected) {
            if (reason == null) copy(completed = completed + 1, completedBroadcasts = completedBroadcasts + publication.works.size)
            else copy(failed = failed + 1, failedBroadcasts = failedBroadcasts + publication.works.size)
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
        const val MAX_RECORDS = 30
    }
}
