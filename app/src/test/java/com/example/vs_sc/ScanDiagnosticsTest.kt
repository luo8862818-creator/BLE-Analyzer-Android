package com.example.vs_sc

import com.example.vs_sc.domain.ScanDiagnostics
import com.example.vs_sc.domain.ScanEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class ScanDiagnosticsTest {
    @Test
    fun recoveryRecordsBothSegmentsAndFirstCallbackAndExcludesBackgroundTime() {
        val events = mutableListOf<ScanEvent>()
        val diagnostics = ScanDiagnostics({ 500_000L }, events::add)
        diagnostics.foreground = true
        diagnostics.started(100)
        diagnostics.packet(110)
        diagnostics.packet(200)
        diagnostics.restart(220, "周期性重建")
        diagnostics.stopped(220, "周期性重建")
        diagnostics.started(225)
        assertNull(diagnostics.snapshot(225).lastRestored)
        diagnostics.packet(240)
        diagnostics.foreground = false
        diagnostics.stopped(250, "后台停止扫描")
        val snapshot = diagnostics.snapshot(1_000)
        assertEquals(145L, snapshot.runningMillis)
        assertEquals(2L, snapshot.segments)
        assertEquals(1L, snapshot.restarts)
        assertEquals(40L, snapshot.lastGapMillis)
        assertEquals(240L, snapshot.lastRestored?.elapsedMillis)
        assertEquals("后台停止扫描", snapshot.lastStopped?.reason)
        assertEquals(listOf("START", "FIRST_CALLBACK", "RESTART", "STOP", "START", "FIRST_CALLBACK", "STOP"),
            events.map { it.event })
        assertFalse(snapshot.running)
        assertFalse(snapshot.foreground)
    }
}
