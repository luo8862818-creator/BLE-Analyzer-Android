package com.example.vs_sc.data.mqtt

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.eclipse.paho.client.mqttv3.IMqttActionListener
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.IMqttToken
import org.eclipse.paho.client.mqttv3.MqttAsyncClient
import org.eclipse.paho.client.mqttv3.MqttCallback
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttException
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import java.net.ConnectException
import java.net.InetAddress
import java.net.NoRouteToHostException
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.UUID
import javax.net.SocketFactory

internal enum class MqttStatus(val label: String) {
    UNCONFIGURED("未配置"), IDLE("未连接"), CONNECTING("正在连接"), CONNECTED("已连接"),
    FAILED("连接失败"), RECONNECTING("连接断开，正在重连"), DISCONNECTED("用户主动断开"),
}

internal data class MqttConnection(
    val broker: MqttBroker?,
    val status: MqttStatus = if (broker == null) MqttStatus.UNCONFIGURED else MqttStatus.IDLE,
    val error: String? = null,
    val connectedAt: Long? = null,
    val disconnectedAt: Long? = null,
    val connectedAtElapsedNanos: Long? = null,
) {
    val connected get() = status == MqttStatus.CONNECTED
    val active get() = connected || status == MqttStatus.CONNECTING || status == MqttStatus.RECONNECTING
}

// State changes and public calls run on the owner's dispatcher (Main in the app).
// Paho handles socket I/O on its own threads. Connection callbacks return to the owner.
internal class MqttClientManager(
    private val scope: CoroutineScope,
    savedBroker: MqttBroker?,
    private val elapsedNanos: (() -> Long)? = null,
) {
    private val connection = MutableStateFlow(MqttConnection(savedBroker))
    val state = connection.asStateFlow()

    @Volatile private var client: MqttAsyncClient? = null
    private var options: MqttConnectOptions? = null
    private var retry: Job? = null
    private var deadline: Job? = null
    private var retryDelay = FIRST_RETRY_MS

    fun restoreBroker(broker: MqttBroker?) {
        if (state.value == MqttConnection(null)) connection.value = MqttConnection(broker)
    }

    fun connect(broker: MqttBroker, username: String, password: String) {
        val previous = state.value
        if (previous.active) return
        val configured = if (previous.broker == broker) previous else MqttConnection(broker)
        connection.value = configured.copy(status = MqttStatus.CONNECTING, error = null)
        options = MqttConnectOptions().apply {
            mqttVersion = MqttConnectOptions.MQTT_VERSION_3_1_1
            keepAliveInterval = 30
            connectionTimeout = CONNECT_TIMEOUT_SECONDS
            isCleanSession = true
            socketFactory = LowLatencySocketFactory
            if (username.isNotEmpty()) userName = username
            if (password.isNotEmpty()) setPassword(password.toCharArray())
        }
        retryDelay = FIRST_RETRY_MS
        attempt(broker, reconnecting = false)
    }

    fun permissionDenied(broker: MqttBroker) {
        val previous = state.value
        val configured = if (previous.broker == broker) previous else MqttConnection(broker)
        connection.value = configured.copy(
            status = MqttStatus.FAILED, error = "未授予本地网络权限，请授权后重试",
        )
    }

    fun disconnect() {
        release(sendDisconnect = true)
        connection.value = state.value.copy(
            status = MqttStatus.DISCONNECTED, error = null, disconnectedAt = System.currentTimeMillis(),
        )
    }

    fun close() = release(sendDisconnect = true)

    fun recoverStalledPublish(expected: MqttConnection) {
        scope.launch {
            val broker = expected.broker ?: return@launch
            if (state.value !== expected || options == null) return@launch
            releaseClient()
            connection.value = state.value.copy(disconnectedAt = System.currentTimeMillis())
            scheduleRetry(broker, SocketTimeoutException())
        }
    }

    fun publish(topic: String, payload: ByteArray, expected: MqttConnection, completed: (String?) -> Unit): Boolean {
        val current = client ?: return false
        if (state.value !== expected || !expected.connected || !current.isConnected) return false
        current.publish(topic, payload, 0, false, null, object : IMqttActionListener {
            override fun onSuccess(token: IMqttToken?) {
                completed(null)
            }

            override fun onFailure(token: IMqttToken?, error: Throwable?) {
                completed(error.toMqttError().message)
            }
        })
        return true
    }

    private fun release(sendDisconnect: Boolean) {
        retry?.cancel()
        deadline?.cancel()
        options = null
        releaseClient(sendDisconnect)
    }

    private fun releaseClient(sendDisconnect: Boolean = false) {
        val old = client ?: return
        client = null
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { old.disconnectForcibly(0, 250, sendDisconnect) }
            runCatching { old.close(true) }
        }
    }

    private fun attempt(broker: MqttBroker, reconnecting: Boolean) {
        val config = options ?: return
        try {
            val id = UUID.randomUUID().toString().replace("-", "").take(11)
            val current = MqttAsyncClient(broker.clientUri, "ble-android-$id", MemoryPersistence())
            client = current
            current.setCallback(object : MqttCallback {
                override fun messageArrived(topic: String?, message: MqttMessage?) = Unit
                override fun deliveryComplete(token: IMqttDeliveryToken?) = Unit
                override fun connectionLost(cause: Throwable?) {
                    scope.launch {
                        if (client === current) {
                            deadline?.cancel()
                            releaseClient()
                            connection.value = state.value.copy(disconnectedAt = System.currentTimeMillis())
                            scheduleRetry(broker, cause)
                        }
                    }
                }
            })
            current.connect(config, null, object : IMqttActionListener {
                override fun onSuccess(token: IMqttToken?) {
                    scope.launch {
                        if (client === current && current.isConnected) {
                            deadline?.cancel()
                            retryDelay = FIRST_RETRY_MS
                            connection.value = state.value.copy(
                                status = MqttStatus.CONNECTED, error = null, connectedAt = System.currentTimeMillis(),
                                connectedAtElapsedNanos = elapsedNanos?.invoke(),
                            )
                        }
                    }
                }

                override fun onFailure(token: IMqttToken?, error: Throwable?) {
                    scope.launch { if (client === current) failed(broker, reconnecting, error) }
                }
            })
            deadline = scope.launch {
                delay(CONNECT_TIMEOUT_SECONDS * 1000L)
                if (client === current && !state.value.connected) failed(broker, reconnecting, SocketTimeoutException())
            }
        } catch (error: Exception) {
            failed(broker, reconnecting, error)
        }
    }

    private fun failed(broker: MqttBroker, reconnecting: Boolean, error: Throwable?) {
        deadline?.cancel()
        releaseClient()
        val reason = error.toMqttError()
        if (reconnecting && reason.retryable) {
            scheduleRetry(broker, error)
        } else {
            options = null
            connection.value = state.value.copy(status = MqttStatus.FAILED, error = reason.message)
        }
    }

    private fun scheduleRetry(broker: MqttBroker, error: Throwable?) {
        connection.value = state.value.copy(status = MqttStatus.RECONNECTING, error = error.toMqttError().message)
        retry = scope.launch {
            delay(retryDelay)
            retryDelay = (retryDelay * 2).coerceAtMost(MAX_RETRY_MS)
            attempt(broker, reconnecting = true)
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_SECONDS = 10
        const val FIRST_RETRY_MS = 1_000L
        const val MAX_RETRY_MS = 60_000L
    }
}

private object LowLatencySocketFactory : SocketFactory() {
    private val delegate = getDefault()

    override fun createSocket(): Socket = delegate.createSocket().apply { tcpNoDelay = true }

    override fun createSocket(host: String, port: Int): Socket =
        delegate.createSocket(host, port).apply { tcpNoDelay = true }

    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket =
        delegate.createSocket(host, port, local, localPort).apply { tcpNoDelay = true }

    override fun createSocket(host: InetAddress, port: Int): Socket =
        delegate.createSocket(host, port).apply { tcpNoDelay = true }

    override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket =
        delegate.createSocket(host, port, local, localPort).apply { tcpNoDelay = true }
}

private enum class MqttError(val message: String, val retryable: Boolean = true) {
    DNS("无法解析服务器地址"), TIMEOUT("服务器响应超时"), REFUSED("服务器拒绝连接"),
    AUTH("认证失败，请检查用户名、密码或服务器权限", false),
    UNAVAILABLE("网络不可用或服务器不可达"), LOST("与服务器的连接已断开"),
    PROTOCOL("服务器拒绝 MQTT 3.1.1 连接", false), OTHER("MQTT 客户端连接异常"),
}

private fun Throwable?.toMqttError(): MqttError {
    for (cause in generateSequence(this) { it.cause?.takeUnless { next -> next === it } }.take(8)) {
        when (cause) {
            is UnknownHostException -> return MqttError.DNS
            is SocketTimeoutException -> return MqttError.TIMEOUT
            is ConnectException -> return MqttError.REFUSED
            is NoRouteToHostException -> return MqttError.UNAVAILABLE
            is MqttException -> when (cause.reasonCode) {
                MqttException.REASON_CODE_FAILED_AUTHENTICATION.toInt(),
                MqttException.REASON_CODE_NOT_AUTHORIZED.toInt() -> return MqttError.AUTH
                MqttException.REASON_CODE_INVALID_PROTOCOL_VERSION.toInt() -> return MqttError.PROTOCOL
                MqttException.REASON_CODE_CLIENT_TIMEOUT.toInt(),
                MqttException.REASON_CODE_WRITE_TIMEOUT.toInt() -> return MqttError.TIMEOUT
                MqttException.REASON_CODE_CONNECTION_LOST.toInt() -> if (cause.cause == null) return MqttError.LOST
                MqttException.REASON_CODE_BROKER_UNAVAILABLE.toInt() -> return MqttError.UNAVAILABLE
            }
            is java.io.EOFException -> return MqttError.LOST
            is java.net.SocketException -> return MqttError.UNAVAILABLE
        }
    }
    return if (this == null) MqttError.LOST else MqttError.OTHER
}
