package com.example.vs_sc.domain

import com.example.vs_sc.data.ble.BleScanScope

internal data class ScanEvent(
    val event: String,
    val elapsedMillis: Long,
    val wallMillis: Long,
    val segment: Long,
    val reason: String?,
    val callbackGapMillis: Long?,
    val scope: BleScanScope? = null,
) {
    fun fields(): Map<String, Any?> = mapOf(
        "event" to event, "elapsedMillis" to elapsedMillis, "wallMillis" to wallMillis,
        "segment" to segment, "reason" to reason, "callbackGapMillis" to callbackGapMillis,
    ) + scope?.fields().orEmpty()
}

internal data class ScanDiagnosticsSnapshot(
    val foreground: Boolean,
    val running: Boolean,
    val runningMillis: Long,
    val segments: Long,
    val restarts: Long,
    val failures: Long,
    val lastRestartReason: String?,
    val lastStopped: ScanEvent?,
    val lastRestored: ScanEvent?,
    val lastGapMillis: Long?,
    val events: List<ScanEvent>,
)

// Updated on the same main thread that manages scanner lifecycle and receives callbacks.
internal class ScanDiagnostics(
    private val wallMillis: () -> Long,
    private val record: (ScanEvent) -> Unit,
) {
    var foreground = false
    private var runStarted: Long? = null
    private var runMillis = 0L
    private var segment = 0L
    private var restartCount = 0L
    private var failures = 0L
    private var restartReason: String? = null
    private var awaitingRecovery = false
    private var lastCallback: Long? = null
    val lastPacketElapsedMillis: Long? get() = lastCallback
    private var waitingFirstCallback = false
    private var lastGap: Long? = null
    private var lastStop: ScanEvent? = null
    private var lastRestore: ScanEvent? = null
    private val events = ArrayDeque<ScanEvent>()

    fun started(now: Long, scope: BleScanScope? = null) {
        runStarted = now
        segment++
        waitingFirstCallback = true
        add("START", now, if (awaitingRecovery) restartReason else null, scope = scope)
    }

    fun stopped(now: Long, reason: String) {
        val started = runStarted ?: return
        runMillis += now - started
        runStarted = null
        lastStop = add("STOP", now, reason)
    }

    fun restart(now: Long, reason: String) {
        awaitingRecovery = true
        restartCount++
        restartReason = reason
        add("RESTART", now, reason)
    }

    fun failed(now: Long, reason: String) {
        failures++
        stopped(now, reason)
        add("FAILED", now, reason)
    }

    fun packet(now: Long) {
        if (waitingFirstCallback && runStarted != null) {
            waitingFirstCallback = false
            lastGap = lastCallback?.let { (now - it).coerceAtLeast(0) }
            val event = add("FIRST_CALLBACK", now, if (awaitingRecovery) restartReason else null, lastGap)
            if (awaitingRecovery) lastRestore = event
            awaitingRecovery = false
        }
        lastCallback = now
    }

    fun snapshot(now: Long) = ScanDiagnosticsSnapshot(
        foreground, runStarted != null, runMillis + (runStarted?.let { now - it } ?: 0L),
        segment, restartCount, failures, restartReason, lastStop, lastRestore, lastGap, events.toList(),
    )

    private fun add(event: String, elapsed: Long, reason: String?, gap: Long? = null, scope: BleScanScope? = null): ScanEvent {
        val entry = ScanEvent(event, elapsed, wallMillis(), segment, reason, gap, scope)
        if (events.size == 256) events.removeFirst()
        events.addLast(entry)
        record(entry)
        return entry
    }
}
