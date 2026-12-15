package com.phonecam.webcam

import android.util.Log
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Tiny HTTP server on the phone. It no longer carries video — the video goes
 * over the dedicated H.264 TCP port — but it still answers the status and
 * info queries the desktop app uses to discover the resolution and port.
 *
 * Dependency-free (no NanoHTTPD, OkHttp, …) so it works identically on every
 * Android 7+ device.
 */
class WebServer(
    private val port: Int,
    private val infoProvider: () -> ServerInfo,
    /**
     * Applies a mirror request from the desktop. The flip happens in the GL
     * pass, so it reaches the encoded stream; a desktop-only flip would change
     * just the local preview window. Returns the resulting state.
     */
    private val mirrorControl: (Boolean) -> Boolean = { it },
    private val mirrorState: () -> Boolean = { false }
) {

    data class ServerInfo(
        val state: String,
        val width: Int,
        val height: Int,
        val fps: Int,
        val videoPort: Int,
        val connectedClients: Int,
        val mirror: Boolean = false
    )

    private var serverSocket: ServerSocket? = null
    private val running = AtomicBoolean(false)
    private val clients = mutableSetOf<Socket>()
    private val clientsLock = Any()
    private var acceptThread: Thread? = null
    private val clientExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "PhoneCamHttpClient").apply { isDaemon = true }
    }

    fun start() {
        if (running.get()) return
        serverSocket = ServerSocket(port)
        running.set(true)
        acceptThread = Thread({
            Thread.currentThread().name = "PhoneCamHttpAccept"
            acceptLoop()
        }, "PhoneCamHttpAccept").apply { isDaemon = true; start() }
        Log.i(TAG, "Info server on $port")
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        synchronized(clientsLock) {
            clients.toList().forEach { runCatching { it.close() } }
            clients.clear()
        }
        clientExecutor.shutdownNow()
    }

    fun clientCount(): Int = synchronized(clientsLock) { clients.size }

    private fun acceptLoop() {
        while (running.get()) {
            val socket = try {
                serverSocket?.accept()
            } catch (e: SocketException) {
                break
            } catch (e: IOException) {
                break
            } ?: break

            synchronized(clientsLock) { clients.add(socket) }
            try {
                clientExecutor.submit { handleClient(socket) }
            } catch (e: Exception) {
                runCatching { socket.close() }
                synchronized(clientsLock) { clients.remove(socket) }
            }
        }
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 5000
            val input = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII))

            val requestLine = input.readLine() ?: return
            while (true) {
                val line = input.readLine() ?: return
                if (line.isEmpty()) break
            }

            val parts = requestLine.split(" ")
            val method = parts.getOrNull(0) ?: "GET"
            val fullPath = parts.getOrNull(1) ?: "/"
            val path = fullPath.substringBefore('?')
            val query = fullPath.substringAfter('?', "")

            when {
                method == "GET" && (path == "/" || path == "/index.html") -> sendIndex(socket)
                method == "GET" && path == "/info" -> sendInfo(socket)
                // Desktop "Mirror" switch: sets the phone's real flip, so the
                // picture the PC receives matches what the switch says.
                (method == "POST" || method == "GET") && path == "/mirror" -> {
                    val on = query.split('&')
                        .firstOrNull { it.startsWith("on=") }
                        ?.substringAfter('=')
                        ?.let { it == "1" || it.equals("true", true) }
                        ?: !mirrorState()
                    val now = mirrorControl(on)
                    sendJson(socket, """{"mirror":$now}""")
                }
                else -> sendNotFound(socket)
            }
        } catch (e: Exception) {
            Log.d(TAG, "Client handler ended: ${e.message}")
        } finally {
            synchronized(clientsLock) { clients.remove(socket) }
            runCatching { socket.close() }
        }
    }

    private fun sendIndex(socket: Socket) {
        val info = infoProvider()
        val html = """
            <!DOCTYPE html>
            <html><head>
            <meta charset="utf-8"/>
            <title>TruePhoneCam</title>
            <meta name="viewport" content="width=device-width,initial-scale=1"/>
            <style>
              body{font-family:-apple-system,Segoe UI,Roboto,sans-serif;background:#111;color:#eee;margin:0;padding:24px}
              h1{font-size:20px;margin:0 0 16px}
              table{border-collapse:collapse;font-size:14px}
              td{padding:4px 14px 4px 0}
              code{background:#222;padding:2px 6px;border-radius:4px}
              .muted{color:#888;font-size:12px;margin-top:20px}
            </style></head>
            <body>
              <h1>TruePhoneCam</h1>
              <table>
                <tr><td>State</td><td>${info.state}</td></tr>
                <tr><td>Resolution</td><td>${info.width} x ${info.height}</td></tr>
                <tr><td>Frame rate</td><td>${info.fps} fps</td></tr>
                <tr><td>Video port (H.264)</td><td><code>${info.videoPort}</code></td></tr>
                <tr><td>Connected PC clients</td><td>${info.connectedClients}</td></tr>
              </table>
              <div class="muted">
                The H.264 video stream is on TCP port ${info.videoPort}. Open the TruePhoneCam desktop app and point it at this device.
              </div>
            </body></html>
        """.trimIndent()

        val output = socket.getOutputStream()
        val body = html.toByteArray(StandardCharsets.UTF_8)
        output.write("HTTP/1.1 200 OK\r\n".toByteArray())
        output.write("Content-Type: text/html; charset=utf-8\r\n".toByteArray())
        output.write("Content-Length: ${body.size}\r\n".toByteArray())
        output.write("Connection: close\r\n\r\n".toByteArray())
        output.write(body)
        output.flush()
    }

    private fun sendInfo(socket: Socket) {
        val info = infoProvider()
        sendJson(
            socket,
            "{\"state\":\"${info.state}\"," +
                "\"width\":${info.width}," +
                "\"height\":${info.height}," +
                "\"fps\":${info.fps}," +
                "\"videoPort\":${info.videoPort}," +
                "\"clients\":${info.connectedClients}," +
                "\"mirror\":${mirrorState()}}"
        )
    }

    private fun sendJson(socket: Socket, json: String) {
        val output = socket.getOutputStream()
        val body = json.toByteArray(StandardCharsets.UTF_8)
        output.write("HTTP/1.1 200 OK\r\n".toByteArray())
        output.write("Content-Type: application/json\r\n".toByteArray())
        output.write("Content-Length: ${body.size}\r\n".toByteArray())
        output.write("Connection: close\r\n\r\n".toByteArray())
        output.write(body)
        output.flush()
    }

    private fun sendNotFound(socket: Socket) {
        val output = socket.getOutputStream()
        val body = "404 Not Found".toByteArray()
        output.write("HTTP/1.1 404 Not Found\r\n".toByteArray())
        output.write("Content-Type: text/plain; charset=utf-8\r\n".toByteArray())
        output.write("Content-Length: ${body.size}\r\n".toByteArray())
        output.write("Connection: close\r\n\r\n".toByteArray())
        output.write(body)
        output.flush()
    }

    companion object {
        private const val TAG = "WebServer"
    }
}
