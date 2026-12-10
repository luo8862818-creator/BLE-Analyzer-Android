package com.example.vs_sc.ui

import com.example.vs_sc.data.history.RecordingStatus
import com.example.vs_sc.data.mqtt.MqttLatency
import com.example.vs_sc.data.mqtt.MqttPublishStats
import com.example.vs_sc.domain.Distribution
import com.example.vs_sc.domain.PacketMetricsSnapshot
import com.example.vs_sc.domain.ParseQueueStats
import com.example.vs_sc.domain.ScanDiagnosticsSnapshot

internal data class AnalyzerDiagnostics(
    val capturedAtMillis: Long,
    val elapsedMillis: Long,
    val reception: PacketMetricsSnapshot,
    val parsing: ParseQueueStats,
    val recording: RecordingStatus,
    val mqttConnection: String,
    val mqtt: MqttPublishStats,
    val scan: ScanDiagnosticsSnapshot,
    val mqttLatencies: Map<MqttLatency, Distribution?>,
)
