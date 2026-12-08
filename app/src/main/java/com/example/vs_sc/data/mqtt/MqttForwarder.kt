package com.example.vs_sc.data.mqtt

import com.example.vs_sc.data.ble.Advertisement
import com.example.vs_sc.data.ble.advertisementLength
import com.example.vs_sc.data.ble.hex
import kotlinx.coroutines.CoroutineScope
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
    SUBMITTED("客户端已提交"), FAILED("失败"),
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

internal data class MqttForwarding(
    val address: String? = null,
    val enabled: Boolean = false,
    val attempts: Long = 0,
    val submitted: Long = 0,
    val failed: Long = 0,
    val busy: Long = 0,
    val unavailable: Long = 0,
    val invalid: Long = 0,
    val lastAttemptAt: Long? = null,
    val records: List<PublishRecord> = emptyList(),
) {
    val skipped get() = busy + unavailable + invalid
}

// Scan callbacks hand off to Paho before protocol decoding. The lock orders the handoff
// against selection changes on the analyzer worker.
internal class MqttForwarder(
    private val scope: CoroutineScope,
    private val mqtt: MqttClientManager,
    savedTopic: String? = null,
    private val elapsedMillis: () -> Long,
) {
    private class Work(val record: PublishRecord, val connection: MqttConnection, val selection: Long)

    private val lock = Any()
    private val forwarding = MutableStateFlow(MqttForwarding())
    val state = forwarding.asStateFlow()
    private val publishTopic = MutableStateFlow(savedTopic?.takeIf { topicError(it) == null } ?: DEFAULT_MQTT_TOPIC)
    val topic = publishTopic.asStateFlow()
    private var enabledSince: Long? = null
    private var selection = 0L
    private var deviceNameHex = ""
    private val pending = mutableSetOf<Work>()

    init {
        scope.launch {
            mqtt.state.collect {
                synchronized(lock) {
                    val connection = mqtt.state.value
                    pending.filter { it.connection !== connection }.forEach {
                        finish(it, PublishStatus.FAILED, "连接已断开，未确认客户端提交")
                    }
                }
            }
        }
    }

    fun select(address: String?) = synchronized(lock) {
        enabledSince = null
        selection++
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
        if (forwarding.value.enabled) forwarding.value = forwarding.value.copy(enabled = false)
    }

    fun offer(ad: Advertisement): Unit = synchronized(lock) {
        val current = forwarding.value
        val startedAt = enabledSince ?: return
        if (ad.address != current.address || ad.receivedAtElapsedMillis < startedAt) return
        val connection = mqtt.state.value
        if (!connection.connected) {
            forwarding.value = current.copy(unavailable = current.unavailable + 1)
            return
        }
        val length = ad.raw.advertisementLength()
        if (length == 0) {
            forwarding.value = current.copy(invalid = current.invalid + 1)
            return
        }
        if (pending.size >= MAX_PENDING_PUBLISHES) {
            forwarding.value = current.copy(busy = current.busy + 1)
            return
        }
        val json = MqttPayload.encode(ad, length, deviceNameHex)
        val record = PublishRecord(
            System.currentTimeMillis(), ad.address, ad.rssi, publishTopic.value, ad.raw, json, PublishStatus.SUBMITTED,
        )
        val work = Work(record, connection, selection)
        pending.add(work)
        val submitted = try {
            mqtt.publish(record.topic, json.toByteArray(Charsets.UTF_8)) { error ->
                synchronized(lock) { finish(work, if (error == null) PublishStatus.SUBMITTED else PublishStatus.FAILED, error) }
            }
        } catch (_: MqttException) {
            false
        }
        val updated = forwarding.value
        forwarding.value = updated.copy(attempts = updated.attempts + 1, lastAttemptAt = record.time)
        if (!submitted) finish(work, PublishStatus.FAILED, "MQTT 客户端未能提交广播")
    }

    private fun finish(work: Work, status: PublishStatus, reason: String?) {
        if (!pending.remove(work) || selection != work.selection) return
        val current = forwarding.value
        forwarding.value = current.copy(
            submitted = current.submitted + if (status == PublishStatus.SUBMITTED) 1 else 0,
            failed = current.failed + if (status == PublishStatus.FAILED) 1 else 0,
            records = listOf(work.record.copy(status = status, reason = reason)) + current.records.take(MAX_RECORDS - 1),
        )
    }

    private companion object {
        const val MAX_PENDING_PUBLISHES = 64
        const val MAX_RECORDS = 30
    }
}
