package com.example.vs_sc

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.vs_sc.data.ble.androidFilters
import com.example.vs_sc.data.settings.DeviceFilters
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BleScanFilterTest {
    @Test
    fun nameAndAddressAreIndependentPlatformFilters() {
        val address = "48:52:FF:00:00:22"
        val filters = DeviceFilters().scanScope("SC02", address).androidFilters()
        assertEquals(listOf("SC02", "SM02", null), filters.map { it.deviceName })
        assertEquals(listOf(null, null, address), filters.map { it.deviceAddress })
    }
}
