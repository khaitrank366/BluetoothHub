package kira.solution.bluetoothhub.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kira.solution.bluetoothhub.bluetooth.BluetoothDeviceInfo
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import java.io.IOException

private val Context.bluetoothHubDataStore by preferencesDataStore(
    name = "bluetoothhub_selected_device"
)

data class SelectedBluetoothDevice(
    val name: String,
    val address: String
)

/**
 * Stores one global Bluetooth audio-device selection on this Android device.
 *
 * The first eligible WH-XB700 is migrated once from the previous
 * single-device implementation. A manual selection is never overwritten.
 */
class SelectedDeviceRepository(context: Context) {

    private val dataStore = context.applicationContext.bluetoothHubDataStore

    val selectedDevice: Flow<SelectedBluetoothDevice?> =
        dataStore.data
            .catch { exception ->
                if (exception is IOException) {
                    emit(emptyPreferences())
                } else {
                    throw exception
                }
            }
            .map { preferences ->
                val address = preferences[SELECTED_DEVICE_ADDRESS]

                if (address.isNullOrBlank()) {
                    null
                } else {
                    SelectedBluetoothDevice(
                        name = preferences[SELECTED_DEVICE_NAME] ?: "Unknown device",
                        address = address
                    )
                }
            }

    suspend fun selectDevice(device: BluetoothDeviceInfo) {
        require(device.isAudioDevice) {
            "Only paired Bluetooth audio devices can be selected"
        }

        dataStore.edit { preferences ->
            preferences[SELECTED_DEVICE_ADDRESS] = device.address
            preferences[SELECTED_DEVICE_NAME] = normalizeBluetoothName(device.name)
            preferences[SELECTION_INITIALIZED] = true
        }
    }

    /**
     * Refreshes the saved display name and performs a one-time migration.
     * If WH-XB700 is not paired yet, migration remains pending until a later
     * refresh. A manual selection marks migration complete.
     */
    suspend fun reconcileDevices(devices: List<BluetoothDeviceInfo>) {
        dataStore.edit { preferences ->
            val selectedAddress = preferences[SELECTED_DEVICE_ADDRESS]

            if (selectedAddress.isNullOrBlank()) {
                val migrationAlreadyDone =
                    preferences[SELECTION_INITIALIZED] == true

                if (!migrationAlreadyDone) {
                    val legacyDevice = devices.firstOrNull { device ->
                        device.isAudioDevice &&
                            normalizeBluetoothName(device.name).equals(
                                LEGACY_DEVICE_NAME,
                                ignoreCase = true
                            )
                    }

                    if (legacyDevice != null) {
                        preferences[SELECTED_DEVICE_ADDRESS] = legacyDevice.address
                        preferences[SELECTED_DEVICE_NAME] =
                            normalizeBluetoothName(legacyDevice.name)
                        preferences[SELECTION_INITIALIZED] = true
                    }
                }

                return@edit
            }

            val selectedDevice = devices.firstOrNull { device ->
                device.isAudioDevice &&
                    device.address.equals(selectedAddress, ignoreCase = true)
            }

            if (
                selectedDevice != null &&
                preferences[SELECTED_DEVICE_NAME] !=
                    normalizeBluetoothName(selectedDevice.name)
            ) {
                preferences[SELECTED_DEVICE_NAME] =
                    normalizeBluetoothName(selectedDevice.name)
            }
        }
    }

    private fun normalizeBluetoothName(name: String): String =
        name.filterNot { character ->
            character == '\u200E' ||
                character == '\u200F' ||
                character in '\u202A'..'\u202E' ||
                character in '\u2066'..'\u2069'
        }.trim()

    private companion object {
        val SELECTED_DEVICE_ADDRESS =
            stringPreferencesKey("selected_device_address")
        val SELECTED_DEVICE_NAME =
            stringPreferencesKey("selected_device_name")
        val SELECTION_INITIALIZED =
            booleanPreferencesKey("selection_initialized")

        const val LEGACY_DEVICE_NAME = "WH-XB700"
    }
}
