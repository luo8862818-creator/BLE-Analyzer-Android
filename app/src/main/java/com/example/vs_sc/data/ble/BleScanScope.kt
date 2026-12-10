package com.example.vs_sc.data.ble

internal data class BleScanScope(
    val deviceNames: List<String>,
    val targetAddress: String?,
    val forwardingAddresses: List<String> = emptyList(),
) {
    val isEmpty get() = deviceNames.isEmpty() && targetAddress == null && forwardingAddresses.isEmpty()
    val addressFilters get() = (listOfNotNull(targetAddress) + forwardingAddresses).distinct()

    fun fields(): Map<String, Any?> = mapOf(
        "scanDeviceNames" to deviceNames,
        "scanTargetAddress" to targetAddress,
        "scanForwardingAddresses" to forwardingAddresses,
    )
}
