package kira.solution.bluetoothhub

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kira.solution.bluetoothhub.bluetooth.BluetoothDeviceInfo
import kira.solution.bluetoothhub.service.BluetoothHubService

class MainActivity : ComponentActivity() {

    companion object {
        private const val TAG = "BluetoothHubMain"
    }

    private var hubService by mutableStateOf<BluetoothHubService?>(null)
    private var isServiceBound = false
    private var activityStarted = false

    private val startupStatus = mutableStateOf("Checking permissions...")

    private val permissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) {
            startServiceIfBluetoothPermissionGranted()
        }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(
            name: ComponentName?,
            binder: IBinder?
        ) {
            val localBinder = binder as? BluetoothHubService.LocalBinder
            hubService = localBinder?.getService()
            hubService?.setActivityVisible(activityStarted)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            hubService = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            MaterialTheme {
                BluetoothMonitorScreen(
                    service = hubService,
                    startupMessage = startupStatus.value,
                    onStartService = { requestPermissionsAndStartService() },
                    onStopService = { stopHubService() },
                    onRefresh = { callback -> refreshDevices(callback) },
                    onDisconnect = { hubService?.requestSonyDisconnect() }
                )
            }
        }

        requestPermissionsAndStartService()
    }

    override fun onStart() {
        super.onStart()
        activityStarted = true

        val intent = Intent(this, BluetoothHubService::class.java)
        isServiceBound = bindService(
            intent,
            serviceConnection,
            Context.BIND_AUTO_CREATE
        )
    }

    override fun onStop() {
        activityStarted = false
        hubService?.setActivityVisible(false)

        if (isServiceBound) {
            unbindService(serviceConnection)
            isServiceBound = false
        }

        hubService = null
        super.onStop()
    }

    private fun requestPermissionsAndStartService() {
        val required = mutableListOf<String>()

        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.BLUETOOTH_CONNECT
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            required += Manifest.permission.BLUETOOTH_CONNECT
        }

        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            required += Manifest.permission.POST_NOTIFICATIONS
        }

        if (
            Build.VERSION.SDK_INT >= 37 &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.ACCESS_LOCAL_NETWORK
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            required += Manifest.permission.ACCESS_LOCAL_NETWORK
        }

        if (required.isEmpty()) {
            startServiceIfBluetoothPermissionGranted()
        } else {
            permissionLauncher.launch(required.toTypedArray())
        }
    }

    private fun startServiceIfBluetoothPermissionGranted() {
        val bluetoothGranted =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.BLUETOOTH_CONNECT
                ) == PackageManager.PERMISSION_GRANTED

        if (!bluetoothGranted) {
            startupStatus.value = "Bluetooth permission denied. Grant Bluetooth Connect to start BluetoothHub."
            return
        }

        val localNetworkGranted =
            Build.VERSION.SDK_INT < 37 ||
                ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.ACCESS_LOCAL_NETWORK
                ) == PackageManager.PERMISSION_GRANTED

        val notificationsGranted =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                    ContextCompat.checkSelfPermission(
                        this,
                        Manifest.permission.POST_NOTIFICATIONS
                    ) == PackageManager.PERMISSION_GRANTED

        try {
            val intent = Intent(
                this,
                BluetoothHubService::class.java
            ).setAction(BluetoothHubService.ACTION_START)

            ContextCompat.startForegroundService(this, intent)

            startupStatus.value = when {
                !notificationsGranted ->
                    "Service running. Enable notifications for Bluetooth switching."

                !localNetworkGranted ->
                    "Service starting. Grant Local Network permission to enable Windows discovery."

                else ->
                    "Starting BluetoothHub background service..."
            }
        } catch (e: Exception) {
            Log.e(TAG, "Unable to start BluetoothHub service", e)
            startupStatus.value = "Unable to start service: ${e.message}"
        }
    }

    private fun stopHubService() {
        val service = hubService
        if (service != null) {
            service.stopFromUser()
        } else {
            stopService(Intent(this, BluetoothHubService::class.java))
        }

        startupStatus.value = "BluetoothHub stopped. Auto-start after reboot is disabled."
    }

    private fun refreshDevices(
        onResult: (List<BluetoothDeviceInfo>) -> Unit
    ) {
        val service = hubService

        if (service == null) {
            onResult(emptyList())
            return
        }

        service.loadDevices { result ->
            runOnUiThread {
                onResult(result)
            }
        }
    }
}

@Composable
private fun BluetoothMonitorScreen(
    service: BluetoothHubService?,
    startupMessage: String,
    onStartService: () -> Unit,
    onStopService: () -> Unit,
    onRefresh: ((List<BluetoothDeviceInfo>) -> Unit) -> Unit,
    onDisconnect: () -> Unit
) {
    var devices by remember {
        mutableStateOf<List<BluetoothDeviceInfo>>(emptyList())
    }

    var bluetoothStatus by remember {
        mutableStateOf("Ready")
    }

    Scaffold { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "BluetoothHub",
                style = MaterialTheme.typography.headlineLarge
            )

            Text("M8 - Always-on BluetoothHub")

            Text(
                text = startupMessage,
                style = MaterialTheme.typography.bodyMedium
            )

            HorizontalDivider()

            Text(
                text = "Foreground Service",
                style = MaterialTheme.typography.titleLarge
            )
            Text("Service: ${service?.serviceStatus?.value ?: "Connecting..."}")
            Text("HTTP Server: ${service?.httpServerStatus?.value ?: "Not connected"}")
            Text("UDP Discovery: ${service?.udpDiscoveryStatus?.value ?: "Not connected"}")

            Button(
                onClick = onStartService,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Start / Resume BluetoothHub")
            }

            OutlinedButton(
                onClick = onStopService,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Stop Service")
            }

            HorizontalDivider()

            Text(
                text = "Bluetooth Controls",
                style = MaterialTheme.typography.titleLarge
            )

            Text("Status: $bluetoothStatus")

            Button(
                onClick = {
                    bluetoothStatus = "Reading Bluetooth devices..."
                    onRefresh { result ->
                        devices = result
                        bluetoothStatus = if (result.isEmpty()) {
                            "No paired devices or Bluetooth unavailable"
                        } else {
                            "Found ${result.size} paired devices"
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Refresh Bluetooth Devices")
            }

            OutlinedButton(
                onClick = onDisconnect,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Disconnect Sony WH-XB700")
            }

            Spacer(Modifier.height(4.dp))

            Text(
                text = "Paired Devices (${devices.size})",
                style = MaterialTheme.typography.titleMedium
            )

            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(devices) { device ->
                    Card(
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp)
                        ) {
                            Text(
                                device.name,
                                style = MaterialTheme.typography.titleMedium
                            )
                            Spacer(Modifier.height(6.dp))
                            Text("MAC: ${device.address}")
                            Text("Bond: ${device.bondStateLabel}")
                            Text("A2DP: ${device.a2dpStateLabel}")
                            Text("HFP: ${device.headsetStateLabel}")
                            Text(
                                "Overall: ${
                                    if (device.isConnected) "CONNECTED" else "DISCONNECTED"
                                }"
                            )

                            if (device.name.contains("WH-XB700", ignoreCase = true)) {
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    "TARGET DEVICE",
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
