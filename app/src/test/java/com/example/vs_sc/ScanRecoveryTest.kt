package com.example.vs_sc

import com.example.vs_sc.domain.ScanRecovery
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanRecoveryTest {
    @Test
    fun retriesSilentDiscoveryAndThenWaitsForNewPacketsOrScheduledRenewal() {
        val recovery = ScanRecovery()
        recovery.started(1_000)
        assertFalse(recovery.shouldRestart(15_999, 0))
        assertTrue(recovery.shouldRestart(16_000, 0))
        recovery.started(16_000)
        assertFalse(recovery.shouldRestart(31_000, 0))
        assertTrue(recovery.shouldRestart(50_000, 35_000))
    }

    @Test
    fun renewsLongRunningRegistrationEvenIfPacketsStillArrive() {
        val recovery = ScanRecovery()
        recovery.started(1_000)
        assertFalse(recovery.shouldRestart(300_999, 300_999))
        assertTrue(recovery.shouldRestart(301_000, 301_000))
        recovery.started(301_000)
        assertFalse(recovery.shouldRestart(301_001, 301_001))
    }
}
