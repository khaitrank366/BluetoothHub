
package kira.solution.bluetoothhub.network

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import kira.solution.bluetoothhub.bluetooth.BluetoothActionRequestResult
import kira.solution.bluetoothhub.bluetooth.BluetoothDevicesResult
import kira.solution.bluetoothhub.bluetooth.BluetoothStatusResult
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class LanHttpServer(
    private val port: Int = 8765,
    private val onStatusChanged: (String) -> Unit = {},
    private val onDisconnectRequested:
        ((BluetoothActionRequestResult) -> Unit) -> Unit = { callback ->
        callback(
            BluetoothActionRequestResult(
                accepted = false,
                message = "Disconnect callback not configured",
                httpStatusCode = 503
            )
        )
    },
    private val onConnectRequested:
        ((BluetoothActionRequestResult) -> Unit) -> Unit = { callback ->
        callback(
            BluetoothActionRequestResult(
                accepted = false,
                message = "Connect callback not configured",
                httpStatusCode = 503
            )
        )
    },
    private val onBluetoothStatusRequested:
        ((BluetoothStatusResult) -> Unit) -> Unit = { callback ->
        callback(
            BluetoothStatusResult(
                available = false,
                error = "Bluetooth status callback not configured"
            )
        )
    },
    private val onBluetoothDevicesRequested:
        ((BluetoothDevicesResult) -> Unit) -> Unit = { callback ->
        callback(
            BluetoothDevicesResult(
                available = false,
                error = "Bluetooth devices callback not configured"
            )
        )
    },
    private val onDeviceDisconnectRequested:
        (String, (BluetoothActionRequestResult) -> Unit) -> Unit = { _, callback ->
        callback(
            BluetoothActionRequestResult(
                accepted = false,
                message = "Device disconnect callback not configured",
                httpStatusCode = 503
            )
        )
    },
    private val onDeviceConnectRequested:
        (String, (BluetoothActionRequestResult) -> Unit) -> Unit = { _, callback ->
        callback(
            BluetoothActionRequestResult(
                accepted = false,
                message = "Device connect callback not configured",
                httpStatusCode = 503
            )
        )
    }
) {

    private val mainHandler = Handler(Looper.getMainLooper())

    companion object {
        private const val TAG = "BluetoothHubHTTP"
    }

    @Volatile
    private var running = false

    @Volatile
    private var serverSocket: ServerSocket? = null

    private var serverThread: Thread? = null

    @Synchronized
    fun start() {

        if (running) {
            onStatusChanged("Already running")
            return
        }

        running = true

        serverThread = Thread({

            var socket: ServerSocket? = null
            var finalStatus = "STOPPED"

            try {

                socket = ServerSocket()
                socket.reuseAddress = true

                socket.bind(
                    InetSocketAddress("0.0.0.0", port)
                )

                serverSocket = socket
                finalStatus = "RUNNING"

                Log.d(TAG, "HTTP Server started on port $port")
                onStatusChanged("RUNNING - Port $port")

                while (running) {

                    val client = socket.accept()

                    client.use {
                        handleClient(it)
                    }
                }

            } catch (e: SocketException) {

                if (running) {
                    finalStatus = "ERROR: ${e.message}"
                    Log.e(TAG, "Socket error", e)
                }

            } catch (e: Exception) {

                finalStatus = "ERROR: ${e.message}"
                Log.e(TAG, "Server error", e)

            } finally {

                running = false
                serverSocket = null

                try {
                    socket?.close()
                } catch (_: Exception) {
                }

                if (finalStatus == "RUNNING") {
                    finalStatus = "STOPPED"
                }

                onStatusChanged(finalStatus)
                Log.d(TAG, "HTTP Server stopped")
            }

        }, "BluetoothHubHttpServer")

        serverThread?.isDaemon = true
        serverThread?.start()
    }

    @Synchronized
    fun stop() {

        running = false

        try {
            serverSocket?.close()
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping server", e)
        }
    }

    private fun handleClient(client: Socket) {

        client.soTimeout = 3000

        val reader = BufferedReader(
            InputStreamReader(
                client.getInputStream(),
                Charsets.UTF_8
            )
        )

        val requestLine = reader.readLine() ?: return

        Log.d(TAG, "Request: $requestLine")

        var headerCount = 0

        while (headerCount < 50) {

            val line = reader.readLine() ?: break

            if (line.isEmpty()) break

            headerCount++
        }

        val parts = requestLine.trim().split(
            Regex("\\s+"),
            limit = 3
        )

        val method = parts.getOrNull(0)?.uppercase()
        val path = parts.getOrNull(1)?.substringBefore("?")

        Log.d(TAG, "Request method: $method")
        Log.d(TAG, "Request path: $path")

        val deviceActionMatch = path?.let {
            Regex("^/api/v1/bluetooth/devices/([^/]+)/(connect|disconnect)$").matchEntire(it)
        }

        val (statusCode, statusText, body) = when {

            // Health
            method == "GET" && path == "/health" -> Triple(
                200,
                "OK",
                """{"app":"BluetoothHub","status":"running","device":"${Build.MODEL}","version":"0.5.0"}"""
            )

            // Paired Bluetooth audio devices and their current connection states.
            method == "GET" && path == "/api/v1/bluetooth/devices" ->
                getBluetoothDevicesResponse()

            // Address-targeted action. MAC address is resolved and validated by the service.
            method == "POST" && deviceActionMatch != null -> {
                val address = deviceActionMatch.groupValues[1]
                val action = deviceActionMatch.groupValues[2]
                getBluetoothActionResponse(action) { callback ->
                    if (action == "connect") {
                        onDeviceConnectRequested(address, callback)
                    } else {
                        onDeviceDisconnectRequested(address, callback)
                    }
                }
            }

            // Disconnect
            method == "POST" &&
                    path == "/api/v1/bluetooth/disconnect" -> {
                Log.d(TAG, "Remote disconnect request received")
                getBluetoothActionResponse("disconnect", onDisconnectRequested)
            }

            // Connect
            method == "POST" &&
                    path == "/api/v1/bluetooth/connect" -> {
                Log.d(TAG, "Remote connect request received")
                getBluetoothActionResponse("connect", onConnectRequested)
            }

            // Bluetooth Status
            method == "GET" &&
                    path == "/api/v1/bluetooth/status" -> {

                Log.d(TAG, "Bluetooth status requested")

                getBluetoothStatusResponse()
            }

            // Wrong HTTP method
            path == "/api/v1/bluetooth/devices" ||
                    deviceActionMatch != null ||
            path == "/api/v1/bluetooth/disconnect" ||
                    path == "/api/v1/bluetooth/connect" ||
                    path == "/api/v1/bluetooth/status" -> Triple(
                405,
                "Method Not Allowed",
                """{"error":"Method not allowed"}"""
            )

            else -> Triple(
                404,
                "Not Found",
                """{"error":"Endpoint not found"}"""
            )
        }

        val bodyBytes = body.toByteArray(Charsets.UTF_8)

        val responseHeaders = buildString {

            append("HTTP/1.1 $statusCode $statusText\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ${bodyBytes.size}\r\n")
            append("Connection: close\r\n")
            append("Cache-Control: no-store\r\n")
            append("\r\n")
        }

        val output = client.getOutputStream()

        output.write(
            responseHeaders.toByteArray(Charsets.UTF_8)
        )

        output.write(bodyBytes)
        output.flush()

        Log.d(TAG, "Response: $statusCode $statusText")
    }

    private fun getBluetoothActionResponse(
        action: String,
        onRequested: ((BluetoothActionRequestResult) -> Unit) -> Unit
    ): Triple<Int, String, String> {
        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<BluetoothActionRequestResult?>(null)
        val errorRef = AtomicReference<String?>(null)

        val posted = mainHandler.post {
            try {
                onRequested { result ->
                    resultRef.set(result)
                    latch.countDown()
                }
            } catch (e: Exception) {
                errorRef.set(e.message ?: "Unknown error")
                latch.countDown()
            }
        }

        if (!posted) {
            return Triple(
                503,
                "Service Unavailable",
                """{"error":"Unable to queue $action request"}"""
            )
        }

        val completed = try {
            latch.await(8, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }

        if (!completed) {
            Log.w(TAG, "$action request validation timed out")
            return Triple(
                504,
                "Gateway Timeout",
                """{"error":"Bluetooth action request validation timeout"}"""
            )
        }

        errorRef.get()?.let { error ->
            return Triple(
                503,
                "Service Unavailable",
                JSONObject().put("error", error).toString()
            )
        }

        val result = resultRef.get()
            ?: return Triple(
                503,
                "Service Unavailable",
                """{"error":"Bluetooth action returned no result"}"""
            )

        val statusText = when (result.httpStatusCode) {
            202 -> "Accepted"
            400 -> "Bad Request"
            409 -> "Conflict"
            503 -> "Service Unavailable"
            504 -> "Gateway Timeout"
            else -> "Error"
        }

        val json = JSONObject()
            .put("status", if (result.accepted) "accepted" else "rejected")
            .put("message", result.message)
            .put("selectedDeviceName", result.selectedDeviceName ?: JSONObject.NULL)
            .put("selectedDeviceAddress", result.selectedDeviceAddress ?: JSONObject.NULL)
            .put("deviceName", result.selectedDeviceName ?: JSONObject.NULL)
            .put("deviceAddress", result.selectedDeviceAddress ?: JSONObject.NULL)

        return Triple(
            result.httpStatusCode,
            statusText,
            json.toString()
        )
    }

    private fun getBluetoothDevicesResponse(): Triple<Int, String, String> {
        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<BluetoothDevicesResult?>(null)
        val errorRef = AtomicReference<String?>(null)

        val posted = mainHandler.post {
            try {
                onBluetoothDevicesRequested { result ->
                    resultRef.set(result)
                    latch.countDown()
                }
            } catch (e: Exception) {
                errorRef.set(e.message ?: "Unknown error")
                latch.countDown()
            }
        }

        if (!posted) {
            return Triple(
                503,
                "Service Unavailable",
                """{"error":"Unable to request Bluetooth devices"}"""
            )
        }

        val completed = try {
            latch.await(8, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }

        if (!completed) {
            return Triple(
                504,
                "Gateway Timeout",
                """{"error":"Bluetooth devices request timeout"}"""
            )
        }

        errorRef.get()?.let { error ->
            return Triple(
                503,
                "Service Unavailable",
                JSONObject().put("error", error).toString()
            )
        }

        val result = resultRef.get()
        if (result == null || !result.available) {
            return Triple(
                503,
                "Service Unavailable",
                JSONObject()
                    .put("available", false)
                    .put("error", result?.error ?: "Bluetooth unavailable")
                    .toString()
            )
        }

        val devicesJson = JSONArray()
        result.devices.forEach { device ->
            devicesJson.put(
                JSONObject()
                    .put("name", device.name)
                    .put("address", device.address)
                    .put("bonded", device.bondState == 12)
                    .put("bondState", device.bondStateLabel)
                    .put("a2dpConnected", device.isA2dpConnected)
                    .put("headsetConnected", device.isHeadsetConnected)
                    .put("connected", device.isConnected)
                    .put("isAudioDevice", device.isAudioDevice)
            )
        }

        val json = JSONObject()
            .put("available", true)
            .put("count", result.devices.size)
            .put("devices", devicesJson)

        return Triple(200, "OK", json.toString())
    }

    private fun getBluetoothStatusResponse():
            Triple<Int, String, String> {

        val latch = CountDownLatch(1)

        val resultRef =
            AtomicReference<BluetoothStatusResult?>(null)

        val errorRef =
            AtomicReference<String?>(null)

        val posted = mainHandler.post {

            try {

                onBluetoothStatusRequested { result ->

                    resultRef.set(result)
                    latch.countDown()
                }

            } catch (e: Exception) {

                errorRef.set(e.message ?: "Unknown error")
                latch.countDown()
            }
        }

        if (!posted) {
            return Triple(
                503,
                "Service Unavailable",
                """{"error":"Unable to request Bluetooth status"}"""
            )
        }

        val completed = try {
            latch.await(6, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }

        if (!completed) {

            Log.w(TAG, "Bluetooth status request timed out")

            return Triple(
                504,
                "Gateway Timeout",
                """{"error":"Bluetooth status timeout"}"""
            )
        }

        errorRef.get()?.let { error ->

            return Triple(
                503,
                "Service Unavailable",
                JSONObject()
                    .put("error", error)
                    .toString()
            )
        }

        val result = resultRef.get()

        if (result == null || !result.available) {

            return Triple(
                503,
                "Service Unavailable",
                JSONObject()
                    .put("available", false)
                    .put("selected", result?.selected ?: false)
                    .put("selectedDeviceName", result?.selectedDeviceName ?: JSONObject.NULL)
                    .put("selectedDeviceAddress", result?.selectedDeviceAddress ?: JSONObject.NULL)
                    .put(
                        "error",
                        result?.error ?: "Bluetooth unavailable"
                    )
                    .toString()
            )
        }

        val device = result.device

        val connected = device?.isConnected == true

        val deviceStatus = when {
            !result.selected -> "NO_SELECTION"
            device == null -> "NOT_FOUND"
            connected -> "CONNECTED"
            else -> "DISCONNECTED"
        }

        val json = JSONObject()
            .put("available", true)
            .put("selected", result.selected)
            .put("selectedDeviceName", result.selectedDeviceName ?: JSONObject.NULL)
            .put("selectedDeviceAddress", result.selectedDeviceAddress ?: JSONObject.NULL)
            .put("found", device != null)
            .put("device", device?.name ?: JSONObject.NULL)
            .put("address", device?.address ?: result.selectedDeviceAddress ?: JSONObject.NULL)
            .put("bonded", device?.bondState == 12)
            .put("bondState", device?.bondStateLabel ?: "NONE")
            .put(
                "a2dpConnected",
                device?.isA2dpConnected ?: false
            )
            .put(
                "headsetConnected",
                device?.isHeadsetConnected ?: false
            )
            .put("connected", connected)
            .put("status", deviceStatus)
            .put("error", result.error ?: JSONObject.NULL)

        Log.d(
            TAG,
            "Bluetooth status: $deviceStatus, " +
                    "A2DP=${device?.isA2dpConnected}, " +
                    "HEADSET=${device?.isHeadsetConnected}"
        )

        return Triple(
            200,
            "OK",
            json.toString()
        )
    }
}
