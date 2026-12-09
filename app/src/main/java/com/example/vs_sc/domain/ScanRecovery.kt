package com.example.vs_sc.domain

internal class ScanRecovery {
    private var startedAt = 0L
    private var retriedSince: Long? = null

    fun started(now: Long) {
        startedAt = now
    }

    fun shouldRestart(now: Long, lastRelevantPacketOrSelection: Long): Boolean {
        // Android can downgrade a long-running unfiltered scan to opportunistic scanning.
        if (now - startedAt >= 5 * 60_000L) return true
        if (retriedSince == lastRelevantPacketOrSelection ||
            now - maxOf(lastRelevantPacketOrSelection, startedAt) < 15_000L
        ) return false
        // Retry promptly once per outage, including when nearby devices keep producing callbacks.
        retriedSince = lastRelevantPacketOrSelection
        return true
    }
}
