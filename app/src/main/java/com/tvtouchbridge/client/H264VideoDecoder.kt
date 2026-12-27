package com.tvtouchbridge.client

import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import com.tvtouchbridge.protocol.Protocol
import java.nio.ByteBuffer

class H264VideoDecoder(private val surface: Surface) {

    private var decoder: MediaCodec? = null
    private var configuredWidth = 0
    private var configuredHeight = 0
    private var configBuffer: ByteArray? = null

    fun configure(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        if (decoder != null && configuredWidth == width && configuredHeight == height) return
        release()
        configuredWidth = width
        configuredHeight = height

        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                configBuffer?.let { setByteBuffer("csd-0", ByteBuffer.wrap(it)) }
            }
            val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec.configure(format, surface, null, 0)
            codec.start()
            decoder = codec
        } catch (_: Throwable) {
            release()
        }
    }

    fun decodeFrame(flags: Int, ptsUs: Long, data: ByteArray) {
        if ((flags and Protocol.FLAG_CODEC_CONFIG) != 0) {
            configBuffer = data
            if (decoder == null && configuredWidth > 0 && configuredHeight > 0) {
                configure(configuredWidth, configuredHeight)
            }
        }
        val codec = decoder ?: return
        try {
            val inIndex = codec.dequeueInputBuffer(10_000L)
            if (inIndex >= 0) {
                val inputBuffer = codec.getInputBuffer(inIndex) ?: return
                inputBuffer.clear()
                inputBuffer.put(data)
                val codecFlags = when {
                    (flags and Protocol.FLAG_CODEC_CONFIG) != 0 -> MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                    (flags and Protocol.FLAG_KEY_FRAME) != 0 -> MediaCodec.BUFFER_FLAG_KEY_FRAME
                    else -> 0
                }
                codec.queueInputBuffer(inIndex, 0, data.size, ptsUs, codecFlags)
            }

            val info = MediaCodec.BufferInfo()
            var outIndex = codec.dequeueOutputBuffer(info, 0L)
            while (outIndex >= 0) {
                codec.releaseOutputBuffer(outIndex, true)
                outIndex = codec.dequeueOutputBuffer(info, 0L)
            }
        } catch (_: Throwable) {
        }
    }

    fun release() {
        try {
            decoder?.stop()
            decoder?.release()
        } catch (_: Throwable) {
        }
        decoder = null
        configuredWidth = 0
        configuredHeight = 0
    }
}
