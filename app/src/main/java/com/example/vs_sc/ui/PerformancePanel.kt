package com.example.vs_sc.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.vs_sc.data.history.RecordingStatus
import com.example.vs_sc.data.history.SavedRecording
import com.example.vs_sc.domain.Distribution
import com.example.vs_sc.domain.LatencyWindow
import java.util.Locale

@Composable
internal fun PerformancePanel(
    model: AnalyzerViewModel,
    exportRecording: (String) -> Unit,
    exportDiagnostics: (String) -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    DisposableEffect(model, expanded) {
        model.showDiagnostics(expanded)
        onDispose { if (expanded) model.showDiagnostics(false) }
    }
    Panel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("实时性能诊断", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起" else "展开") }
        }
        if (expanded) {
            val diagnostics by model.diagnostics.collectAsStateWithLifecycle()
            val recording by model.recordingStatus.collectAsStateWithLifecycle()
            val saved by model.savedRecordings.collectAsStateWithLifecycle()
            var showFiles by rememberSaveable { mutableStateOf(false) }
            var deleting by rememberSaveable { mutableStateOf(false) }
            var deletion by remember { mutableStateOf<SavedRecording?>(null) }
            DiagnosisTitle("原始广播录制")
            RecordingDetails(recording, diagnostics?.elapsedMillis)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = if (recording.accepting) model::stopRecording else model::startRecording,
                    enabled = !recording.finishing,
                ) { Text(if (recording.accepting) "停止录制" else "开始录制") }
                OutlinedButton(enabled = saved.isNotEmpty(), onClick = { deleting = false; showFiles = true }) { Text("导出录制") }
                TextButton(enabled = saved.isNotEmpty(), onClick = { deleting = true; showFiles = true }) { Text("清理") }
                DropdownMenu(expanded = showFiles, onDismissRequest = { showFiles = false }) {
                    saved.forEach { file ->
                        val time = file.id.substringBefore('-').toLongOrNull()
                        val label = time?.let { displayTime(it, true) } ?: file.id
                        DropdownMenuItem(
                            text = { Text(label + if (file.recovered) " · 已恢复的片段" else "") },
                            onClick = {
                                showFiles = false
                                if (deleting) deletion = file else exportRecording(model.prepareRecordingExport(file))
                            },
                        )
                    }
                }
            }
            deletion?.let { file ->
                AlertDialog(
                    onDismissRequest = { deletion = null },
                    title = { Text("删除选中的本地录制？") },
                    text = { Text("录制文件将从应用存储中移除。") },
                    dismissButton = { TextButton(onClick = { deletion = null }) { Text("取消") } },
                    confirmButton = {
                        TextButton(onClick = { deletion = null; model.deleteRecording(file) }) { Text("删除") }
                    },
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(enabled = !recording.accepting && !recording.finishing, onClick = model::resetMetrics) {
                    Text("重置 BLE 统计")
                }
                TextButton(enabled = diagnostics != null, onClick = {
                    model.prepareDiagnosticsExport()?.let(exportDiagnostics)
                }) { Text("导出诊断") }
            }
            diagnostics?.let { DiagnosticsDetails(it) }
        }
    }
}

@Composable
private fun RecordingDetails(recording: RecordingStatus, now: Long?) {
    val state = when {
        recording.id == null -> "未开始"
        recording.error != null -> "失败"
        recording.overflow > 0 || recording.traceDrops > 0 -> "不完整"
        recording.finishing -> "正在保存"
        recording.accepting -> "正在录制"
        recording.complete -> "已保存"
        else -> "不完整"
    }
    val elapsed = (recording.endedElapsedMillis ?: now)?.let {
        ((it - recording.startedElapsedMillis).coerceAtLeast(0)) / 1_000
    }
    if (recording.id != null) {
        DiagnosisLine("$state ${elapsed?.let { "· ${it} 秒" }.orEmpty()} · ${recording.bytes} 字节")
        DiagnosisLine("收到 ${recording.offered} · 已写入 ${recording.written} · 写入失败 ${recording.writeFailures}")
        DiagnosisLine("队列 ${recording.pending} · 峰值 ${recording.peak} · RAW 溢出 ${recording.overflow} · 跟踪溢出 ${recording.traceDrops}")
        recording.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    } else DiagnosisLine(state)
}

@Composable
private fun DiagnosticsDetails(data: AnalyzerDiagnostics) {
    val rx = data.reception
    val parsing = data.parsing
    DiagnosisTitle("BLE 接收")
    DiagnosisLine("累计 ${rx.received} · 近 1 秒 ${rx.receivedLastSecond} · RSSI ${rx.rssi?.let { "$it dBm" } ?: "—"}")
    DiagnosisLine("接收速率（包/秒） · 10 秒 ${number(rx.rate10)} · 60 秒 ${number(rx.rate60)}")
    DiagnosisLine("最近接收 ${rx.lastWallMillis?.let { displayTime(it, true) } ?: "—"}")
    rx.intervals?.let {
        DiagnosisLine("近 60 秒同设备广播间隔（ms） · 最小 ${number(it.minMs)} · 平均 ${number(it.averageMs)} · 最大 ${number(it.maxMs)}")
    }
    DiagnosisTitle("协议解析")
    DiagnosisLine("入队 ${parsing.enqueued} · 已处理 ${rx.processed} · 排队 ${parsing.pending}/${parsing.capacity} · 峰值 ${parsing.peak}")
    DiagnosisLine("解析速率 · 近 1 秒 ${rx.processedLastSecond} 包")
    if (parsing.carriedIn > 0) DiagnosisLine("重置时已有 ${parsing.carriedIn} 条排队")
    DiagnosisLine("成功 ${rx.statuses["SUCCESS"] ?: 0} · 失败 ${(rx.statuses["ERROR"] ?: 0) + (rx.statuses["PARTIAL"] ?: 0)} · 不支持 ${rx.statuses["UNSUPPORTED"] ?: 0}")
    DiagnosisLine("迟到 ${rx.late} · 乱序 ${rx.outOfOrder} · 时间戳异常 ${rx.invalidTimestamp}")
    DiagnosisLine("溢出 ${parsing.overflow} · 队列已关闭 ${parsing.closed} · 解析异常 ${rx.statuses["EXCEPTION"] ?: 0} · 解析 ≥1 秒 ${rx.slowProcessing}")
    DiagnosisTitle("延迟（毫秒）")
    DiagnosisLine("平均 / P50 / P95 / P99 / 最大")
    Latencies("最近 10 秒", rx.last10)
    Latencies("最近 60 秒", rx.last60)
    Latencies("本次统计会话", rx.session)
    val mqtt = data.mqtt
    DiagnosisTitle("MQTT 转发")
    DiagnosisLine("${data.mqttConnection} · 待处理 ${mqtt.pending} · 峰值 ${mqtt.peak}")
    DiagnosisLine("尝试 ${mqtt.attempts} · 提交 ${mqtt.submitted} · 客户端完成 ${mqtt.completed} · 失败 ${mqtt.failed}")
    DiagnosisLine("单设备 ${mqtt.single} 条消息 · 双设备合并 ${mqtt.merged} 条消息")
    DiagnosisLine("广播提交 ${mqtt.submittedBroadcasts} · 完成 ${mqtt.completedBroadcasts} · 失败 ${mqtt.failedBroadcasts}")
    DiagnosisLine("已提交待回调 ${mqtt.inFlightMessages} 条消息 / ${mqtt.inFlightBroadcasts} 个广播")
    DiagnosisLine("队列溢出 ${mqtt.busy} · 断线 ${mqtt.unavailable} · 空广播 ${mqtt.invalid} · 已取消 ${mqtt.cancelled} · 编码失败 ${mqtt.encodingFailures}")
    DiagnosisLine("QoS 0 完成为客户端回调，Broker 不回执")
    for ((phase, latency) in data.mqttLatencies) Latency(phase.label, latency)
    val scan = data.scan
    DiagnosisTitle("扫描与恢复")
    val state = when {
        scan.running -> "前台扫描中"
        !scan.foreground && scan.lastStopped?.reason == "后台停止扫描" -> "后台停止扫描"
        else -> "扫描已停止"
    }
    DiagnosisLine("$state · 累计 ${scan.runningMillis / 1_000} 秒 · 扫描段 ${scan.segments} · 重建 ${scan.restarts} · 失败 ${scan.failures}")
    DiagnosisLine(if (scan.running && scan.segments == 1L) "当前连续扫描" else "当前状态含扫描分段或中断")
    scan.lastRestartReason?.let { DiagnosisLine("最近重建 · $it") }
    scan.lastStopped?.let { DiagnosisLine("最近中断 · ${displayTime(it.wallMillis, true)} · ${it.reason.orEmpty()}") }
    scan.lastRestored?.let { DiagnosisLine("最近恢复收到广播 · ${displayTime(it.wallMillis, true)}") }
    scan.lastGapMillis?.let { DiagnosisLine("跨扫描段两次回调间隔 · ${it} ms") }
}

@Composable
private fun Latencies(label: String, window: LatencyWindow) {
    DiagnosisLine(label)
    Latency("Android 投递", window.callback)
    Latency("BLE 回调 → 解析开始", window.queue)
    Latency("协议处理", window.parse)
    Latency("扫描结果 → 解析完成", window.total)
    Latency("BLE 回调 → 解析完成", window.callbackToParse)
    Latency("BLE 回调 → UI 状态", window.ui)
    Latency("BLE 回调 → 实时卡片绘制", window.draw)
}

@Composable
private fun Latency(label: String, stats: Distribution?) {
    val values = stats?.let {
        "${number(it.averageMs)} / ${number(it.p50Ms)} / ${number(it.p95Ms)} / ${number(it.p99Ms)} / ${number(it.maxMs)} · 样本 ${it.percentileSamples}"
    } ?: "—"
    DiagnosisLine("$label · $values")
}

@Composable
private fun DiagnosisTitle(text: String) = Text(text, style = MaterialTheme.typography.titleSmall)

@Composable
private fun DiagnosisLine(text: String) = Text(text, style = MaterialTheme.typography.bodySmall)

private fun number(value: Double) = String.format(Locale.ROOT, "%.2f", value)
