package com.example.vs_sc.data.mqtt

import com.example.vs_sc.data.ble.Advertisement
import com.example.vs_sc.data.ble.compactHex
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.util.Locale

internal const val MQTT_USB_MAC = "4851FFFFFF01"

internal object MqttPayload {
    fun encode(ad: Advertisement, length: Int, deviceNameHex: String): String {
        val device = JsonObject().apply {
            addProperty("mac", ad.address.lowercase(Locale.ROOT))
            addProperty("rssi", ad.rssi.toString())
            addProperty("adv", ad.raw.compactHex(length))
            addProperty("blename", deviceNameHex)
        }
        return JsonObject().apply {
            addProperty("usbmac", MQTT_USB_MAC)
            add("device", JsonArray(1).apply { add(device) })
        }.toString()
    }

    fun deviceNameHex(address: String): String =
        "BLE-${address.replace(":", "").uppercase(Locale.ROOT)}".toByteArray(Charsets.UTF_8).compactHex()
}
