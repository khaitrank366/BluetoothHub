package kira.solution.bluetoothhub.accessibility

import android.accessibilityservice.AccessibilityService
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.SharedPreferences
import android.provider.Settings
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class BluetoothAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "BluetoothHubA11y"
        private const val PREFS_NAME = "bluetoothhub_automation"

        private const val KEY_DISCONNECT_REQUESTED = "disconnect_requested"
        private const val KEY_DISCONNECT_REQUESTED_AT = "disconnect_requested_at"
        private const val KEY_CONNECT_REQUESTED = "connect_requested"
        private const val KEY_CONNECT_REQUESTED_AT = "connect_requested_at"
        private const val KEY_TARGET_DEVICE_NAME = "target_device_name"
        private const val KEY_TARGET_DEVICE_ADDRESS = "target_device_address"

        private const val SETTINGS_PACKAGE = "com.android.settings"
        private const val PAIRED_LIST_ID = "com.android.settings:id/paired_list"
        private const val DEVICE_DETAILS_ID = "com.android.settings:id/deviceDetails"
        private const val HEADER_TITLE_ID = "com.android.settings:id/bluetooth_header_title"
        private const val CONNECT_BUTTON_ID = "com.android.settings:id/connect_button"

        private const val SETTINGS_LAUNCH_DELAY_MS = 300L
        private const val CONFIRMATION_POLL_INTERVAL_MS = 500L
        private const val ACTION_CONFIRMATION_TIMEOUT_MS = 12_000L
        private const val CLOSE_SETTINGS_STEP_DELAY_MS = 350L
        private const val MAX_BACK_STEPS = 3
    }

    private data class RequestedTarget(
        val name: String,
        val address: String
    )

    private enum class PendingAction(
        val requestKey: String,
        val requestedAtKey: String,
        val timeoutMs: Long,
        val displayName: String
    ) {
        CONNECT(
            "connect_requested",
            "connect_requested_at",
            120_000L,
            "Connect"
        ),
        DISCONNECT(
            "disconnect_requested",
            "disconnect_requested_at",
            30_000L,
            "Disconnect"
        )
    }

    private val preferences by lazy {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    private val requestPreferenceKeys = setOf(
        KEY_DISCONNECT_REQUESTED,
        KEY_DISCONNECT_REQUESTED_AT,
        KEY_CONNECT_REQUESTED,
        KEY_CONNECT_REQUESTED_AT
    )

    // Keep a strong reference; SharedPreferences does not guarantee listener retention.
    private val requestListener =
        SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
            if (key != null && key in requestPreferenceKeys) {
                val action = getPendingAction(prefs)

                if (action != null) {
                    confirmationRunnable?.let { mainHandler.removeCallbacks(it) }
                    confirmationRunnable = null
                    awaitingConfirmationAction = null
                    actionSubmittedAt = 0L
                    actionConfirmationTimedOut = false
                    closingSettings = false

                    val requestAt = prefs.getLong(action.requestedAtKey, 0L)
                    openingDetails = false

                    Log.d(
                        TAG,
                        "${action.displayName} request observed from SharedPreferences: $requestAt"
                    )

                    mainHandler.postDelayed(
                        { tryOpenBluetoothSettings(action, requestAt) },
                        SETTINGS_LAUNCH_DELAY_MS
                    )
                } else {
                    openingDetails = false
                }
            }
        }

    private var openingDetails = false
    private var lastSettingsLaunchAttemptKey: String? = null

    // A successful ACTION_CLICK only means Android accepted the click.
    // Keep the request pending until the device-details button reflects
    // the opposite state, then leave Settings.
    private var awaitingConfirmationAction: PendingAction? = null
    private var confirmationRunnable: Runnable? = null
    private var actionSubmittedAt = 0L
    private var actionConfirmationTimedOut = false

    private var closingSettings = false
    private var closeSettingsAttempts = 0
    private var closeSettingsNullPolls = 0

    override fun onServiceConnected() {
        super.onServiceConnected()
        preferences.registerOnSharedPreferenceChangeListener(requestListener)
        Log.d(TAG, "Accessibility Service connected; request listener registered")

        // Recover a request that may have arrived while AccessibilityService was reconnecting.
        val pendingAction = getPendingAction()
        if (pendingAction != null) {
            val requestAt = preferences.getLong(pendingAction.requestedAtKey, 0L)
            mainHandler.post { tryOpenBluetoothSettings(pendingAction, requestAt) }
        }
    }

    /**
     * Try to open Bluetooth Settings from the system-bound AccessibilityService.
     * Android may block this background activity launch; the notification action
     * remains the user-driven fallback.
     */
    private fun tryOpenBluetoothSettings(
        action: PendingAction,
        requestAt: Long
    ) {
        if (!isRequestActive(action)) return
        val target = getRequestedTarget(action) ?: run {
            rejectInvalidRequest(action, "Missing or invalid selected-device snapshot")
            return
        }
        if (requestAt <= 0L || requestAt != preferences.getLong(action.requestedAtKey, 0L)) return

        val attemptKey = "${action.name}:$requestAt"
        if (lastSettingsLaunchAttemptKey == attemptKey) return

        val root = rootInActiveWindow
        val alreadyOnBluetoothSettings = root != null &&
            root.packageName?.toString() == SETTINGS_PACKAGE && (
                root.findAccessibilityNodeInfosByViewId(PAIRED_LIST_ID).orEmpty().isNotEmpty() ||
                    root.findAccessibilityNodeInfosByViewId(HEADER_TITLE_ID).orEmpty().isNotEmpty()
                )

        if (alreadyOnBluetoothSettings) {
            Log.d(TAG, "Bluetooth Settings already visible; ${action.displayName} workflow will continue")
            return
        }

        lastSettingsLaunchAttemptKey = attemptKey

        try {
            Log.i(TAG, "Attempting background launch of Bluetooth Settings for ${action.displayName}")
            startActivity(
                Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            Log.i(TAG, "startActivity() returned; waiting for Settings accessibility events")
        } catch (e: Exception) {
            Log.e(TAG, "Background launch failed; use notification action as fallback", e)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || closingSettings) return

        val action = getPendingAction() ?: return
        if (!isRequestActive(action)) return
        val target = getRequestedTarget(action) ?: run {
            rejectInvalidRequest(action, "Missing or invalid selected-device snapshot")
            return
        }
        if (event.packageName?.toString() != SETTINGS_PACKAGE) return

        val root = rootInActiveWindow ?: return
        val pairedList = root.findAccessibilityNodeInfosByViewId(PAIRED_LIST_ID).orEmpty()

        // STEP 1: Find exactly one paired-list entry matching the snapshotted target name.
        if (pairedList.isNotEmpty()) {
            if (openingDetails) return

            val detailButtons = root.findAccessibilityNodeInfosByViewId(DEVICE_DETAILS_ID).orEmpty()
            val matchingButtons = detailButtons.filter {
                containsTargetDeviceName(
                    it.contentDescription?.toString(),
                    target.name
                )
            }

            if (matchingButtons.size != 1) {
                Log.w(
                    TAG,
                    if (matchingButtons.isEmpty()) {
                        "Selected device not found in paired list: ${target.name} (${target.address})"
                    } else {
                        "Multiple paired devices share selected name '${target.name}'; refusing ambiguous action"
                    }
                )
                return
            }

            val targetButton = matchingButtons.single()
            Log.d(
                TAG,
                "Selected device found: ${targetButton.contentDescription}; address=${target.address}"
            )
            openingDetails = true

            val clicked = targetButton.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            Log.d(TAG, "Open details result: $clicked")
            if (!clicked) openingDetails = false
            return
        }

        // STEP 2: Verify that the current screen is the selected device's details.
        val titleNode = root.findAccessibilityNodeInfosByViewId(HEADER_TITLE_ID)
            .orEmpty()
            .firstOrNull()

        if (!openingDetails) {
            // Also support Settings already being on the selected device's details page.
            if (!isTargetDeviceName(titleNode?.text?.toString(), target.name)) return
            openingDetails = true
        }

        val deviceName = titleNode?.text?.toString()
        if (!isTargetDeviceName(deviceName, target.name)) {
            Log.w(
                TAG,
                "Safety check failed: expected ${target.name} (${target.address}), found '$deviceName'"
            )
            return
        }

        Log.d(TAG, "Selected target verified: $deviceName (${target.address})")

        // Samsung uses the same resource ID for Connect and Disconnect.
        // The visible label must be verified before any click.
        val actionButton = root.findAccessibilityNodeInfosByViewId(CONNECT_BUTTON_ID)
            .orEmpty()
            .firstOrNull()

        if (actionButton == null) {
            Log.w(TAG, "Connect/Disconnect button not found")
            return
        }

        val buttonLabel = normalize(
            actionButton.contentDescription?.toString()
                ?.takeIf { it.isNotBlank() }
                ?: actionButton.text?.toString()
        )

        if (awaitingConfirmationAction == action) {
            verifyActionConfirmation(
                action = action,
                requestAt = preferences.getLong(action.requestedAtKey, 0L),
                submittedAt = actionSubmittedAt
            )
            return
        }

        when (action) {
            PendingAction.CONNECT ->
                handleConnectAction(action, actionButton, buttonLabel, target.name)

            PendingAction.DISCONNECT ->
                handleDisconnectAction(action, actionButton, buttonLabel, target.name)
        }
    }

    private fun handleConnectAction(
        action: PendingAction,
        button: AccessibilityNodeInfo,
        buttonLabel: String,
        deviceName: String
    ) {
        when {
            isConnectLabel(buttonLabel) -> {
                clickVerifiedButton(action, button, buttonLabel)
            }

            isDisconnectLabel(buttonLabel) -> {
                Log.i(TAG, "$deviceName is already connected; no Connect click needed")
                completeRequest(
                    action,
                    "Device already connected",
                    closeSettings = true
                )
            }

            else -> {
                Log.w(TAG, "Connect safety check failed: button='$buttonLabel'")
            }
        }
    }

    private fun handleDisconnectAction(
        action: PendingAction,
        button: AccessibilityNodeInfo,
        buttonLabel: String,
        deviceName: String
    ) {
        when {
            isDisconnectLabel(buttonLabel) -> {
                clickVerifiedButton(action, button, buttonLabel)
            }

            isConnectLabel(buttonLabel) -> {
                Log.i(TAG, "$deviceName is already disconnected; no Disconnect click needed")
                completeRequest(
                    action,
                    "Device already disconnected",
                    closeSettings = true
                )
            }

            else -> {
                Log.w(TAG, "Disconnect safety check failed: button='$buttonLabel'")
            }
        }
    }

    private fun clickVerifiedButton(
        action: PendingAction,
        button: AccessibilityNodeInfo,
        buttonLabel: String
    ) {
        if (!button.isEnabled || !button.isClickable) {
            Log.w(TAG, "${action.displayName} button is not enabled/clickable")
            return
        }

        Log.d(TAG, "${action.displayName} button verified: $buttonLabel")
        val clicked = button.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        Log.d(TAG, "${action.displayName} click result: $clicked")

        if (clicked) {
            awaitingConfirmationAction = action
            actionSubmittedAt = System.currentTimeMillis()
            actionConfirmationTimedOut = false

            Log.i(
                TAG,
                "${action.displayName} click submitted; waiting for Bluetooth Settings to confirm the new state"
            )

            scheduleActionConfirmation(
                action = action,
                requestAt = preferences.getLong(action.requestedAtKey, 0L),
                submittedAt = actionSubmittedAt
            )
        }
    }

    private fun scheduleActionConfirmation(
        action: PendingAction,
        requestAt: Long,
        submittedAt: Long
    ) {
        confirmationRunnable?.let { mainHandler.removeCallbacks(it) }

        val runnable = Runnable {
            verifyActionConfirmation(
                action = action,
                requestAt = requestAt,
                submittedAt = submittedAt
            )
        }

        confirmationRunnable = runnable
        mainHandler.postDelayed(runnable, CONFIRMATION_POLL_INTERVAL_MS)
    }

    private fun verifyActionConfirmation(
        action: PendingAction,
        requestAt: Long,
        submittedAt: Long
    ) {
        if (awaitingConfirmationAction != action || actionConfirmationTimedOut) return

        if (!isRequestActive(action)) {
            awaitingConfirmationAction = null
            confirmationRunnable = null
            return
        }

        if (requestAt <= 0L ||
            requestAt != preferences.getLong(action.requestedAtKey, 0L)
        ) {
            awaitingConfirmationAction = null
            confirmationRunnable = null
            return
        }

        val target = getRequestedTarget(action) ?: run {
            rejectInvalidRequest(action, "Selected-device snapshot disappeared during confirmation")
            return
        }

        val root = rootInActiveWindow
        val title = root
            ?.findAccessibilityNodeInfosByViewId(HEADER_TITLE_ID)
            .orEmpty()
            .firstOrNull()
            ?.text
            ?.toString()

        val button = root
            ?.findAccessibilityNodeInfosByViewId(CONNECT_BUTTON_ID)
            .orEmpty()
            .firstOrNull()

        val buttonLabel = normalize(
            button?.contentDescription?.toString()
                ?.takeIf { it.isNotBlank() }
                ?: button?.text?.toString()
        )

        val targetVerified = isTargetDeviceName(title, target.name)
        val desiredStateVisible = when (action) {
            PendingAction.CONNECT -> isDisconnectLabel(buttonLabel)
            PendingAction.DISCONNECT -> isConnectLabel(buttonLabel)
        }

        if (targetVerified && desiredStateVisible) {
            completeRequest(
                action,
                "${action.displayName} confirmed by Bluetooth Settings",
                closeSettings = true
            )
            return
        }

        val elapsed = System.currentTimeMillis() - submittedAt
        if (elapsed >= ACTION_CONFIRMATION_TIMEOUT_MS) {
            confirmationRunnable = null
            actionConfirmationTimedOut = true
            Log.w(
                TAG,
                "${action.displayName} was submitted but Settings did not confirm the new state within ${ACTION_CONFIRMATION_TIMEOUT_MS}ms; leaving Settings open for manual inspection"
            )
            return
        }

        scheduleActionConfirmation(action, requestAt, submittedAt)
    }

    private fun completeRequest(
        action: PendingAction,
        message: String,
        closeSettings: Boolean = false
    ) {
        confirmationRunnable?.let { mainHandler.removeCallbacks(it) }
        confirmationRunnable = null
        awaitingConfirmationAction = null
        actionSubmittedAt = 0L
        actionConfirmationTimedOut = false

        preferences.edit()
            .putBoolean(action.requestKey, false)
            .remove(KEY_TARGET_DEVICE_NAME)
            .remove(KEY_TARGET_DEVICE_ADDRESS)
            .apply()

        openingDetails = false
        Log.i(TAG, message)

        if (closeSettings) {
            mainHandler.postDelayed(
                { closeBluetoothSettings() },
                CLOSE_SETTINGS_STEP_DELAY_MS
            )
        }
    }

    /**
     * Leave Android Settings only after the target device's details page
     * confirms the requested state. Back is preferred so Android returns
     * to the app/screen that was underneath Settings. HOME is a last resort
     * if Settings remains foreground after several Back actions.
     */
    private fun closeBluetoothSettings() {
        closingSettings = true
        closeSettingsAttempts = 0
        closeSettingsNullPolls = 0
        closeBluetoothSettingsStep()
    }

    private fun closeBluetoothSettingsStep() {
        val root = rootInActiveWindow
        val foregroundPackage = root?.packageName?.toString()

        // Window transitions can briefly expose no accessibility root.
        // Wait briefly instead of assuming Settings has already closed.
        if (root == null) {
            closeSettingsNullPolls++

            if (closeSettingsNullPolls <= 4) {
                mainHandler.postDelayed(
                    { closeBluetoothSettingsStep() },
                    CLOSE_SETTINGS_STEP_DELAY_MS
                )
            } else {
                closingSettings = false
                Log.w(TAG, "No active accessibility window after Back; stopping close routine")
            }
            return
        }

        closeSettingsNullPolls = 0

        if (foregroundPackage != SETTINGS_PACKAGE) {
            closingSettings = false
            Log.i(TAG, "Bluetooth Settings is no longer foreground; close workflow complete")
            return
        }

        if (closeSettingsAttempts < MAX_BACK_STEPS) {
            closeSettingsAttempts++

            val sent = performGlobalAction(GLOBAL_ACTION_BACK)
            Log.d(
                TAG,
                "Closing Bluetooth Settings with Back (${closeSettingsAttempts}/$MAX_BACK_STEPS), result=$sent"
            )

            if (sent) {
                mainHandler.postDelayed(
                    { closeBluetoothSettingsStep() },
                    CLOSE_SETTINGS_STEP_DELAY_MS
                )
                return
            }
        }

        Log.w(TAG, "Back did not leave Bluetooth Settings; falling back to Home")
        val homeSent = performGlobalAction(GLOBAL_ACTION_HOME)
        closingSettings = false
        Log.i(TAG, "Bluetooth Settings dismissed via Home, result=$homeSent")
    }

    private fun getPendingAction(
        prefs: SharedPreferences = preferences
    ): PendingAction? {
        val now = System.currentTimeMillis()

        val pending = PendingAction.values().mapNotNull { action ->
            if (!prefs.getBoolean(action.requestKey, false)) {
                null
            } else {
                val requestedAt = prefs.getLong(action.requestedAtKey, 0L)
                val expired = requestedAt <= 0L || now - requestedAt > action.timeoutMs

                if (expired) {
                    prefs.edit()
                        .putBoolean(action.requestKey, false)
                        .remove(KEY_TARGET_DEVICE_NAME)
                        .remove(KEY_TARGET_DEVICE_ADDRESS)
                        .apply()
                    Log.w(TAG, "${action.displayName} request expired")
                    null
                } else {
                    action to requestedAt
                }
            }
        }

        // Requests are normally mutually exclusive. If both remain set, honor the newest.
        return pending.maxByOrNull { it.second }?.first
    }

    private fun isRequestActive(action: PendingAction): Boolean {
        if (!preferences.getBoolean(action.requestKey, false)) return false

        val requestedAt = preferences.getLong(action.requestedAtKey, 0L)
        val expired = requestedAt <= 0L ||
            System.currentTimeMillis() - requestedAt > action.timeoutMs

        if (expired) {
            preferences.edit()
                .putBoolean(action.requestKey, false)
                .remove(KEY_TARGET_DEVICE_NAME)
                .remove(KEY_TARGET_DEVICE_ADDRESS)
                .apply()
            openingDetails = false
            Log.w(TAG, "${action.displayName} request expired")
            return false
        }

        return true
    }

    private fun isConnectLabel(value: String): Boolean {
        return value.equals("Kết nối", ignoreCase = true) ||
            value.equals("Connect", ignoreCase = true)
    }

    private fun isDisconnectLabel(value: String): Boolean {
        return value.equals("Ngắt kết nối", ignoreCase = true) ||
            value.equals("Disconnect", ignoreCase = true)
    }

    private fun normalize(value: String?): String {
        return value.orEmpty()
            .replace(Regex("[\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069]"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun getRequestedTarget(action: PendingAction): RequestedTarget? {
        val name = preferences.getString(KEY_TARGET_DEVICE_NAME, null)
            ?.let(::normalize)
            ?.takeIf { it.isNotBlank() }
            ?: return null

        val address = preferences.getString(KEY_TARGET_DEVICE_ADDRESS, null)
            ?.trim()
            ?.takeIf { BluetoothAdapter.checkBluetoothAddress(it) }
            ?: return null

        return RequestedTarget(name, address)
    }

    private fun rejectInvalidRequest(action: PendingAction, reason: String) {
        preferences.edit()
            .putBoolean(action.requestKey, false)
            .remove(KEY_TARGET_DEVICE_NAME)
            .remove(KEY_TARGET_DEVICE_ADDRESS)
            .apply()

        openingDetails = false
        awaitingConfirmationAction = null
        confirmationRunnable?.let { mainHandler.removeCallbacks(it) }
        confirmationRunnable = null
        Log.e(TAG, "${action.displayName} request rejected: $reason")
    }

    private fun targetNameAliases(name: String): Set<String> {
        val normalized = normalize(name)
        val aliases = linkedSetOf(normalized)

        if (normalized.startsWith("LE_", ignoreCase = true)) {
            aliases += normalized.substring(3)
        } else {
            aliases += "LE_$normalized"
        }

        return aliases.filter { it.isNotBlank() }.toSet()
    }

    private fun isTargetDeviceName(value: String?, targetName: String): Boolean {
        val actual = normalize(value)
        return targetNameAliases(targetName).any { alias ->
            actual.equals(alias, ignoreCase = true)
        }
    }

    private fun containsTargetDeviceName(value: String?, targetName: String): Boolean {
        val actual = normalize(value)
        return targetNameAliases(targetName).any { alias ->
            val pattern = "(?<![\\p{L}\\p{N}])${Regex.escape(alias)}(?![\\p{L}\\p{N}])"
            Regex(pattern, RegexOption.IGNORE_CASE).containsMatchIn(actual)
        }
    }

    override fun onInterrupt() {
        Log.d(TAG, "Accessibility Service interrupted")
    }

    override fun onDestroy() {
        preferences.unregisterOnSharedPreferenceChangeListener(requestListener)
        confirmationRunnable?.let { mainHandler.removeCallbacks(it) }
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
