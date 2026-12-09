package com.example.vs_sc.data.ble

internal data class BleScanScope(val deviceNames: List<String>, val targetAddress: String?) {
    fun fields(): Map<String, Any?> = mapOf(
        "scanDeviceNames" to deviceNames,
        "scanTargetAddress" to targetAddress,
    )
}
