package com.example.vs_sc

import com.example.vs_sc.data.settings.DeviceFilters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BleScanScopeTest {
    private val address = "48:52:FF:00:00:22"

    @Test
    fun deviceTypeSelectionControlsScanScope() {
        val both = DeviceFilters()
        val scOnly = both.copy(showSm02 = false)
        val smOnly = both.copy(showSc02 = false)
        val neither = both.copy(showSc02 = false, showSm02 = false)

        assertEquals(listOf("SC02", "SM02"), both.scanScope(null, null).deviceNames)
        assertEquals(listOf("SC02"), scOnly.scanScope(null, null).deviceNames)
        assertEquals(listOf("SM02"), smOnly.scanScope(null, null).deviceNames)
        assertEquals(emptyList<String>(), neither.scanScope(null, null).deviceNames)
        assertEquals(both.scanScope(null, null), both.copy(parseableOnly = true).scanScope(null, null))
    }

    @Test
    fun addressFallbackAppliesOnlyToSelectedDeviceOfAnEnabledType() {
        val filters = DeviceFilters(showSm02 = false)
        assertEquals(address, filters.scanScope("SC02", address).targetAddress)
        assertNull(filters.scanScope("SM02", address).targetAddress)
        assertNull(filters.copy(showSc02 = false).scanScope("SC02", address).targetAddress)
    }
}
