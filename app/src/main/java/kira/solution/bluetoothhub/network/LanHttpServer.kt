
package kira.solution.bluetoothhub.network

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import kira.solution.bluetoothhub.bluetooth.BluetoothStatusResult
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
    private val onDisconnectRequested: () -> Unit = {},
    private val onConnectRequested: () -> Unit = {},
    private val onBluetoothStatusRequested:
        ((BluetoothStatusResult) -> Unit) -> Unit = { callback ->
        callback(
            BluetoothStatusResult(
                available = false,
                error = "Bluetooth status callback not configured"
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

        val (statusCode, statusText, body) = when {

            // Health
            method == "GET" && path == "/health" -> Triple(
                200,
                "OK",
                """{"app":"BluetoothHub","status":"running","device":"${Build.MODEL}","version":"0.5.0"}"""
            )

            // Disconnect
            method == "POST" &&
                    path == "/api/v1/bluetooth/disconnect" -> {

                Log.d(TAG, "Remote disconnect request received")

                val queued = mainHandler.post {
                    try {
                        onDisconnectRequested()
                    } catch (e: Exception) {
                        Log.e(TAG, "Disconnect callback failed", e)
                    }
                }

                if (queued) {
                    Triple(
                        202,
                        "Accepted",
                        """{"status":"accepted","message":"Disconnect request queued"}"""
                    )
                } else {
                    Triple(
                        503,
                        "Service Unavailable",
                        """{"error":"Unable to queue request"}"""
                    )
                }
            }

            // Connect
            method == "POST" &&
                    path == "/api/v1/bluetooth/connect" -> {

                Log.d(TAG, "Remote connect request received")

                val queued = mainHandler.post {
                    try {
                        onConnectRequested()
                    } catch (e: Exception) {
                        Log.e(TAG, "Connect callback failed", e)
                    }
                }

                if (queued) {
                    Triple(
                        202,
                        "Accepted",
                        """{"status":"accepted","message":"Connect request queued; open Bluetooth Settings from the notification if needed"}"""
                    )
                } else {
                    Triple(
                        503,
                        "Service Unavailable",
                        """{"error":"Unable to queue request"}"""
                    )
                }
            }

            // Bluetooth Status
            method == "GET" &&
                    path == "/api/v1/bluetooth/status" -> {

                Log.d(TAG, "Bluetooth status requested")

                getBluetoothStatusResponse()
            }

            // Wrong HTTP method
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
            device == null -> "NOT_FOUND"
            connected -> "CONNECTED"
            else -> "DISCONNECTED"
        }

        val json = JSONObject()
            .put("available", true)
            .put("found", device != null)
            .put("device", device?.name ?: JSONObject.NULL)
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
