package com.phonecam.webcam

import android.util.Log
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Serves the phone's H.264 elementary stream over TCP.
 *
 * The wire format is a raw Annex-B elementary stream: the codec config
 * (SPS/PPS) followed by access units, exactly as MediaCodec emits them. The
 * PC side pipes these bytes straight into ffmpeg (`-f h264`), which is the
 * same approach scrcpy uses for its video stream.
 *
 * The desktop client simply connects; no handshake or port negotiation is
 * needed beyond the TCP port itself.
 */
class VideoStreamServer(
    private val port: Int,
    /** Asks the encoder for an IDR so a new client can start decoding at once. */
    private val requestKeyFrame: () -> Unit = {}
) {

    companion object {
        private const val TAG = "VideoStreamServer"

        /**
         * Latency, not smoothness, is the goal for a webcam: every frame
         * queued here is delay a viewer sees. Two frames is the ceiling -
         * anything the network falls behind on is dropped, and the stream
         * recovers at the next keyframe (I-frame interval is 1 s).
         */
        private const val MAX_QUEUED_FRAMES = 2

        /**
         * Android's default TCP send buffer can hold *seconds* of video at
         * webcam bitrates, which shows up as exactly the lag this app exists
         * to remove. Keep it large enough to ride out a busy Wi-Fi moment,
         * small enough that a stalled client surfaces as dropped frames.
         */
        private const val SEND_BUFFER_BYTES = 32 * 1024
    }

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var writerThread: Thread? = null

    private val config = java.util.concurrent.atomic.AtomicReference<ByteArray?>(null)
    private val frames = ConcurrentLinkedQueue<ByteArray>()

    @Volatile
    private var clientOut: OutputStream? = null

    @Volatile
    var clientConnected: Boolean = false
        private set

    /**
     * Whether the current codec config has been sent to the client. Reset
     * whenever a new config arrives (e.g. the encoder was restarted).
     */
    @Volatile
    private var configSent = false

    @Volatile
    var framesSent: Long = 0
        private set

    @Volatile
    var lastError: String? = null
        private set

    /** True once SPS/PPS are available and at least one client is attached. */
    val isFlowing: Boolean
        get() = clientConnected && config.get() != null && !configSent

    /** True while a PC is attached (frames are worth encoding). */
    val hasClient: Boolean
        get() = clientConnected

    fun start(): Boolean {
        return try {
            serverSocket = ServerSocket(port)
            running.set(true)

            acceptThread = Thread({ acceptLoop() }, "PhoneCamVideoAccept").apply {
                isDaemon = true
                start()
            }
            writerThread = Thread({ writeLoop() }, "PhoneCamVideoWrite").apply {
                isDaemon = true
                start()
            }
            Log.i(TAG, "H264 stream server listening on $port")
            true
        } catch (e: Exception) {
            lastError = e.message
            Log.e(TAG, "Could not open video port $port", e)
            running.set(false)
            false
        }
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { clientOut?.let { it.close() } }
        clientOut = null
        clientConnected = false
        frames.clear()
    }

    /** Called by the encoder when SPS/PPS become available. */
    fun setConfig(bytes: ByteArray) {
        config.set(bytes)
        // Force the writer to send the new config before the next access unit.
        configSent = false
    }

    /** Called by the encoder for every encoded access unit. */
    fun offerFrame(bytes: ByteArray) {
        if (!running.get()) return
        frames.offer(bytes)
        // Bound the queue: if the client is slower than the encoder we would
        // rather drop old frames (the next keyframe recovers the stream) than
        // let latency grow without limit.
        while (frames.size > MAX_QUEUED_FRAMES) {
            frames.poll() ?: break
        }
    }

    /** How many frames are waiting to be written. Diagnostics only. */
    val queuedFrames: Int
        get() = frames.size

    private fun acceptLoop() {
        while (running.get()) {
            val socket = try {
                serverSocket?.accept()
            } catch (e: Exception) {
                break
            } ?: break

            try {
                socket.tcpNoDelay = true
                socket.setSoTimeout(0)
                socket.sendBufferSize = SEND_BUFFER_BYTES
                clientOut?.let { runCatching { it.close() } }
                frames.clear()   // drop stale frames from before this client
                clientOut = socket.getOutputStream()
                clientConnected = true
                // A fresh client has missed every earlier frame, so it cannot
                // decode until the next keyframe. Ask for one right away
                // instead of waiting for the periodic I-frame interval.
                runCatching { requestKeyFrame() }
                Log.i(TAG, "PC client connected: ${socket.remoteSocketAddress}")
            } catch (e: Exception) {
                lastError = e.message
                runCatching { socket.close() }
            }
        }
    }

    private fun writeLoop() {
        while (running.get()) {
            val out = clientOut
            if (out == null) {
                configSent = false
                Thread.sleep(50)
                continue
            }

            // The decoder needs SPS/PPS before any access unit.
            if (!configSent) {
                val cfg = config.get()
                if (cfg == null) {
                    // Nothing to send yet. The encoder now ships SPS/PPS in
                    // front of every keyframe as well, so the client is not
                    // left with an undecodable stream if this preamble is late.
                    Thread.sleep(20)
                    continue
                }
                try {
                    out.write(cfg)
                    out.flush()
                    configSent = true
                    Log.i(TAG, "Sent codec config (${cfg.size} bytes) to client")
                } catch (e: Exception) {
                    clientOut = null
                    clientConnected = false
                    continue
                }
            }

            val frame = frames.poll()
            if (frame == null) {
                Thread.sleep(2)
                continue
            }

            try {
                out.write(frame)
                out.flush()
                framesSent++
            } catch (e: Exception) {
                Log.d(TAG, "Client disconnected: ${e.message}")
                clientOut = null
                clientConnected = false
                frames.clear()
            }
        }
    }
}
