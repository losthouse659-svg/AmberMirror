package com.lokas.ambermirror.stream

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.util.Log
import android.view.Surface
import com.lokas.ambermirror.net.MirrorProtocol
import com.lokas.ambermirror.net.StreamPreset
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

class ScreenCaptureEncoder(
    private val mediaProjection: MediaProjection,
    private val rawScreenWidth: Int,
    private val rawScreenHeight: Int,
    private val screenDpi: Int,
    private val preset: StreamPreset,
    private val onPacket: (type: Byte, width: Int, height: Int, ptsUs: Long, payload: ByteArray) -> Unit,
    private val onStatsUpdate: (fps: Int, mbps: Float) -> Unit
) {
    companion object {
        private const val TAG = "ScreenCaptureEncoder"
        private const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC
    }

    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var virtualDisplay: VirtualDisplay? = null
    private val running = AtomicBoolean(false)
    private var drainThread: Thread? = null

    @Volatile
    var cachedConfigPacket: ByteArray? = null
        private set

    var encodedWidth: Int = 1280
        private set
    var encodedHeight: Int = 720
        private set

    fun start() {
        if (!running.compareAndSet(false, true)) return

        computeAlignedDimensions()
        val encoder = createConfiguredEncoder(encodedWidth, encodedHeight)
        codec = encoder
        inputSurface = encoder.createInputSurface()
        encoder.start()

        virtualDisplay = mediaProjection.createVirtualDisplay(
            "AmberMirror120",
            encodedWidth,
            encodedHeight,
            screenDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            inputSurface,
            null,
            null
        )

        drainThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
            drainLoop(encoder)
        }, "AmberEncoderDrain").apply { start() }
    }

    fun requestKeyFrame() {
        try {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            codec?.setParameters(params)
        } catch (_: Throwable) {
        }
    }

    fun stop() {
        running.set(false)
        try {
            drainThread?.join(500)
        } catch (_: Throwable) {
        }
        try {
            virtualDisplay?.release()
        } catch (_: Throwable) {
        }
        try {
            codec?.stop()
            codec?.release()
        } catch (_: Throwable) {
        }
        try {
            inputSurface?.release()
        } catch (_: Throwable) {
        }
        virtualDisplay = null
        codec = null
        inputSurface = null
    }

    private fun computeAlignedDimensions() {
        val longEdge = maxOf(rawScreenWidth, rawScreenHeight).coerceAtLeast(1)
        val scale = minOf(1.0, preset.maxLongEdge.toDouble() / longEdge.toDouble())
        val w = ((rawScreenWidth * scale) / 16.0).roundToInt() * 16
        val h = ((rawScreenHeight * scale) / 16.0).roundToInt() * 16
        encodedWidth = w.coerceAtLeast(320)
        encodedHeight = h.coerceAtLeast(320)
    }

    private fun createConfiguredEncoder(width: Int, height: Int): MediaCodec {
        val format = MediaFormat.createVideoFormat(MIME, width, height).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            setInteger(MediaFormat.KEY_BIT_RATE, preset.bitrateMbps * 1_000_000)
            setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
            )
            setInteger(MediaFormat.KEY_FRAME_RATE, preset.targetFps)
            setInteger(MediaFormat.KEY_CAPTURE_RATE, preset.targetFps)
            setInteger(MediaFormat.KEY_OPERATING_RATE, preset.targetFps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(
                MediaFormat.KEY_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
            )
            setInteger(
                MediaFormat.KEY_LEVEL,
                MediaCodecInfo.CodecProfileLevel.AVCLevel42
            )
            setLong(
                MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER,
                1_000_000L / preset.targetFps.coerceAtLeast(30)
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
        }

        val encoder = MediaCodec.createEncoderByType(MIME)
        try {
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (t: Throwable) {
            Log.w(TAG, "High-spec 120Hz CBR format rejected, falling back", t)
            val fallback = MediaFormat.createVideoFormat(MIME, width, height).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                setInteger(MediaFormat.KEY_BIT_RATE, preset.bitrateMbps * 1_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, preset.targetFps)
                setInteger(MediaFormat.KEY_OPERATING_RATE, preset.targetFps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            }
            encoder.configure(fallback, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        return encoder
    }

    private fun drainLoop(encoder: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var frameCount = 0
        var bytesAccum = 0L
        var lastStatsMs = System.currentTimeMillis()

        while (running.get()) {
            val outIndex = try {
                encoder.dequeueOutputBuffer(info, 8_000)
            } catch (_: Throwable) {
                break
            }

            if (outIndex >= 0) {
                val buf = encoder.getOutputBuffer(outIndex)
                if (buf != null && info.size > 0) {
                    val data = ByteArray(info.size)
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    buf.get(data)

                    val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

                    val type = when {
                        isConfig -> {
                            cachedConfigPacket = data
                            MirrorProtocol.PACKET_VIDEO_CONFIG
                        }
                        isKey -> MirrorProtocol.PACKET_VIDEO_KEYFRAME
                        else -> MirrorProtocol.PACKET_VIDEO_DELTA
                    }

                    val nowUs = System.nanoTime() / 1000L
                    onPacket(type, encodedWidth, encodedHeight, nowUs, data)

                    if (!isConfig) {
                        frameCount++
                        bytesAccum += data.size
                    }
                }
                encoder.releaseOutputBuffer(outIndex, false)
            }

            val now = System.currentTimeMillis()
            val elapsed = now - lastStatsMs
            if (elapsed >= 1000L) {
                val fps = ((frameCount * 1000f) / elapsed).roundToInt()
                val mbps = (bytesAccum * 8f) / (elapsed * 1000f)
                onStatsUpdate(fps, mbps)
                frameCount = 0
                bytesAccum = 0L
                lastStatsMs = now
            }
        }
    }
}
