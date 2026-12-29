package kira.solution.bluetoothhub.receiver

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import kira.solution.bluetoothhub.service.BluetoothHubService

class BootReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "BluetoothHubBoot"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return

        if (
            action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }

        val preferences = context.getSharedPreferences(
            BluetoothHubService.PREFS_NAME,
            Context.MODE_PRIVATE
        )

        val autoStartEnabled = preferences.getBoolean(
            BluetoothHubService.KEY_AUTO_START_ENABLED,
            false
        )

        if (!autoStartEnabled) {
            Log.d(TAG, "Auto-start disabled; skipping service startup")
            return
        }

        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "Bluetooth permission missing; cannot start connectedDevice service")
            return
        }

        try {
            val serviceIntent = Intent(
                context,
                BluetoothHubService::class.java
            ).setAction(BluetoothHubService.ACTION_START)

            ContextCompat.startForegroundService(context, serviceIntent)
            Log.d(TAG, "BluetoothHub auto-start requested after $action")
        } catch (e: Exception) {
            Log.e(TAG, "Unable to auto-start BluetoothHub", e)
        }
    }
}
