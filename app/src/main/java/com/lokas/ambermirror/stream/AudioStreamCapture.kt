package com.lokas.ambermirror.stream

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Process
import android.util.Log
import com.lokas.ambermirror.net.MirrorProtocol
import java.util.concurrent.atomic.AtomicBoolean

class AudioStreamCapture(
    private val mediaProjection: MediaProjection,
    private val onAudioChunk: (ptsUs: Long, pcmData: ByteArray) -> Unit
) {
    companion object {
        private const val TAG = "AudioStreamCapture"
        private const val CHUNK_BYTES = 3840 // 20 ms @ 48 kHz stereo 16-bit
    }

    private val running = AtomicBoolean(false)
    private var audioRecord: AudioRecord? = null
    private var captureThread: Thread? = null

    @SuppressLint("MissingPermission")
    fun start() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (!running.compareAndSet(false, true)) return

        try {
            val config = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()

            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(MirrorProtocol.AUDIO_SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()

            val minBuf = AudioRecord.getMinBufferSize(
                MirrorProtocol.AUDIO_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(CHUNK_BYTES * 2)

            val recorder = AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(minBuf * 2)
                .setAudioPlaybackCaptureConfig(config)
                .build()

            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                Log.w(TAG, "AudioRecord failed to initialize")
                recorder.release()
                running.set(false)
                return
            }

            audioRecord = recorder
            recorder.startRecording()

            captureThread = Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                val buf = ByteArray(CHUNK_BYTES)
                while (running.get()) {
                    val read = recorder.read(buf, 0, buf.size, AudioRecord.READ_BLOCKING)
                    if (read > 0) {
                        val payload = if (read == buf.size) buf.copyOf() else buf.copyOf(read)
                        onAudioChunk(System.nanoTime() / 1000L, payload)
                    } else if (read < 0) {
                        break
                    }
                }
            }, "AmberAudioCapture").apply { start() }
        } catch (t: Throwable) {
            Log.w(TAG, "Audio capture unavailable (permission or OS restriction)", t)
            running.set(false)
        }
    }

    fun stop() {
        running.set(false)
        try {
            captureThread?.join(300)
        } catch (_: Throwable) {
        }
        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (_: Throwable) {
        }
        audioRecord = null
        captureThread = null
    }
}
