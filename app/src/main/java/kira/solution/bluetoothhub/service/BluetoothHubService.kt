package kira.solution.bluetoothhub.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.compose.runtime.mutableStateOf
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kira.solution.bluetoothhub.MainActivity
import kira.solution.bluetoothhub.R
import kira.solution.bluetoothhub.bluetooth.BluetoothActionRequestResult
import kira.solution.bluetoothhub.bluetooth.BluetoothController
import kira.solution.bluetoothhub.bluetooth.BluetoothDevicesResult
import kira.solution.bluetoothhub.bluetooth.BluetoothStatusResult
import kira.solution.bluetoothhub.data.SelectedDeviceRepository
import kira.solution.bluetoothhub.network.LanHttpServer
import kira.solution.bluetoothhub.network.UdpDiscoveryServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class BluetoothHubService : Service() {

    companion object {
        private const val SWITCH_CHANNEL_ID =
            "bluetoothhub_switch_request"

        private const val SWITCH_NOTIFICATION_ID = 8766
        const val ACTION_START = "kira.solution.bluetoothhub.action.START"
        const val ACTION_STOP = "kira.solution.bluetoothhub.action.STOP"

        const val PREFS_NAME = "bluetoothhub_automation"
        const val KEY_AUTO_START_ENABLED = "auto_start_enabled"
        const val KEY_DISCONNECT_REQUESTED = "disconnect_requested"
        const val KEY_DISCONNECT_REQUESTED_AT = "disconnect_requested_at"
        const val KEY_CONNECT_REQUESTED = "connect_requested"
        const val KEY_CONNECT_REQUESTED_AT = "connect_requested_at"
        const val KEY_TARGET_DEVICE_NAME = "target_device_name"
        const val KEY_TARGET_DEVICE_ADDRESS = "target_device_address"

        private const val TAG = "BluetoothHubService"
        private const val CHANNEL_ID = "bluetoothhub_service"
        private const val NOTIFICATION_ID = 8765
        private const val REQUEST_OPEN_APP = 1001
        private const val REQUEST_OPEN_SETTINGS = 1002
        private const val REQUEST_STOP_SERVICE = 1003
    }

    inner class LocalBinder : Binder() {
        fun getService(): BluetoothHubService = this@BluetoothHubService
    }

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val requestStateListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (
                key == KEY_DISCONNECT_REQUESTED ||
                key == KEY_CONNECT_REQUESTED
            ) {
                mainHandler.post { updateForegroundNotification() }
            }
        }

    private lateinit var bluetoothController: BluetoothController
    private lateinit var selectedDeviceRepository: SelectedDeviceRepository
    private var httpServer: LanHttpServer? = null
    private var udpDiscoveryServer: UdpDiscoveryServer? = null

    val serviceStatus = mutableStateOf("STOPPED")
    val httpServerStatus = mutableStateOf("STOPPED")
    val udpDiscoveryStatus = mutableStateOf("STOPPED")

    @Volatile
    private var activityVisible = false

    @Volatile
    private var foregroundStarted = false

    override fun onCreate() {
        super.onCreate()

        createNotificationChannel()
        bluetoothController = BluetoothController(applicationContext)
        selectedDeviceRepository = SelectedDeviceRepository(applicationContext)
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .registerOnSharedPreferenceChangeListener(requestStateListener)

        Log.d(TAG, "Service created")
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {
        if (intent?.action == ACTION_STOP) {
            stopFromUser()
            return START_NOT_STICKY
        }

        if (!hasBluetoothConnectPermission()) {
            serviceStatus.value = "BLUETOOTH_CONNECT permission required"
            Log.w(TAG, "Cannot start connectedDevice service: Bluetooth permission missing")
            stopSelf(startId)
            return START_NOT_STICKY
        }

        if (!promoteToForeground()) {
            serviceStatus.value = "Foreground service could not start"
            stopSelf(startId)
            return START_NOT_STICKY
        }

        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTO_START_ENABLED, true)
            .apply()

        serviceStatus.value = "RUNNING"
        startNetworkServersIfAllowed()

        Log.d(TAG, "BluetoothHub foreground service running")
        return START_STICKY
    }

    private fun hasBluetoothConnectPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun hasLocalNetworkPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= 37) {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.ACCESS_LOCAL_NETWORK
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun promoteToForeground(): Boolean {
        return try {
            val notification = buildNotification()

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }

            foregroundStarted = true
            true
        } catch (e: Exception) {
            Log.e(TAG, "Unable to promote service to foreground", e)
            false
        }
    }

    fun startNetworkServersIfAllowed() {
        if (!foregroundStarted) {
            Log.w(TAG, "Service is not in foreground; network servers were not started")
            return
        }

        if (!hasLocalNetworkPermission()) {
            httpServerStatus.value = "WAITING - ACCESS_LOCAL_NETWORK permission required"
            udpDiscoveryStatus.value = "WAITING - ACCESS_LOCAL_NETWORK permission required"
            serviceStatus.value = "RUNNING - Local network permission required"
            updateForegroundNotification()
            Log.w(TAG, "Local network permission is missing; HTTP/UDP servers not started")
            return
        }

        if (httpServer == null) {
            httpServer = LanHttpServer(
                port = 8765,
                onStatusChanged = { status ->
                    mainHandler.post {
                        httpServerStatus.value = status
                        updateForegroundNotification()
                    }
                },
                onDisconnectRequested = { callback ->
                    requestSelectedDeviceDisconnect(callback)
                },
                onConnectRequested = { callback ->
                    requestSelectedDeviceConnect(callback)
                },
                onBluetoothStatusRequested = { callback ->
                    getSelectedDeviceStatus(callback)
                },
                onBluetoothDevicesRequested = { callback ->
                    getPairedAudioDevices(callback)
                },
                onDeviceDisconnectRequested = { address, callback ->
                    requestDeviceDisconnect(address, callback)
                },
                onDeviceConnectRequested = { address, callback ->
                    requestDeviceConnect(address, callback)
                }
            )
        }

        if (udpDiscoveryServer == null) {
            udpDiscoveryServer = UdpDiscoveryServer(
                discoveryPort = 8766,
                httpPort = 8765,
                onStatusChanged = { status ->
                    mainHandler.post {
                        udpDiscoveryStatus.value = status
                        updateForegroundNotification()
                    }
                }
            )
        }

        httpServer?.start()
        udpDiscoveryServer?.start()

        serviceStatus.value = "RUNNING"
        updateForegroundNotification()
    }

    fun loadDevices(callback: (List<kira.solution.bluetoothhub.bluetooth.BluetoothDeviceInfo>) -> Unit) {
        bluetoothController.loadDevices(callback)
    }

    fun getPairedAudioDevices(callback: (BluetoothDevicesResult) -> Unit) {
        bluetoothController.getPairedAudioDevices { devices, error ->
            mainHandler.post {
                callback(
                    BluetoothDevicesResult(
                        available = error == null,
                        devices = devices,
                        error = error
                    )
                )
            }
        }
    }

    /**
     * Resolves the current Global Selected Device from DataStore, then reads
     * its A2DP/HFP state using its MAC address. No Sony-specific lookup is used.
     */
    fun getSelectedDeviceStatus(callback: (BluetoothStatusResult) -> Unit) {
        serviceScope.launch {
            val selectedDevice = try {
                selectedDeviceRepository.selectedDevice.first()
            } catch (e: Exception) {
                Log.e(TAG, "Unable to read selected Bluetooth device", e)
                mainHandler.post {
                    callback(
                        BluetoothStatusResult(
                            available = false,
                            error = "Unable to read selected Bluetooth device: ${e.message}"
                        )
                    )
                }
                return@launch
            }

            mainHandler.post {
                if (selectedDevice == null) {
                    callback(
                        BluetoothStatusResult(
                            available = true,
                            selected = false,
                            error = "No Bluetooth audio device selected"
                        )
                    )
                    return@post
                }

                bluetoothController.getDeviceStatus(selectedDevice.address) { result ->
                    callback(
                        result.copy(
                            selected = true,
                            selectedDeviceName = selectedDevice.name,
                            selectedDeviceAddress = selectedDevice.address
                        )
                    )
                }
            }
        }
    }

    fun requestSelectedDeviceDisconnect(
        callback: (BluetoothActionRequestResult) -> Unit = {}
    ) {
        requestSelectedDeviceAction("disconnect", callback)
    }

    fun requestSelectedDeviceConnect(
        callback: (BluetoothActionRequestResult) -> Unit = {}
    ) {
        requestSelectedDeviceAction("connect", callback)
    }

    /**
     * Resolve the current Global Selected Device and validate that it is still
     * bonded before publishing an Accessibility request. The selected name and
     * address are snapshotted with the request so a later UI selection change
     * cannot redirect an already accepted operation.
     */
    private fun requestSelectedDeviceAction(
        action: String,
        callback: (BluetoothActionRequestResult) -> Unit
    ) {
        serviceScope.launch {
            val selectedDevice = try {
                selectedDeviceRepository.selectedDevice.first()
            } catch (e: Exception) {
                Log.e(TAG, "Unable to read selected device for $action", e)
                mainHandler.post {
                    callback(
                        BluetoothActionRequestResult(
                            accepted = false,
                            message = "Unable to read selected Bluetooth device",
                            httpStatusCode = 503
                        )
                    )
                }
                return@launch
            }

            if (selectedDevice == null) {
                mainHandler.post {
                    callback(
                        BluetoothActionRequestResult(
                            accepted = false,
                            message = "No Bluetooth audio device is selected",
                            httpStatusCode = 409
                        )
                    )
                }
                return@launch
            }

            when (bluetoothController.isDeviceBonded(selectedDevice.address)) {
                null -> {
                    mainHandler.post {
                        callback(
                            BluetoothActionRequestResult(
                                accepted = false,
                                message = "Bluetooth is disabled, unavailable, or permission is missing",
                                selectedDeviceName = selectedDevice.name,
                                selectedDeviceAddress = selectedDevice.address,
                                httpStatusCode = 503
                            )
                        )
                    }
                    return@launch
                }

                false -> {
                    mainHandler.post {
                        callback(
                            BluetoothActionRequestResult(
                                accepted = false,
                                message = "Selected device is not currently paired with this phone",
                                selectedDeviceName = selectedDevice.name,
                                selectedDeviceAddress = selectedDevice.address,
                                httpStatusCode = 409
                            )
                        )
                    }
                    return@launch
                }

                true -> mainHandler.post {
                    val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                    val requestedAt = System.currentTimeMillis()
                    val editor = prefs.edit()
                        .putString(KEY_TARGET_DEVICE_NAME, selectedDevice.name)
                        .putString(KEY_TARGET_DEVICE_ADDRESS, selectedDevice.address)

                    when (action) {
                        "connect" -> editor
                            .putBoolean(KEY_DISCONNECT_REQUESTED, false)
                            .putBoolean(KEY_CONNECT_REQUESTED, true)
                            .putLong(KEY_CONNECT_REQUESTED_AT, requestedAt)

                        "disconnect" -> editor
                            .putBoolean(KEY_CONNECT_REQUESTED, false)
                            .putBoolean(KEY_DISCONNECT_REQUESTED, true)
                            .putLong(KEY_DISCONNECT_REQUESTED_AT, requestedAt)

                        else -> {
                            callback(
                                BluetoothActionRequestResult(
                                    accepted = false,
                                    message = "Unsupported Bluetooth action",
                                    httpStatusCode = 400
                                )
                            )
                            return@post
                        }
                    }

                    editor.apply()

                    Log.i(
                        TAG,
                        "Selected device $action requested: ${selectedDevice.name} " +
                            "(${selectedDevice.address})"
                    )

                    if (openBluetoothSettingsIfActivityVisible()) {
                        cancelBluetoothSwitchNotification()
                    } else {
                        postBluetoothSwitchNotification(action, selectedDevice.name)
                    }

                    updateForegroundNotification()

                    callback(
                        BluetoothActionRequestResult(
                            accepted = true,
                            message = "${action.replaceFirstChar { it.uppercase() }} request queued",
                            selectedDeviceName = selectedDevice.name,
                            selectedDeviceAddress = selectedDevice.address,
                            httpStatusCode = 202
                        )
                    )
                }
            }
        }
    }

    fun requestDeviceDisconnect(
        address: String,
        callback: (BluetoothActionRequestResult) -> Unit = {}
    ) {
        requestDeviceAction("disconnect", address, callback)
    }

    fun requestDeviceConnect(
        address: String,
        callback: (BluetoothActionRequestResult) -> Unit = {}
    ) {
        requestDeviceAction("connect", address, callback)
    }

    /**
     * Executes an action against an explicitly addressed paired audio device.
     * The target name is resolved from Android's bonded-device list; callers
     * cannot supply a display name that redirects the Accessibility action.
     */
    private fun requestDeviceAction(
        action: String,
        address: String,
        callback: (BluetoothActionRequestResult) -> Unit
    ) {
        val normalizedAddress = address.trim()
        if (!android.bluetooth.BluetoothAdapter.checkBluetoothAddress(normalizedAddress)) {
            callback(
                BluetoothActionRequestResult(
                    accepted = false,
                    message = "Invalid Bluetooth MAC address",
                    httpStatusCode = 400
                )
            )
            return
        }

        bluetoothController.getDeviceStatus(normalizedAddress) { status ->
            if (!status.available) {
                mainHandler.post {
                    callback(
                        BluetoothActionRequestResult(
                            accepted = false,
                            message = status.error ?: "Bluetooth is unavailable",
                            selectedDeviceAddress = normalizedAddress,
                            httpStatusCode = 503
                        )
                    )
                }
                return@getDeviceStatus
            }

            val device = status.device
            if (device == null || device.bondState != 12) {
                mainHandler.post {
                    callback(
                        BluetoothActionRequestResult(
                            accepted = false,
                            message = "Device is not currently paired with this phone",
                            selectedDeviceAddress = normalizedAddress,
                            httpStatusCode = 409
                        )
                    )
                }
                return@getDeviceStatus
            }

            if (!device.isAudioDevice) {
                mainHandler.post {
                    callback(
                        BluetoothActionRequestResult(
                            accepted = false,
                            message = "Target is not recognized as a Bluetooth audio device",
                            selectedDeviceName = device.name,
                            selectedDeviceAddress = device.address,
                            httpStatusCode = 409
                        )
                    )
                }
                return@getDeviceStatus
            }

            mainHandler.post {
                queueDeviceAction(action, device.name, device.address, callback)
            }
        }
    }

    private fun queueDeviceAction(
        action: String,
        deviceName: String,
        deviceAddress: String,
        callback: (BluetoothActionRequestResult) -> Unit
    ) {
        if (action != "connect" && action != "disconnect") {
            callback(
                BluetoothActionRequestResult(
                    accepted = false,
                    message = "Unsupported Bluetooth action",
                    httpStatusCode = 400
                )
            )
            return
        }

        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val requestedAt = System.currentTimeMillis()
        val editor = prefs.edit()
            .putString(KEY_TARGET_DEVICE_NAME, deviceName)
            .putString(KEY_TARGET_DEVICE_ADDRESS, deviceAddress)

        when (action) {
            "connect" -> editor
                .putBoolean(KEY_DISCONNECT_REQUESTED, false)
                .putBoolean(KEY_CONNECT_REQUESTED, true)
                .putLong(KEY_CONNECT_REQUESTED_AT, requestedAt)

            "disconnect" -> editor
                .putBoolean(KEY_CONNECT_REQUESTED, false)
                .putBoolean(KEY_DISCONNECT_REQUESTED, true)
                .putLong(KEY_DISCONNECT_REQUESTED_AT, requestedAt)
        }

        editor.apply()

        Log.i(
            TAG,
            "Device $action requested: $deviceName ($deviceAddress)"
        )

        if (openBluetoothSettingsIfActivityVisible()) {
            cancelBluetoothSwitchNotification()
        } else {
            postBluetoothSwitchNotification(action, deviceName)
        }

        updateForegroundNotification()

        callback(
            BluetoothActionRequestResult(
                accepted = true,
                message = "${action.replaceFirstChar { it.uppercase() }} request queued",
                selectedDeviceName = deviceName,
                selectedDeviceAddress = deviceAddress,
                httpStatusCode = 202
            )
        )
    }

    private fun openBluetoothSettingsIfActivityVisible(): Boolean {
        if (!activityVisible) return false

        return try {
            startActivity(
                Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            true
        } catch (e: Exception) {
            Log.w(TAG, "Could not open Bluetooth Settings directly", e)
            false
        }
    }


    private fun canPostSwitchNotification(): Boolean {

        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "Notification permission not granted")
            return false
        }

        val manager = getSystemService(NotificationManager::class.java)
            ?: return false

        if (!manager.areNotificationsEnabled()) {
            Log.w(TAG, "App notifications are disabled")
            return false
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = manager.getNotificationChannel(
                SWITCH_CHANNEL_ID
            )

            if (
                channel == null ||
                channel.importance == NotificationManager.IMPORTANCE_NONE
            ) {
                Log.w(TAG, "Switch notification channel is disabled")
                return false
            }
        }

        return true
    }

    private fun postBluetoothSwitchNotification(
        action: String,
        deviceName: String
    ) {

        if (!canPostSwitchNotification()) {
            Log.w(TAG, "Cannot post Bluetooth switch notification")
            return
        }

        val manager = getSystemService(NotificationManager::class.java)
            ?: return

        val flags =
            PendingIntent.FLAG_UPDATE_CURRENT or
                    PendingIntent.FLAG_IMMUTABLE

        val openSettingsIntent = PendingIntent.getActivity(
            this,
            REQUEST_OPEN_SETTINGS,
            Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            flags
        )

        val message = when (action) {
            "disconnect" ->
                "BluetoothHub wants to disconnect $deviceName from Fold3."

            "connect" ->
                "BluetoothHub wants to connect $deviceName to Fold3."

            else ->
                "Bluetooth switching requested for $deviceName."
        }

        val notification = NotificationCompat.Builder(
            this,
            SWITCH_CHANNEL_ID
        )
            .setSmallIcon(R.drawable.ic_notification_bluetoothhub)
            .setContentTitle("BluetoothHub · $deviceName")
            .setContentText(message)
            .setColor(Color.BLACK)
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText(
                        "$message\nTap to open Bluetooth Settings and confirm."
                    )
            )
            .setContentIntent(openSettingsIntent)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setOngoing(false)
            .setOnlyAlertOnce(false)
            .build()

        try {
            manager.notify(
                SWITCH_NOTIFICATION_ID,
                notification
            )

            Log.d(TAG, "Bluetooth switch notification posted: $action")

        } catch (e: SecurityException) {
            Log.e(TAG, "Notification permission denied", e)
        }
    }

    private fun cancelBluetoothSwitchNotification() {
        getSystemService(NotificationManager::class.java)
            ?.cancel(SWITCH_NOTIFICATION_ID)
    }


    fun setActivityVisible(visible: Boolean) {
        activityVisible = visible
    }

    fun stopFromUser() {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTO_START_ENABLED, false)
            .putBoolean(KEY_DISCONNECT_REQUESTED, false)
            .putBoolean(KEY_CONNECT_REQUESTED, false)
            .remove(KEY_TARGET_DEVICE_NAME)
            .remove(KEY_TARGET_DEVICE_ADDRESS)
            .apply()

        cancelBluetoothSwitchNotification()
        stopNetworkServers()
        serviceStatus.value = "STOPPED"

        if (foregroundStarted) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foregroundStarted = false
        }

        stopSelf()
        Log.d(TAG, "Service stopped by user; auto-start disabled")
    }

    private fun stopNetworkServers() {
        httpServer?.stop()
        udpDiscoveryServer?.stop()

        httpServer = null
        udpDiscoveryServer = null

        httpServerStatus.value = "STOPPED"
        udpDiscoveryStatus.value = "STOPPED"
    }


    private fun createNotificationChannel() {

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {

            val manager = getSystemService(
                NotificationManager::class.java
            ) ?: return

            // Channel 1: Persistent foreground service
            val serviceChannel = NotificationChannel(
                CHANNEL_ID,
                "BluetoothHub background service",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description =
                    "Keeps BluetoothHub LAN discovery and HTTP control available"
                setShowBadge(false)
            }

            // Channel 2: Bluetooth switch requests
            val switchChannel = NotificationChannel(
                SWITCH_CHANNEL_ID,
                "Bluetooth switch requests",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description =
                    "Alerts when Windows requests a Bluetooth device switch"
                setShowBadge(true)
                enableVibration(true)
            }

            manager.createNotificationChannel(serviceChannel)
            manager.createNotificationChannel(switchChannel)
        }
    }


    private fun buildNotification(): Notification {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val disconnectPending = prefs.getBoolean(KEY_DISCONNECT_REQUESTED, false)
        val connectPending = prefs.getBoolean(KEY_CONNECT_REQUESTED, false)
        val hasPendingBluetoothAction = disconnectPending || connectPending

        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

        val openAppIntent = PendingIntent.getActivity(
            this,
            REQUEST_OPEN_APP,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            flags
        )

        val openSettingsIntent = PendingIntent.getActivity(
            this,
            REQUEST_OPEN_SETTINGS,
            Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            flags
        )

        val stopIntent = PendingIntent.getService(
            this,
            REQUEST_STOP_SERVICE,
            Intent(this, BluetoothHubService::class.java).setAction(ACTION_STOP),
            flags
        )

        val notificationText = when {
            disconnectPending ->
                "Disconnect requested · see switch notification"

            connectPending ->
                "Connect requested · see switch notification"

            serviceStatus.value.contains("Local network permission", ignoreCase = true) ->
                "Grant Local Network permission to enable Windows control"

            httpServerStatus.value.startsWith("RUNNING") &&
                udpDiscoveryStatus.value.startsWith("RUNNING") ->
                "LAN control active · HTTP 8765 · UDP 8766"

            else ->
                "BluetoothHub background service is starting"
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_service)
            .setContentTitle("BluetoothHub Service")
            .setContentText(notificationText)
            .setContentIntent(openAppIntent)
            .setColor(Color.BLACK)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Stop",
                stopIntent
            )

        return builder.build()
    }

    private fun updateForegroundNotification() {
        if (!foregroundStarted) return

        val manager = getSystemService(NotificationManager::class.java)
        manager?.notify(NOTIFICATION_ID, buildNotification())
    }

    override fun onDestroy() {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .unregisterOnSharedPreferenceChangeListener(requestStateListener)
        stopNetworkServers()

        serviceScope.cancel()

        if (::bluetoothController.isInitialized) {
            bluetoothController.close()
        }

        serviceStatus.value = "STOPPED"
        foregroundStarted = false

        Log.d(TAG, "Service destroyed")
        super.onDestroy()
    }
}
