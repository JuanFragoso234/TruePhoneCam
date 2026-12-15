package com.phonecam.webcam

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Bundle
import android.util.Log
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Hardware-backed H.264 encoder, fed by a **camera Surface**.
 *
 * This mirrors what DroidCam's decompiled encoder does: the camera streams
 * straight into [MediaCodec.createInputSurface], so frames never touch the
 * CPU — no YUV conversion, no strided copies, no extra queue. The encoder
 * timestamps and paces itself from the surface.
 *
 * Output is a raw Annex-B elementary stream (00 00 00 01 start codes), which
 * is exactly what ffmpeg / Media Foundation / VLC all expect.
 */
class H264Encoder(
    private val width: Int,
    private val height: Int,
    private val frameRate: Int,
    private val bitRate: Int,
    private val onConfig: (ByteArray) -> Unit,
    private val onFrame: (ByteArray) -> Unit,
    /** Invoked once when the encoder cannot keep up (out-age stays high). */
    private val onOverloaded: (() -> Unit)? = null
) {

    companion object {
        private const val TAG = "H264Encoder"

        const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC

        /** Surface input — the camera produces the pixels directly. */
        const val COLOR_SURFACE = MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
    }

    private var codec: MediaCodec? = null

    /**
     * The camera renders into this surface. Owned by the codec — released in
     * [stop].
     */
    var inputSurface: android.view.Surface? = null
        private set

    @Volatile
    private var running = false

    private val configSent = AtomicBoolean(false)

    /** SPS/PPS in Annex-B form, or null while the codec has not reported it.
     *  Public so MainActivity can hand a retained config to the stream server. */
    @Volatile
    var config: ByteArray? = null
        private set

    /** Set when a sync frame (IDR) has been requested but not yet applied. */
    private val keyFrameRequested = AtomicBoolean(false)

    /** How many access units the encoder has produced. Diagnostics only. */
    @Volatile
    var encodedFrames: Long = 0
        private set

    /** Consecutive high-latency samples; 10 in a row = encoder overload. */
    private var overloadStrikes = 0
        private set

    /** How many keyframes (IDRs) the encoder has produced. Diagnostics only. */
    @Volatile
    var keyFrames: Long = 0
        private set

    /**
     * SPS/PPS rebuilt from the encoder's output format. Used as a fallback if
     * the codec never handed us csd-0/csd-1 (some devices report only
     * "csd-avc"): without SPS/PPS the PC cannot decode a single frame.
     */
    @Volatile
    var fallbackConfig: ByteArray? = null
        private set

    private var thread: Thread? = null

    fun start(): Boolean {
        return try {
            val format = MediaFormat.createVideoFormat(MIME, width, height).apply {
                // Surface input: the camera produces the pixels directly, the
                // encoder picks the colour layout itself.
                setInteger(MediaFormat.KEY_COLOR_FORMAT, COLOR_SURFACE)
                setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
                setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
                // A keyframe every second keeps the stream recoverable if the
                // network drops something.
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                // Same as DroidCam: with surface input a static scene would
                // otherwise stop producing frames entirely; this re-sends the
                // last frame after 100 ms of silence and keeps fps steady.
                setInteger("repeat-previous-frame-after", 100_000)
                // Encode ASAP rather than batching for efficiency.
                setInteger("priority", 0)
                if (android.os.Build.VERSION.SDK_INT >= 26) {
                    setInteger("latency", 0)
                }
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    setInteger("max-bframes", 0)
                }
                // API 30+: signal a zero-latency (no-reorder, no-batching)
                // stream. Some encoders only fully disable output delay with
                // this key even when max-bframes=0 is accepted.
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
                // Tell the codec to run at full speed (some SoCs throttle
                // when this is unset, queueing input surfaces = lag).
                setInteger(MediaFormat.KEY_OPERATING_RATE, frameRate)
            }

            val codec = MediaCodec.createEncoderByType(MIME)

            // Baseline profile (no B-frames) — tried first, plain format as
            // the fallback, exactly like DroidCam's configure/retry.
            try {
                format.setInteger(MediaFormat.KEY_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
                format.setInteger(MediaFormat.KEY_LEVEL,
                    MediaCodecInfo.CodecProfileLevel.AVCLevel52)
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (e: Exception) {
                Log.w(TAG, "Configure with Baseline profile failed, retrying plain", e)
                val plain = MediaFormat.createVideoFormat(MIME, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, COLOR_SURFACE)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                    setInteger("repeat-previous-frame-after", 100_000)
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                    if (android.os.Build.VERSION.SDK_INT >= 30) {
                        setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                    }
                    setInteger(MediaFormat.KEY_OPERATING_RATE, frameRate)
                }
                codec.configure(plain, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }

            val surface = codec.createInputSurface()
            codec.start()

            this.codec = codec
            this.inputSurface = surface
            this.running = true

            // Fresh codec: nothing from the previous instance is valid.
            config = null
            fallbackConfig = null
            encodedFrames = 0
            keyFrames = 0
            configSent.set(false)
            keyFrameRequested.set(false)

            thread = Thread({ drainLoop(codec) }, "PhoneCamH264").apply {
                isDaemon = true
                start()
            }
            Log.i(TAG, "H264 surface-input encoder started: ${width}x$height @ $frameRate, $bitRate bps")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Could not start H264 encoder", e)
            runCatching { inputSurface?.release() }
            inputSurface = null
            runCatching { codec?.release() }
            codec = null
            false
        }
    }

    fun stop() {
        running = false
        // Stop the worker first: releasing the codec while the drain loop is
        // still cycling through dequeue calls would throw IllegalStateException.
        runCatching { thread?.join(500) }
        thread = null
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        runCatching { inputSurface?.release() }
        inputSurface = null
    }

    /**
     * Ask the encoder to emit a keyframe (IDR) on the next frame.
     *
     * A client that connects mid-stream has missed the initial IDR, so it
     * cannot decode anything until the next keyframe arrives. With surface
     * input the request goes through setParameters — the correct channel.
     */
    fun requestKeyFrame() {
        keyFrameRequested.set(true)
        codec?.let { c ->
            try {
                c.setParameters(Bundle().apply {
                    putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                })
                keyFrameRequested.set(false)
            } catch (e: Exception) {
                Log.w(TAG, "requestSyncFrame failed", e)
            }
        }
    }

    // ---- internals -------------------------------------------------------------

    /**
     * Drains the encoder's output. With surface input there is no input side
     * to feed — the camera does that — so this loop only collects access
     * units and watches for the format change (SPS/PPS).
     */
    private fun drainLoop(codec: MediaCodec) {
        val bufferInfo = MediaCodec.BufferInfo()

        while (running) {
            val outIndex = try {
                codec.dequeueOutputBuffer(bufferInfo, 100_000)
            } catch (e: Exception) {
                Log.w(TAG, "dequeueOutputBuffer failed", e)
                MediaCodec.INFO_TRY_AGAIN_LATER
            }

            when {
                outIndex >= 0 -> {
                    try {
                        if (bufferInfo.size > 0) {
                            encodedFrames++
                            // Latency probe: surface-input PTS carries the
                            // camera frame's monotonic timestamp, so the age
                            // of the encoded access unit is the true
                            // queue+encode pipeline delay.
                            val ageMs = (java.lang.System.nanoTime() -
                                bufferInfo.presentationTimeUs * 1000) / 1_000_000.0
                            if (encodedFrames % 120L == 1L) {
                                Log.i(TAG, "ENCLAT out-age=%.1f ms (frame %d, %d bytes)".format(ageMs, encodedFrames, bufferInfo.size))
                            }
                            // Overload detector: the input queue only grows
                            // when the hardware cannot sustain the config,
                            // and a full queue is exactly the lag the user
                            // sees. 10 consecutive bad samples = real.
                            if (ageMs > 150.0) {
                                overloadStrikes++
                                if (overloadStrikes == 10) onOverloaded?.invoke()
                            } else {
                                overloadStrikes = 0
                            }
                            val buf = codec.getOutputBuffer(outIndex)
                            if (buf != null) {
                                val data = ByteArray(bufferInfo.size)
                                buf.position(bufferInfo.offset)
                                buf.limit(bufferInfo.offset + bufferInfo.size)
                                buf.get(data)
                                // SPS/PPS go out immediately in front of the
                                // keyframe: a decoder can only start there, and
                                // some codecs never report a separate config.
                                if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0) {
                                    val cfg = config
                                    if (cfg != null && cfg.isNotEmpty()) {
                                        val combined = ByteArray(cfg.size + data.size)
                                        System.arraycopy(cfg, 0, combined, 0, cfg.size)
                                        System.arraycopy(data, 0, combined, cfg.size, data.size)
                                        onFrame(combined)
                                    } else {
                                        Log.w(TAG, "Keyframe without SPS/PPS - no config available")
                                        onFrame(data)
                                    }
                                    keyFrames++
                                } else {
                                    onFrame(data)
                                }
                            }
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                    } catch (e: Exception) {
                        Log.w(TAG, "releaseOutputBuffer failed", e)
                    }
                }

                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    try {
                        val csd = codec.outputFormat
                        fallbackConfig = buildConfigFromFormat(csd)
                        val out = ByteArrayOutputStream()
                        appendNal(out, csd.getByteBuffer("csd-0"))
                        appendNal(out, csd.getByteBuffer("csd-1"))
                        val bytes = out.toByteArray()
                        val resolved = if (bytes.isNotEmpty()) bytes else fallbackConfig
                        if (resolved != null && resolved.isNotEmpty()) {
                            config = resolved
                            onConfig(resolved)
                            Log.i(TAG, "Codec config ready: ${resolved.size} bytes")
                        } else {
                            Log.w(TAG, "Codec reported no SPS/PPS")
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Could not read codec config", e)
                    }
                }
            }
        }
    }

    /**
     * Rebuilds the Annex-B SPS/PPS from an AVC output format. MediaCodec
     * exposes either csd-0 / csd-1 byte buffers, or a single "csd-avc" buffer
     * prefixed with 0x01.
     */
    private fun buildConfigFromFormat(csd: MediaFormat): ByteArray? {
        // Path 1: native avcC-style blob ("csd-avc").
        csd.getByteBuffer("csd-avc")?.let { buf ->
            val dup = buf.duplicate()
            val bytes = ByteArray(dup.remaining())
            dup.get(bytes)
            val cfg = parseAvcC(bytes)
            if (cfg != null) return cfg
        }

        // Path 2: csd-0 that still holds the avcC record instead of a NAL.
        csd.getByteBuffer("csd-0")?.let { buf ->
            val dup = buf.duplicate()
            val bytes = ByteArray(dup.remaining())
            dup.get(bytes)
            if (bytes.isNotEmpty() && bytes[0] == 1.toByte() && bytes.size >= 7) {
                return parseAvcC(bytes)
            }
        }
        return null
    }

    /** Turns an AVCDecoderConfigurationRecord into Annex-B SPS + PPS. */
    private fun parseAvcC(data: ByteArray): ByteArray? {
        if (data.size < 7 || data[0] != 1.toByte()) return null
        val out = ByteArrayOutputStream()
        var p = 5
        val numSps = data[p++].toInt() and 0x1F
        for (i in 0 until numSps) {
            if (p + 2 > data.size) return null
            val len = ((data[p].toInt() and 0xFF) shl 8) or (data[p + 1].toInt() and 0xFF)
            p += 2
            if (len <= 0 || p + len > data.size) return null
            out.write(byteArrayOf(0, 0, 0, 1.toByte()))
            out.write(data, p, len)
            p += len
        }
        if (p >= data.size) return null
        val numPps = data[p++].toInt() and 0xFF
        for (i in 0 until numPps) {
            if (p + 2 > data.size) return null
            val len = ((data[p].toInt() and 0xFF) shl 8) or (data[p + 1].toInt() and 0xFF)
            p += 2
            if (len <= 0 || p + len > data.size) return null
            out.write(byteArrayOf(0, 0, 0, 1.toByte()))
            out.write(data, p, len)
            p += len
        }
        val bytes = out.toByteArray()
        return if (bytes.isEmpty()) null else bytes
    }

    /** Appends one NAL, adding an Annex-B start code if it doesn't have one. */
    private fun appendNal(out: ByteArrayOutputStream, nal: java.nio.ByteBuffer?) {
        if (nal == null) return
        val dup = nal.duplicate()
        val bytes = ByteArray(dup.remaining())
        dup.get(bytes)
        if (bytes.isEmpty()) return

        val hasStartCode =
            (bytes.size >= 4 && bytes[0] == 0.toByte() && bytes[1] == 0.toByte() &&
                bytes[2] == 0.toByte() && bytes[3] == 1.toByte()) ||
                (bytes.size >= 3 && bytes[0] == 0.toByte() && bytes[1] == 0.toByte() &&
                    bytes[2] == 1.toByte())

        if (!hasStartCode) {
            out.write(0); out.write(0); out.write(0); out.write(1)
        }
        out.write(bytes)
    }
}
