package com.example.vs_sc.data.history

import com.example.vs_sc.data.ble.hex
import com.example.vs_sc.data.ble.hexByte
import com.example.vs_sc.domain.CapturedPacket
import com.google.gson.Gson
import org.json.JSONArray
import org.json.JSONObject
import java.io.Writer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

enum class ExportFormat(val extension: String) { CSV("csv"), JSON("json") }

object PacketExport {
    fun write(writer: Writer, packets: List<CapturedPacket>, format: ExportFormat) {
        val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT)
        dateFormat.timeZone = TimeZone.getTimeZone("UTC")
        when (format) {
            ExportFormat.CSV -> {
                val includeSm02 = packets.any { it.deviceType == "SM02" }
                val gson = if (includeSm02) Gson() else null
                writer.write("time_utc,time_millis,address,device_type,rssi_dbm,raw_hex,protocol,status,errors,warnings,broadcast_format")
                if (includeSm02) writer.write(",data_type,payload_offset,fields_json")
                writer.write("\r\n")
                for (packet in packets) {
                    val ad = packet.advertisement
                    val result = packet.result
                    val cells = mutableListOf(
                        dateFormat.format(Date(ad.receivedAtMillis)), ad.receivedAtMillis.toString(), ad.address,
                        packet.deviceType, ad.rssi.toString(), ad.raw.hex(), result.protocol?.let { "0x${it.hexByte()}" }.orEmpty(),
                        result.status.name, result.errors.joinToString(" | "), result.warnings.joinToString(" | "),
                        result.format?.name.orEmpty(),
                    )
                    if (gson != null) {
                        cells += result.dataType?.let { "0x${it.hexByte()}" }.orEmpty()
                        cells += result.payload?.offset?.toString().orEmpty()
                        cells += gson.toJson(result.fields)
                    }
                    writer.write(cells.joinToString(",") { "\"${it.replace("\"", "\"\"")}\"" })
                    writer.write("\r\n")
                }
            }
            ExportFormat.JSON -> {
                writer.write("[\n")
                packets.forEachIndexed { index, packet ->
                    if (index > 0) writer.write(",\n")
                    writer.write(toJson(packet, dateFormat.format(Date(packet.advertisement.receivedAtMillis))).toString(2))
                }
                writer.write("\n]\n")
            }
        }
    }

    private fun toJson(packet: CapturedPacket, timestamp: String): JSONObject {
        val ad = packet.advertisement
        val result = packet.result
        return JSONObject()
            .put("timeUtc", timestamp)
            .put("timeMillis", ad.receivedAtMillis)
            .put("address", ad.address)
            .put("deviceType", packet.deviceType)
            .put("rssiDbm", ad.rssi)
            .put("rawHex", ad.raw.hex())
            .put("protocol", result.protocol ?: JSONObject.NULL)
            .put("broadcastFormat", result.format?.name ?: JSONObject.NULL)
            .put("payloadOffset", result.payload?.offset ?: JSONObject.NULL)
            .apply { if (packet.deviceType == "SM02") put("dataType", result.dataType ?: JSONObject.NULL) }
            .put("status", result.status.name)
            .put("errors", JSONArray(result.errors))
            .put("warnings", JSONArray(result.warnings))
            .put("customLength", result.length?.let {
                JSONObject().put("actual", it.actual).put("fieldTotal", it.fieldTotal).put("documented", it.documented)
            } ?: JSONObject.NULL)
            .put("paddingOffset", result.ad.paddingOffset ?: JSONObject.NULL)
            .put("adStructures", JSONArray(result.ad.structures.map {
                JSONObject().put("offset", it.offset).put("length", it.length).put("type", it.type)
                    .put("meaning", it.meaning).put("dataHex", it.data.hex())
            }))
            .put("manufacturers", JSONArray(result.manufacturers.map {
                JSONObject().put("adOffset", it.structure.offset).put("identifierHex", it.identifier.hex())
                    .put("isVs", it.isVs).put("protocol", it.protocol ?: JSONObject.NULL)
                    .put("customHex", if (it.isVs) it.custom.hex() else JSONObject.NULL)
            }))
            .put("fields", JSONArray(result.fields.map {
                JSONObject().put("name", it.name).put("offset", it.offset).put("size", it.size)
                    .put("rawHex", it.rawHex).put("binary", it.binary).put("rule", it.rule)
                    .put("intermediate", it.intermediate ?: JSONObject.NULL).put("formula", it.formula ?: JSONObject.NULL)
                    .put("value", it.value ?: JSONObject.NULL).put("status", it.status.name)
                    .apply { it.assessment?.let { assessment -> put("assessment", assessment) } }
            }))
    }
}
