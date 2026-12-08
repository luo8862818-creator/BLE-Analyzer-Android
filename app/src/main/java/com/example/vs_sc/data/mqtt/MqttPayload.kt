package com.example.vs_sc.data.mqtt

import com.example.vs_sc.data.ble.hex
import com.example.vs_sc.data.ble.hexByte
import com.example.vs_sc.data.ble.unsigned
import com.example.vs_sc.data.protocol.BroadcastFormat
import com.example.vs_sc.domain.CapturedPacket
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal data class MqttPayload(val rawHex: String, val json: String) {
    companion object {
        fun from(packet: CapturedPacket): MqttPayload {
            val ad = packet.advertisement
            val result = packet.result
            val payload = result.payload?.takeIf { it.structure.data.size == it.structure.length - 1 }
            val vendor = when (payload?.format) {
                BroadcastFormat.MANUFACTURER, BroadcastFormat.WINDOWS -> "VS"
                else -> null
            }
            val timestamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.ROOT).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }.format(Date(ad.receivedAtMillis))
            val rawHex = ad.raw.hex()
            val data = JsonObject().apply {
                addProperty("source", "android_ble_app")
                addProperty("deviceType", packet.deviceType)
                addProperty("deviceName", result.ad.localName ?: packet.deviceType)
                addProperty("deviceAddress", ad.address)
                addProperty("rssi", ad.rssi)
                addProperty("timestamp", timestamp)
                addProperty("protocolVendor", vendor)
                addProperty("protocolVersion", payload?.protocol?.let { "0x${it.hexByte()}" })
                addProperty("rawHex", rawHex)
                add("rawBytes", JsonArray(ad.raw.size).apply { ad.raw.forEach { add(it.unsigned()) } })
            }
            return MqttPayload(rawHex, data.toString())
        }
    }
}
