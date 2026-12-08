package com.example.vs_sc.data.mqtt

import com.example.vs_sc.data.ble.hex
import com.example.vs_sc.domain.CapturedPacket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.eclipse.paho.client.mqttv3.MqttException

internal const val DEFAULT_MQTT_TOPIC = "VS/UPLINK/GE/BROADCAST/4851FFFFFF01"

private fun topicError(topic: String): String? = when {
    topic.isBlank() -> "请输入发布主题"
    '+' in topic || '#' in topic -> "发布主题不能包含通配符 + 或 #"
    topic.any { it.isISOControl() } || !Charsets.UTF_8.newEncoder().canEncode(topic) -> "发布主题包含无效字符"
    topic.toByteArray(Charsets.UTF_8).size > 65_535 -> "发布主题不能超过 65535 字节"
    else -> null
}

internal enum class PublishStatus(val label: String) {
    SUBMITTED("客户端已提交"), FAILED("失败"), SKIPPED("已跳过"),
}

internal data class PublishRecord(
    val time: Long,
    val address: String,
    val rssi: Int,
    val topic: String,
    val rawHex: String,
    val json: String?,
    val status: PublishStatus,
    val reason: String? = null,
) {
    val hexSummary: String get() = if (rawHex.length <= 59) rawHex else "${rawHex.take(59)} …"
}

internal data class MqttForwarding(
    val address: String? = null,
    val enabled: Boolean = false,
    val attempts: Long = 0,
    val submitted: Long = 0,
    val failed: Long = 0,
    val rateLimited: Long = 0,
    val busy: Long = 0,
    val unavailable: Long = 0,
    val invalid: Long = 0,
    val lastAttemptAt: Long? = null,
    val records: List<PublishRecord> = emptyList(),
) {
    val skipped get() = rateLimited + busy + unavailable + invalid
}

// Capture runs on the analyzer's worker. The lock serializes the final address/switch check
// and nonblocking Paho handoff against selection and lifecycle changes.
internal class MqttForwarder(
    private val scope: CoroutineScope,
    private val mqtt: MqttClientManager,
    savedTopic: String? = null,
    private val elapsedMillis: () -> Long,
) {
    private class Permit(val connection: MqttConnection, val startedAt: Long)
    private class Work(val packet: CapturedPacket, val permit: Permit, val selection: Long) {
        var record: PublishRecord? = null
    }

    private val lock = Any()
    private val forwarding = MutableStateFlow(MqttForwarding())
    val state = forwarding.asStateFlow()
    private val publishTopic = MutableStateFlow(savedTopic?.takeIf { topicError(it) == null } ?: DEFAULT_MQTT_TOPIC)
    val topic = publishTopic.asStateFlow()
    private var permit: Permit? = null
    private var selection = 0L
    private var pending: Work? = null
    private var nextPublishAt = Long.MIN_VALUE

    init {
        scope.launch {
            mqtt.state.collect {
                synchronized(lock) {
                    val connection = mqtt.state.value
                    if (permit?.connection !== connection) stop()
                    val work = pending
                    val record = work?.record
                    if (work != null && record != null && work.permit.connection !== connection) {
                        finish(work, record.copy(status = PublishStatus.FAILED, reason = "连接已断开，未确认客户端提交"))
                    }
                }
            }
        }
    }

    fun select(address: String?) = synchronized(lock) {
        permit = null
        selection++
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
        } else if (address != null && current.address == address && connection.connected && permit == null) {
            permit = Permit(connection, elapsedMillis())
            forwarding.value = current.copy(enabled = true)
        }
    }

    fun stop(): Unit = synchronized(lock) {
        permit = null
        if (forwarding.value.enabled) forwarding.value = forwarding.value.copy(enabled = false)
    }

    fun offer(packet: CapturedPacket) {
        val work = synchronized(lock) {
            val current = forwarding.value
            val active = permit ?: return
            val ad = packet.advertisement
            if (ad.address != current.address || ad.receivedAtElapsedMillis <= active.startedAt) return
            val now = elapsedMillis()
            when {
                active.connection !== mqtt.state.value -> forwarding.value = current.copy(unavailable = current.unavailable + 1)
                ad.raw.isEmpty() || now - ad.receivedAtElapsedMillis > MAX_PACKET_AGE_MS ->
                    forwarding.value = current.copy(invalid = current.invalid + 1)
                now < nextPublishAt -> forwarding.value = current.copy(rateLimited = current.rateLimited + 1)
                pending != null -> forwarding.value = current.copy(busy = current.busy + 1)
                else -> return@synchronized Work(packet, active, selection).also { pending = it }
            }
            return
        }
        scope.launch {
            val payload = withContext(Dispatchers.Default) {
                runCatching { MqttPayload.from(work.packet) }.getOrNull()
            }
            publish(work, payload)
        }
    }

    private fun publish(work: Work, payload: MqttPayload?): Unit = synchronized(lock) {
        val ad = work.packet.advertisement
        val current = forwarding.value
        if (pending !== work) return
        if (permit !== work.permit || ad.address != current.address || work.permit.connection !== mqtt.state.value) {
            pending = null
            return
        }
        val now = elapsedMillis()
        if (now - ad.receivedAtElapsedMillis > MAX_PACKET_AGE_MS) {
            forwarding.value = current.copy(invalid = current.invalid + 1)
            pending = null
            return
        }
        val record = PublishRecord(
            System.currentTimeMillis(), ad.address, ad.rssi, publishTopic.value,
            payload?.rawHex ?: ad.raw.hex(), payload?.json, PublishStatus.SUBMITTED,
        )
        if (payload == null) {
            finish(work, record.copy(status = PublishStatus.FAILED, reason = "无法生成广播 JSON"))
            return
        }

        var publishError: String? = null
        val attempted = try {
            mqtt.publish(record.topic, payload.json.toByteArray(Charsets.UTF_8)) { error ->
                synchronized(lock) {
                    finish(work, if (error == null) record else record.copy(status = PublishStatus.FAILED, reason = error))
                }
            }
        } catch (_: MqttException) {
            publishError = "MQTT 客户端未能提交广播"
            true
        }
        if (attempted) {
            work.record = record
            nextPublishAt = now + 1_000L / MAX_PUBLISHES_PER_SECOND
            forwarding.value = current.copy(attempts = current.attempts + 1, lastAttemptAt = record.time)
            publishError?.let { finish(work, record.copy(status = PublishStatus.FAILED, reason = it)) }
        } else {
            finish(work, record.copy(status = PublishStatus.SKIPPED, reason = "服务器连接不可用"))
        }
    }

    private fun finish(work: Work, record: PublishRecord) {
        if (pending !== work) return
        pending = null
        if (selection != work.selection) return
        val current = forwarding.value
        forwarding.value = current.copy(
            submitted = current.submitted + if (record.status == PublishStatus.SUBMITTED) 1 else 0,
            failed = current.failed + if (record.status == PublishStatus.FAILED) 1 else 0,
            unavailable = current.unavailable + if (record.status == PublishStatus.SKIPPED) 1 else 0,
            records = listOf(record) + current.records.take(MAX_RECORDS - 1),
        )
    }

    private companion object {
        const val MAX_PUBLISHES_PER_SECOND = 5
        const val MAX_RECORDS = 30
        const val MAX_PACKET_AGE_MS = 1_000L
    }
}
