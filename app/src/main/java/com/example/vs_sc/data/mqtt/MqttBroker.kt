package com.example.vs_sc.data.mqtt

import java.net.URI

internal data class MqttBroker(val host: String, val port: Int) {
    val address get() = "mqtt://$host:$port"
    val clientUri get() = "tcp://$host:$port"

    companion object {
        fun parse(input: String): MqttBroker? {
            val address = input.trim()
            val uri = runCatching {
                URI(if ("://" in address) address else "mqtt://$address").parseServerAuthority()
            }.getOrNull() ?: return null
            val host = uri.host ?: return null
            if (!uri.scheme.equals("mqtt", ignoreCase = true) || uri.rawUserInfo != null ||
                !uri.rawPath.isNullOrEmpty() || uri.rawQuery != null || uri.rawFragment != null ||
                uri.rawAuthority.endsWith(':')
            ) return null
            val port = if (uri.port == -1) 1883 else uri.port
            return if (port in 1..65535) MqttBroker(host, port) else null
        }
    }
}
