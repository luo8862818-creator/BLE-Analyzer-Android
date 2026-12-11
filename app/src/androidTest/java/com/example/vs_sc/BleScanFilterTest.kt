package com.example.vs_sc

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.vs_sc.data.ble.BleScanScope
import com.example.vs_sc.data.ble.BleScanner
import com.example.vs_sc.data.ble.androidFilters
import com.example.vs_sc.data.settings.DeviceFilters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BleScanFilterTest {
    @Test
    fun nameAndAddressAreIndependentPlatformFilters() {
        val address = "48:52:FF:00:00:22"
        val filters = DeviceFilters().scanScope("SC02", address).androidFilters()
        assertEquals(listOf("SC02", "SM02", null, null), filters.map { it.deviceName })
        assertEquals(listOf(null, null, address, null), filters.map { it.deviceAddress })
        assertEquals("00004353-0000-1000-8000-00805f9b34fb", filters.last().serviceDataUuid.toString())
        assertEquals(1, DeviceFilters(showSc02 = false).scanScope(null, null).androidFilters().size)
    }

    @Test
    fun addressOnlyFiltersAndEmptyScopeAreHandledOnAndroid() {
        val addresses = listOf("48:52:FF:00:00:22", "C4:D1:04:00:00:7D")
        val scope = BleScanScope(emptyList(), addresses.first(), addresses.drop(1))
        assertFalse(scope.isEmpty)
        assertEquals(addresses, scope.androidFilters().map { it.deviceAddress })
        assertEquals(listOf(null, null), scope.androidFilters().map { it.deviceName })
        val scanner = BleScanner(InstrumentationRegistry.getInstrumentation().targetContext)
        assertEquals("请选择扫描类型或要监控的设备",
            scanner.start(BleScanScope(emptyList(), null), {}, { _, _ -> }))
        assertFalse(scanner.isScanning)
    }
}
