package com.tvtouchbridge.client

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack

class PcmAudioPlayer {

    private var track: AudioTrack? = null
    private var configuredRate = 0
    private var configuredChannels = 0

    @Volatile
    var muted: Boolean = false

    fun configure(sampleRate: Int, channels: Int) {
        if (sampleRate <= 0 || channels <= 0) return
        if (track != null && configuredRate == sampleRate && configuredChannels == channels) return
        release()
        configuredRate = sampleRate
        configuredChannels = channels

        val channelMask = if (channels == 1) {
            AudioFormat.CHANNEL_OUT_MONO
        } else {
            AudioFormat.CHANNEL_OUT_STEREO
        }
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            channelMask,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(channelMask)
            .build()

        track = try {
            AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
                .apply { play() }
        } catch (_: Throwable) {
            null
        }
    }

    fun write(data: ByteArray, size: Int) {
        if (muted || size <= 0) return
        val t = track ?: return
        try {
            t.write(data, 0, size, AudioTrack.WRITE_BLOCKING)
        } catch (_: Throwable) {
        }
    }

    fun release() {
        val t = track
        track = null
        configuredRate = 0
        configuredChannels = 0
        try {
            t?.pause()
            t?.flush()
            t?.stop()
        } catch (_: Throwable) {
        }
        try {
            t?.release()
        } catch (_: Throwable) {
        }
    }
}
