package com.lokas.ambermirror.stream

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import com.lokas.ambermirror.net.MirrorProtocol
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

class ScreenStreamDecoder(
    private val outputSurface: Surface
) {
    companion object {
        private const val TAG = "ScreenStreamDecoder"
        private const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC
    }

    private var codec: MediaCodec? = null
    private var configuredWidth = 0
    private var configuredHeight = 0
    private val released = AtomicBoolean(false)
    private val codecLock = Any()

    init {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                outputSurface.setFrameRate(
                    120f,
                    Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                    Surface.CHANGE_FRAME_RATE_ALWAYS
                )
            } catch (_: Throwable) {
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                outputSurface.setFrameRate(
                    120f,
                    Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE
                )
            } catch (_: Throwable) {
            }
        }
    }

    fun feedPacket(type: Byte, width: Int, height: Int, ptsUs: Long, payload: ByteArray) {
        synchronized(codecLock) {
            if (released.get()) return

            if (type == MirrorProtocol.PACKET_VIDEO_CONFIG ||
                codec == null ||
                width != configuredWidth ||
                height != configuredHeight
            ) {
                if (width > 0 && height > 0 && (codec == null || width != configuredWidth || height != configuredHeight)) {
                    reconfigure(width, height, if (type == MirrorProtocol.PACKET_VIDEO_CONFIG) payload else null)
                    if (type == MirrorProtocol.PACKET_VIDEO_CONFIG) return
                }
            }

            val dec = codec ?: return
            try {
                val inIdx = dec.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    val inBuf = dec.getInputBuffer(inIdx)
                    inBuf?.clear()
                    inBuf?.put(payload)
                    val flags = when (type) {
                        MirrorProtocol.PACKET_VIDEO_CONFIG -> MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                        MirrorProtocol.PACKET_VIDEO_KEYFRAME -> MediaCodec.BUFFER_FLAG_KEY_FRAME
                        else -> 0
                    }
                    dec.queueInputBuffer(inIdx, 0, payload.size, ptsUs, flags)
                }

                // Drain all decoded frames and render ONLY the latest one to eliminate queue lag
                val info = MediaCodec.BufferInfo()
                var latestIdx = -1
                var outIdx = dec.dequeueOutputBuffer(info, 0)
                while (outIdx >= 0) {
                    if (latestIdx >= 0) {
                        dec.releaseOutputBuffer(latestIdx, false)
                    }
                    latestIdx = outIdx
                    outIdx = dec.dequeueOutputBuffer(info, 0)
                }
                if (latestIdx >= 0) {
                    dec.releaseOutputBuffer(latestIdx, true)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Decode frame error", t)
            }
        }
    }

    private fun reconfigure(width: Int, height: Int, csd0: ByteArray?) {
        releaseCodecOnly()
        configuredWidth = width
        configuredHeight = height

        val format = MediaFormat.createVideoFormat(MIME, width, height).apply {
            setInteger(MediaFormat.KEY_OPERATING_RATE, 120)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            if (csd0 != null) {
                setByteBuffer("csd-0", ByteBuffer.wrap(csd0))
            }
        }

        val dec = MediaCodec.createDecoderByType(MIME)
        try {
            dec.configure(format, outputSurface, null, 0)
        } catch (t: Throwable) {
            Log.w(TAG, "Low-latency decoder config fallback", t)
            val fallback = MediaFormat.createVideoFormat(MIME, width, height)
            if (csd0 != null) {
                fallback.setByteBuffer("csd-0", ByteBuffer.wrap(csd0))
            }
            dec.configure(fallback, outputSurface, null, 0)
        }
        dec.start()
        codec = dec
    }

    private fun releaseCodecOnly() {
        try {
            codec?.stop()
            codec?.release()
        } catch (_: Throwable) {
        }
        codec = null
    }

    fun release() {
        synchronized(codecLock) {
            if (released.compareAndSet(false, true)) {
                releaseCodecOnly()
            }
        }
    }
}
