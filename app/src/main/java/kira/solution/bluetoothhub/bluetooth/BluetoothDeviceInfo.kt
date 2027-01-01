
package kira.solution.bluetoothhub.bluetooth
data class BluetoothDeviceInfo(
    val name: String,
    val address: String,
    val bondState: Int,
    val isA2dpConnected: Boolean,
    val isHeadsetConnected: Boolean = false,
    val isAudioDevice: Boolean = false
) {
    val isConnected: Boolean
        get() = isA2dpConnected || isHeadsetConnected

    val bondStateLabel: String
        get() = when (bondState) {
            12 -> "BONDED"
            11 -> "BONDING"
            else -> "NONE"
        }

    val a2dpStateLabel: String
        get() = if (isA2dpConnected) "CONNECTED" else "DISCONNECTED"

    val headsetStateLabel: String
        get() = if (isHeadsetConnected) "CONNECTED" else "DISCONNECTED"
}

data class BluetoothStatusResult(
    val available: Boolean,
    val device: BluetoothDeviceInfo? = null,
    val error: String? = null,
    val selected: Boolean = false,
    val selectedDeviceName: String? = null,
    val selectedDeviceAddress: String? = null
)

data class BluetoothActionRequestResult(
    val accepted: Boolean,
    val message: String,
    val selectedDeviceName: String? = null,
    val selectedDeviceAddress: String? = null,
    val httpStatusCode: Int = 202
)

data class BluetoothDevicesResult(
    val available: Boolean,
    val devices: List<BluetoothDeviceInfo> = emptyList(),
    val error: String? = null
)
