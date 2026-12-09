package com.example.vs_sc.domain

internal class ScanRecovery {
    private var startedAt = 0L
    private var retriedSince: Long? = null

    fun started(now: Long) {
        startedAt = now
    }

    fun shouldRestart(now: Long, lastRelevantPacketOrSelection: Long): Boolean =
        restartReason(now, lastRelevantPacketOrSelection) != null

    fun restartReason(now: Long, lastRelevantPacketOrSelection: Long): String? {
        // Android can downgrade a long-running unfiltered scan to opportunistic scanning.
        if (now - startedAt >= 5 * 60_000L) return "周期性重建"
        if (retriedSince == lastRelevantPacketOrSelection ||
            now - maxOf(lastRelevantPacketOrSelection, startedAt) < 15_000L
        ) return null
        // Retry promptly once per outage, including when nearby devices keep producing callbacks.
        retriedSince = lastRelevantPacketOrSelection
        return "相关设备广播超时"
    }
}
