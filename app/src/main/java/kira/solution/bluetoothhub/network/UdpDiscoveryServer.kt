
package kira.solution.bluetoothhub.network

import android.os.Build
import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketException
import java.net.SocketTimeoutException

class UdpDiscoveryServer(
    private val discoveryPort: Int = 8766,
    private val httpPort: Int = 8765,
    private val onStatusChanged: (String) -> Unit = {}
) {

    companion object {
        private const val TAG = "BluetoothHubUDP"

        private const val DISCOVERY_REQUEST =
            "BLUETOOTHHUB_DISCOVER_V1"
    }

    @Volatile
    private var running = false

    @Volatile
    private var discoverySocket: DatagramSocket? = null

    private var serverThread: Thread? = null

    @Synchronized
    fun start() {

        if (running) return

        running = true

        serverThread = Thread({

            var socket: DatagramSocket? = null

            try {
                socket = DatagramSocket(null)
                socket.reuseAddress = true
                socket.bind(
                    InetSocketAddress(discoveryPort)
                )
                socket.soTimeout = 1000

                discoverySocket = socket

                Log.d(TAG, "UDP Discovery started on $discoveryPort")
                onStatusChanged("RUNNING - Port $discoveryPort")

                val buffer = ByteArray(1024)

                while (running) {

                    try {
                        val packet = DatagramPacket(
                            buffer,
                            buffer.size
                        )

                        socket.receive(packet)

                        val message = String(
                            packet.data,
                            packet.offset,
                            packet.length,
                            Charsets.UTF_8
                        ).trim()

                        Log.d(TAG, "Received: $message")

                        if (message == DISCOVERY_REQUEST) {
                            sendDiscoveryResponse(
                                socket,
                                packet
                            )
                        }

                    } catch (_: SocketTimeoutException) {
                        // Periodically check running state.
                    }
                }

            } catch (e: SocketException) {

                if (running) {
                    Log.e(TAG, "UDP Socket error", e)
                    onStatusChanged("ERROR: ${e.message}")
                }

            } catch (e: Exception) {

                Log.e(TAG, "UDP Server error", e)
                onStatusChanged("ERROR: ${e.message}")

            } finally {

                running = false
                discoverySocket = null

                try {
                    socket?.close()
                } catch (_: Exception) {
                }

                onStatusChanged("STOPPED")
                Log.d(TAG, "UDP Discovery stopped")
            }

        }, "BluetoothHubUdpDiscovery")

        serverThread?.isDaemon = true
        serverThread?.start()
    }

    private fun sendDiscoveryResponse(
        socket: DatagramSocket,
        request: DatagramPacket
    ) {

        val response = """
            BLUETOOTHHUB_HERE
            httpPort=$httpPort
            device=${Build.MODEL}
            version=0.5.0
        """.trimIndent()

        val responseBytes = response.toByteArray(
            Charsets.UTF_8
        )

        val responsePacket = DatagramPacket(
            responseBytes,
            responseBytes.size,
            request.address,
            request.port
        )

        socket.send(responsePacket)

        Log.d(
            TAG,
            "Discovery response sent to ${request.address.hostAddress}"
        )
    }

    @Synchronized
    fun stop() {

        running = false

        try {
            discoverySocket?.close()
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping UDP server", e)
        }
    }
}
