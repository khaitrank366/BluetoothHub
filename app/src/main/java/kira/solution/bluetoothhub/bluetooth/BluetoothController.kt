package kira.solution.bluetoothhub.bluetooth

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

class BluetoothController(
    private val context: Context
) {

    private val bluetoothManager =
        context.getSystemService(BluetoothManager::class.java)

    private val adapter: BluetoothAdapter?
        get() = bluetoothManager?.adapter

    private val lock = Any()

    private var a2dpProxy: BluetoothProfile? = null
    private var headsetProxy: BluetoothProfile? = null

    private var a2dpRequestInFlight = false
    private var headsetRequestInFlight = false
    private var closed = false

    private val pendingProfileCallbacks =
        mutableListOf<(String?) -> Unit>()

    private val profileListener =
        object : BluetoothProfile.ServiceListener {

            override fun onServiceConnected(
                profile: Int,
                proxy: BluetoothProfile
            ) {
                var closeImmediately = false

                synchronized(lock) {
                    if (closed) {
                        closeImmediately = true
                    } else {
                        when (profile) {
                            BluetoothProfile.A2DP -> {
                                a2dpProxy = proxy
                                a2dpRequestInFlight = false
                            }

                            BluetoothProfile.HEADSET -> {
                                headsetProxy = proxy
                                headsetRequestInFlight = false
                            }
                        }
                    }
                }

                if (closeImmediately) {
                    adapter?.closeProfileProxy(profile, proxy)
                    return
                }

                dispatchReadyCallbacks()
            }

            override fun onServiceDisconnected(profile: Int) {
                synchronized(lock) {
                    when (profile) {
                        BluetoothProfile.A2DP -> {
                            a2dpProxy = null
                            a2dpRequestInFlight = false
                        }

                        BluetoothProfile.HEADSET -> {
                            headsetProxy = null
                            headsetRequestInFlight = false
                        }
                    }
                }
            }
        }

    fun hasBluetoothPermission(): Boolean {
        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Manifest.permission.BLUETOOTH_CONNECT
        } else {
            Manifest.permission.BLUETOOTH
        }

        return ContextCompat.checkSelfPermission(
            context,
            permission
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun ensureAudioProfiles(
        callback: (String?) -> Unit
    ) {
        if (!hasBluetoothPermission()) {
            callback("Bluetooth permission denied")
            return
        }

        val bluetoothAdapter = adapter

        if (bluetoothAdapter == null) {
            callback("Bluetooth adapter unavailable")
            return
        }

        if (!bluetoothAdapter.isEnabled) {
            callback("Bluetooth is disabled")
            return
        }

        var requestA2dp = false
        var requestHeadset = false
        var readyNow = false
        var error: String? = null

        synchronized(lock) {
            when {
                closed -> {
                    error = "BluetoothController is closed"
                }

                a2dpProxy != null && headsetProxy != null -> {
                    readyNow = true
                }

                else -> {
                    pendingProfileCallbacks.add(callback)

                    if (a2dpProxy == null && !a2dpRequestInFlight) {
                        a2dpRequestInFlight = true
                        requestA2dp = true
                    }

                    if (headsetProxy == null && !headsetRequestInFlight) {
                        headsetRequestInFlight = true
                        requestHeadset = true
                    }
                }
            }
        }

        if (error != null) {
            callback(error)
            return
        }

        if (readyNow) {
            callback(null)
            return
        }

        if (requestA2dp) {
            requestProfile(bluetoothAdapter, BluetoothProfile.A2DP)
        }

        if (requestHeadset) {
            requestProfile(bluetoothAdapter, BluetoothProfile.HEADSET)
        }
    }

    private fun requestProfile(
        bluetoothAdapter: BluetoothAdapter,
        profile: Int
    ) {
        val requested = try {
            bluetoothAdapter.getProfileProxy(
                context,
                profileListener,
                profile
            )
        } catch (_: Exception) {
            false
        }

        if (!requested) {
            val name = when (profile) {
                BluetoothProfile.A2DP -> "A2DP"
                BluetoothProfile.HEADSET -> "HEADSET"
                else -> "Unknown"
            }

            failPendingCallbacks(
                profile,
                "Unable to obtain $name profile proxy"
            )
        }
    }

    private fun failPendingCallbacks(
        profile: Int,
        message: String
    ) {
        val callbacks = synchronized(lock) {
            when (profile) {
                BluetoothProfile.A2DP -> a2dpRequestInFlight = false
                BluetoothProfile.HEADSET -> headsetRequestInFlight = false
            }

            pendingProfileCallbacks.toList().also {
                pendingProfileCallbacks.clear()
            }
        }

        callbacks.forEach { it(message) }
    }

    private fun dispatchReadyCallbacks() {
        val callbacks = synchronized(lock) {
            if (a2dpProxy != null && headsetProxy != null) {
                pendingProfileCallbacks.toList().also {
                    pendingProfileCallbacks.clear()
                }
            } else {
                emptyList()
            }
        }

        callbacks.forEach { it(null) }
    }

    private fun getConnectedAddresses(
        proxy: BluetoothProfile?
    ): Set<String> {
        return proxy?.connectedDevices
            ?.map { it.address }
            ?.toSet()
            ?: emptySet()
    }

    private fun readPairedDevices(): List<BluetoothDeviceInfo> {
        val bluetoothAdapter = adapter ?: return emptyList()

        val profiles = synchronized(lock) {
            Pair(a2dpProxy, headsetProxy)
        }

        val a2dpAddresses = getConnectedAddresses(profiles.first)
        val headsetAddresses = getConnectedAddresses(profiles.second)

        return bluetoothAdapter.bondedDevices.map { device ->
            BluetoothDeviceInfo(
                name = device.name ?: "Unknown device",
                address = device.address,
                bondState = device.bondState,
                isA2dpConnected = a2dpAddresses.contains(device.address),
                isHeadsetConnected = headsetAddresses.contains(device.address),
                isAudioDevice =
                    device.bluetoothClass?.majorDeviceClass ==
                        BluetoothClass.Device.Major.AUDIO_VIDEO ||
                        a2dpAddresses.contains(device.address) ||
                        headsetAddresses.contains(device.address)
            )
        }
    }

    fun loadDevices(
        callback: (List<BluetoothDeviceInfo>) -> Unit
    ) {
        ensureAudioProfiles { error ->
            if (error != null) {
                callback(emptyList())
                return@ensureAudioProfiles
            }

            val result = try {
                readPairedDevices()
            } catch (_: SecurityException) {
                emptyList()
            }

            callback(result)
        }
    }

    /**
     * Returns all paired Bluetooth audio devices with their current A2DP/HFP
     * connection states. The caller can use the MAC address as the device ID.
     */
    fun getPairedAudioDevices(
        callback: (List<BluetoothDeviceInfo>, String?) -> Unit
    ) {
        ensureAudioProfiles { error ->
            if (error != null) {
                callback(emptyList(), error)
                return@ensureAudioProfiles
            }

            try {
                val devices = readPairedDevices().filter {
                    it.isAudioDevice && it.bondState == 12
                }
                callback(devices, null)
            } catch (_: SecurityException) {
                callback(emptyList(), "Bluetooth permission denied")
            }
        }
    }

    /**
     * Returns true when the exact address is paired, false when it is not,
     * and null when Bluetooth is disabled/unavailable or permission is missing.
     * This avoids waiting for A2DP/HFP profile proxies just to validate a request.
     */
    fun isDeviceBonded(address: String): Boolean? {
        val normalizedAddress = address.trim()
        if (!BluetoothAdapter.checkBluetoothAddress(normalizedAddress)) return false
        if (!hasBluetoothPermission()) return null

        return try {
            val bluetoothAdapter = adapter ?: return null
            if (!bluetoothAdapter.isEnabled) return null
            bluetoothAdapter.bondedDevices.any { device ->
                device.address.equals(normalizedAddress, ignoreCase = true)
            }
        } catch (_: SecurityException) {
            null
        }
    }

    /**
     * Reads connection state for one exact bonded Bluetooth device.
     * The MAC address is the stable identity; the device name is display-only.
     */
    fun getDeviceStatus(
        address: String,
        callback: (BluetoothStatusResult) -> Unit
    ) {
        val normalizedAddress = address.trim()

        if (!BluetoothAdapter.checkBluetoothAddress(normalizedAddress)) {
            callback(
                BluetoothStatusResult(
                    available = false,
                    error = "Invalid Bluetooth MAC address"
                )
            )
            return
        }

        ensureAudioProfiles { error ->
            if (error != null) {
                callback(
                    BluetoothStatusResult(
                        available = false,
                        error = error
                    )
                )
                return@ensureAudioProfiles
            }

            try {
                val bluetoothAdapter = adapter

                if (bluetoothAdapter == null) {
                    callback(
                        BluetoothStatusResult(
                            available = false,
                            error = "Bluetooth adapter unavailable"
                        )
                    )
                    return@ensureAudioProfiles
                }

                val target = bluetoothAdapter.bondedDevices
                    .firstOrNull { device ->
                        device.address.equals(normalizedAddress, ignoreCase = true)
                    }

                if (target == null) {
                    callback(
                        BluetoothStatusResult(
                            available = true,
                            device = null
                        )
                    )
                    return@ensureAudioProfiles
                }

                val profiles = synchronized(lock) {
                    Pair(a2dpProxy, headsetProxy)
                }

                val a2dpConnected =
                    profiles.first?.connectedDevices
                        ?.any { it.address.equals(normalizedAddress, ignoreCase = true) }
                        ?: false

                val headsetConnected =
                    profiles.second?.connectedDevices
                        ?.any { it.address.equals(normalizedAddress, ignoreCase = true) }
                        ?: false

                val result = BluetoothDeviceInfo(
                    name = target.name ?: "Unknown device",
                    address = target.address,
                    bondState = target.bondState,
                    isA2dpConnected = a2dpConnected,
                    isHeadsetConnected = headsetConnected,
                    isAudioDevice =
                        target.bluetoothClass?.majorDeviceClass ==
                            BluetoothClass.Device.Major.AUDIO_VIDEO ||
                            a2dpConnected ||
                            headsetConnected
                )

                callback(
                    BluetoothStatusResult(
                        available = true,
                        device = result
                    )
                )
            } catch (_: SecurityException) {
                callback(
                    BluetoothStatusResult(
                        available = false,
                        error = "Bluetooth permission denied"
                    )
                )
            }
        }
    }

    /**
     * Backward-compatible helper for the original WH-XB700 integration.
     * New code must use getDeviceStatus(address).
     */
    @Deprecated("Use getDeviceStatus(address, callback)")
    fun getTargetDeviceStatus(
        callback: (BluetoothStatusResult) -> Unit
    ) {
        if (!hasBluetoothPermission()) {
            callback(
                BluetoothStatusResult(
                    available = false,
                    error = "Bluetooth permission denied"
                )
            )
            return
        }

        ensureAudioProfiles { error ->
            if (error != null) {
                callback(
                    BluetoothStatusResult(
                        available = false,
                        error = error
                    )
                )
                return@ensureAudioProfiles
            }

            try {
                val target = adapter?.bondedDevices
                    ?.firstOrNull { device ->
                        (device.name ?: "").contains("WH-XB700", ignoreCase = true)
                    }

                if (target == null) {
                    callback(
                        BluetoothStatusResult(
                            available = true,
                            device = null
                        )
                    )
                } else {
                    getDeviceStatus(target.address, callback)
                }
            } catch (_: SecurityException) {
                callback(
                    BluetoothStatusResult(
                        available = false,
                        error = "Bluetooth permission denied"
                    )
                )
            }
        }
    }

    fun close() {
        val proxies = mutableListOf<Pair<Int, BluetoothProfile>>()

        val callbacks = synchronized(lock) {
            closed = true

            a2dpProxy?.let {
                proxies.add(BluetoothProfile.A2DP to it)
            }

            headsetProxy?.let {
                proxies.add(BluetoothProfile.HEADSET to it)
            }

            a2dpProxy = null
            headsetProxy = null

            pendingProfileCallbacks.toList().also {
                pendingProfileCallbacks.clear()
            }
        }

        callbacks.forEach {
            it("BluetoothController closed")
        }

        proxies.forEach { (profile, proxy) ->
            adapter?.closeProfileProxy(profile, proxy)
        }
    }
}
