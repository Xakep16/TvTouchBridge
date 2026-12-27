package com.tvtouchbridge.server

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import androidx.annotation.RequiresApi
import com.tvtouchbridge.protocol.Protocol
import java.io.DataOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Захватывает системный аудиопоток ТВ (USAGE_MEDIA / USAGE_GAME) через MediaProjection
 * и отдаёт PCM 16-bit LE чанки. Требует Android 10+ и разрешение RECORD_AUDIO.
 * DRM-защищённое видео (например Кинопоиск/Netflix) блокируется системой Android.
 */
@RequiresApi(Build.VERSION_CODES.Q)
class AudioCaptureStreamer(
    private val mediaProjection: MediaProjection,
    private val onAudioChunk: (ByteArray, Int) -> Unit
) {
    private val running = AtomicBoolean(false)
    private var audioRecord: AudioRecord? = null
    private var workerThread: Thread? = null

    @Volatile
    var sampleRate: Int = DEFAULT_SAMPLE_RATE
        private set

    @Volatile
    var channels: Int = 2
        private set

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return true

        val captureConfig = try {
            AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .build()
        } catch (_: Throwable) {
            running.set(false)
            return false
        }

        val record = createAudioRecord(captureConfig, AudioFormat.CHANNEL_IN_STEREO, 2)
            ?: createAudioRecord(captureConfig, AudioFormat.CHANNEL_IN_MONO, 1)
        if (record == null) {
            running.set(false)
            return false
        }

        audioRecord = record
        return try {
            record.startRecording()
            val chunkSize = (sampleRate * channels * 2) / 50 // ~20 мс PCM 16-bit
            workerThread = Thread({
                val buffer = ByteArray(chunkSize)
                while (running.get()) {
                    val read = try {
                        record.read(buffer, 0, buffer.size)
                    } catch (_: Throwable) {
                        break
                    }
                    if (read > 0) {
                        onAudioChunk(buffer, read)
                    } else if (read < 0) {
                        break
                    }
                }
            }, "TvAudioCapture").apply { start() }
            true
        } catch (_: Throwable) {
            stop()
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(
        captureConfig: AudioPlaybackCaptureConfiguration,
        channelMask: Int,
        channelCount: Int
    ): AudioRecord? {
        val minBuf = AudioRecord.getMinBufferSize(
            DEFAULT_SAMPLE_RATE,
            channelMask,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return null
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(DEFAULT_SAMPLE_RATE)
            .setChannelMask(channelMask)
            .build()
        return try {
            val rec = AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(minBuf * 2)
                .setAudioPlaybackCaptureConfig(captureConfig)
                .build()
            if (rec.state == AudioRecord.STATE_INITIALIZED) {
                sampleRate = DEFAULT_SAMPLE_RATE
                channels = channelCount
                rec
            } else {
                rec.release()
                null
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun writeMetadata(out: DataOutputStream) {
        synchronized(out) {
            out.writeByte(Protocol.AUDIO_FRAME_META.toInt())
            out.writeInt(sampleRate)
            out.writeInt(channels)
            out.flush()
        }
    }

    fun stop() {
        running.set(false)
        val rec = audioRecord
        audioRecord = null
        try {
            rec?.stop()
        } catch (_: Throwable) {
        }
        try {
            workerThread?.join(300L)
        } catch (_: Throwable) {
        }
        workerThread = null
        try {
            rec?.release()
        } catch (_: Throwable) {
        }
    }

    companion object {
        const val DEFAULT_SAMPLE_RATE = 48_000
    }
}
