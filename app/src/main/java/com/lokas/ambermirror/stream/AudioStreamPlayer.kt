package com.lokas.ambermirror.stream

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.util.Log
import com.lokas.ambermirror.net.MirrorProtocol
import java.util.concurrent.atomic.AtomicBoolean

class AudioStreamPlayer {
    companion object {
        private const val TAG = "AudioStreamPlayer"
    }

    private var track: AudioTrack? = null
    private val released = AtomicBoolean(false)

    @Volatile
    private var muted = false

    init {
        try {
            val minBuf = AudioTrack.getMinBufferSize(
                MirrorProtocol.AUDIO_SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(3840 * 2)

            val builder = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(MirrorProtocol.AUDIO_SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            }

            track = builder.build().apply { play() }
        } catch (t: Throwable) {
            Log.e(TAG, "AudioTrack init failed", t)
        }
    }

    fun setMuted(mute: Boolean) {
        muted = mute
        try {
            track?.setVolume(if (mute) 0f else 1f)
        } catch (_: Throwable) {
        }
    }

    fun feedPcm(pcmData: ByteArray) {
        if (released.get() || muted || pcmData.isEmpty()) return
        try {
            track?.write(pcmData, 0, pcmData.size, AudioTrack.WRITE_NON_BLOCKING)
        } catch (_: Throwable) {
        }
    }

    fun release() {
        if (released.compareAndSet(false, true)) {
            try {
                track?.stop()
                track?.release()
            } catch (_: Throwable) {
            }
            track = null
        }
    }
}
