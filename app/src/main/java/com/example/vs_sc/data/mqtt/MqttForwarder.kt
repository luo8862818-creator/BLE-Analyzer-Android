package com.example.vs_sc.data.mqtt

import com.example.vs_sc.data.ble.Advertisement
import com.example.vs_sc.data.ble.advertisementLength
import com.example.vs_sc.data.ble.hex
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.eclipse.paho.client.mqttv3.MqttException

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
    val address: String,
    val rssi: Int,
    val topic: String,
    private val raw: ByteArray,
    val json: String,
    val status: PublishStatus,
    val reason: String? = null,
) {
    val rawHex: String get() = raw.hex()
    val hexSummary: String get() = if (raw.size <= 20) rawHex else "${raw.copyOf(20).hex()} …"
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
) {
    val skipped get() = busy + unavailable + invalid + cancelled
}

internal data class MqttForwarding(
    val address: String? = null,
    val enabled: Boolean = false,
    val stats: MqttPublishStats = MqttPublishStats(),
    val lastAttemptAt: Long? = null,
    val records: List<PublishRecord> = emptyList(),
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
    private val elapsedMillis: () -> Long,
) {
    private class Work(
        val ad: Advertisement,
        val topic: String,
        val deviceNameHex: String,
        val connection: MqttConnection,
        val selection: Long,
        val activation: Long,
    ) {
        var record: PublishRecord? = null
        var returned = false
        var callbackArrived = false
        var callbackError: String? = null
    }

    private val lock = Any()
    private val forwarding = MutableStateFlow(MqttForwarding())
    val state = forwarding.asStateFlow()
    private val publishTopic = MutableStateFlow(savedTopic?.takeIf { topicError(it) == null } ?: DEFAULT_MQTT_TOPIC)
    val topic = publishTopic.asStateFlow()
    private var enabledSince: Long? = null
    private var selection = 0L
    private var activation = 0L
    private var deviceNameHex = ""
    private val pending = mutableSetOf<Work>()
    private val queue = Channel<Work>(MAX_PENDING_PUBLISHES)
    private var totals = MqttPublishStats()

    init {
        scope.launch(dispatcher) {
            for (work in queue) send(work)
        }
        scope.launch {
            mqtt.state.collect {
                synchronized(lock) {
                    val connection = mqtt.state.value
                    pending.filter { it.returned && it.connection !== connection }.forEach {
                        finish(it, "连接已断开，客户端未报告发布完成")
                    }
                }
            }
        }
    }

    fun select(address: String?) = synchronized(lock) {
        enabledSince = null
        selection++
        activation++
        deviceNameHex = address?.let(MqttPayload::deviceNameHex).orEmpty()
        forwarding.value = MqttForwarding(address)
    }

    fun setTopic(input: String): String? {
        val newTopic = input.trim()
        val error = topicError(newTopic)
        if (error == null) synchronized(lock) { publishTopic.value = newTopic }
        return error
    }

    fun setEnabled(enabled: Boolean, address: String?): Unit = synchronized(lock) {
        val current = forwarding.value
        val connection = mqtt.state.value
        if (!enabled) {
            stop()
        } else if (address != null && current.address == address && connection.connected && enabledSince == null) {
            enabledSince = elapsedMillis()
            forwarding.value = current.copy(enabled = true)
        }
    }

    fun stop(): Unit = synchronized(lock) {
        enabledSince = null
        activation++
        if (forwarding.value.enabled) forwarding.value = forwarding.value.copy(enabled = false)
    }

    fun offer(ad: Advertisement): Unit = synchronized(lock) {
        val current = forwarding.value
        val startedAt = enabledSince ?: return
        if (ad.address != current.address || ad.receivedAtElapsedMillis < startedAt) return
        val connection = mqtt.state.value
        if (!connection.connected) {
            count(selection) { copy(unavailable = unavailable + 1) }
            return
        }
        if (pending.size >= MAX_PENDING_PUBLISHES) {
            count(selection) { copy(busy = busy + 1) }
            return
        }
        val work = Work(ad, publishTopic.value, deviceNameHex, connection, selection, activation)
        pending.add(work)
        if (queue.trySend(work).isSuccess) {
            count(selection) { copy(pending = pending + 1, peak = maxOf(peak, pending + 1)) }
        } else {
            pending.remove(work)
            count(selection) { copy(busy = busy + 1) }
        }
    }

    fun sessionStats(): MqttPublishStats = synchronized(lock) { totals }

    private fun send(work: Work) {
        val raw = work.ad.raw
        val length = raw.advertisementLength()
        val json = if (length > 0) MqttPayload.encode(work.ad, length, work.deviceNameHex) else null
        val message = synchronized(lock) {
            when {
                work.activation != activation -> {
                    release(work)
                    count(work.selection) { copy(cancelled = cancelled + 1) }
                    return
                }
                work.connection !== mqtt.state.value -> {
                    release(work)
                    count(work.selection) { copy(unavailable = unavailable + 1) }
                    return
                }
                json == null -> {
                    release(work)
                    count(work.selection) { copy(invalid = invalid + 1) }
                    return
                }
            }
            val time = System.currentTimeMillis()
            val record = PublishRecord(
                time, work.ad.address, work.ad.rssi, work.topic, raw, json, PublishStatus.COMPLETED,
            )
            work.record = record
            count(work.selection) { copy(attempts = attempts + 1) }
            forwarding.value = forwarding.value.copy(lastAttemptAt = time)
            record
        }
        val accepted = try {
            publish(work.topic, message.json.toByteArray(Charsets.UTF_8), work.connection) { error ->
                synchronized(lock) {
                    work.callbackArrived = true
                    work.callbackError = error
                    if (work.returned) finish(work, error)
                }
            }
        } catch (_: MqttException) {
            false
        }
        synchronized(lock) {
            work.returned = true
            if (accepted) count(work.selection) { copy(submitted = submitted + 1) }
            when {
                !accepted -> finish(work, "MQTT 客户端未能提交广播")
                work.callbackArrived -> finish(work, work.callbackError)
                work.connection !== mqtt.state.value -> finish(work, "连接已断开，客户端未报告发布完成")
            }
        }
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

    private fun finish(work: Work, reason: String?) {
        if (!release(work)) return
        count(work.selection) {
            if (reason == null) copy(completed = completed + 1) else copy(failed = failed + 1)
        }
        if (selection != work.selection) return
        val current = forwarding.value
        val status = if (reason == null) PublishStatus.COMPLETED else PublishStatus.FAILED
        forwarding.value = current.copy(
            records = listOf(work.record!!.copy(status = status, reason = reason)) + current.records.take(MAX_RECORDS - 1),
        )
    }

    private companion object {
        const val MAX_PENDING_PUBLISHES = 64
        const val MAX_RECORDS = 30
    }
}
