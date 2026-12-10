package com.example.vs_sc.data.mqtt

import com.example.vs_sc.data.ble.Advertisement
import com.example.vs_sc.data.ble.compactHex
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.util.Locale

internal const val MQTT_USB_MAC = "4851FFFFFF01"

internal object MqttPayload {
    data class Broadcast(val ad: Advertisement, val raw: ByteArray, val length: Int, val nameHex: String)

    fun encode(ad: Advertisement, length: Int, deviceNameHex: String): String =
        encode(listOf(Broadcast(ad, ad.raw, length, deviceNameHex)))

    fun encode(broadcasts: List<Broadcast>): String {
        val devices = JsonArray(broadcasts.size)
        for ((ad, raw, length, nameHex) in broadcasts) {
            devices.add(JsonObject().apply {
                addProperty("mac", ad.address.lowercase(Locale.ROOT))
                addProperty("rssi", ad.rssi.toString())
                addProperty("adv", raw.compactHex(length))
                addProperty("blename", nameHex)
            })
        }
        return JsonObject().apply {
            addProperty("usbmac", MQTT_USB_MAC)
            add("device", devices)
        }.toString()
    }

    fun deviceNameHex(address: String): String =
        "BLE-${address.replace(":", "").uppercase(Locale.ROOT)}".toByteArray(Charsets.UTF_8).compactHex()
}
