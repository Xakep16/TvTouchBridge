package com.tvtouchbridge.server

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import com.tvtouchbridge.protocol.Protocol
import java.io.DataOutputStream
import java.util.concurrent.atomic.AtomicBoolean

class ScreenCaptureEncoder(
    private val mediaProjection: MediaProjection,
    private val displayWidth: Int,
    private val displayHeight: Int,
    private val densityDpi: Int,
    private val preset: Protocol.QualityPreset,
    private val onEncodedPacket: (flags: Int, ptsUs: Long, data: ByteArray) -> Unit,
    private val onStopped: (() -> Unit)? = null
) {
    private var encoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null
    private val running = AtomicBoolean(false)

    @Volatile
    var encodedWidth: Int = displayWidth
        private set

    @Volatile
    var encodedHeight: Int = displayHeight
        private set

    @Volatile
    private var lastCodecConfig: ByteArray? = null

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stop()
            onStopped?.invoke()
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return

        val (w, h) = computeScaledEvenSize(displayWidth, displayHeight, preset.maxHeight)
        encodedWidth = w
        encodedHeight = h

        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            setInteger(MediaFormat.KEY_BIT_RATE, preset.bitrateBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, preset.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            setInteger(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000)
            setInteger(MediaFormat.KEY_PRIORITY, 0) // real-time
        }

        val thread = HandlerThread("TvScreenEncoder").apply { start() }
        workerThread = thread
        val handler = Handler(thread.looper)
        workerHandler = handler

        mediaProjection.registerCallback(projectionCallback, handler)

        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        inputSurface = codec.createInputSurface()
        codec.start()
        encoder = codec

        virtualDisplay = mediaProjection.createVirtualDisplay(
            "TvTouchBridgeMirror",
            w,
            h,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            inputSurface,
            null,
            handler
        )

        handler.post { drainLoop(codec) }
    }

    private fun drainLoop(codec: MediaCodec) {
        val bufferInfo = MediaCodec.BufferInfo()
        while (running.get()) {
            val outIndex = try {
                codec.dequeueOutputBuffer(bufferInfo, 16_000L)
            } catch (_: Throwable) {
                break
            }
            when {
                outIndex >= 0 -> {
                    val outBuffer = codec.getOutputBuffer(outIndex)
                    if (outBuffer != null && bufferInfo.size > 0) {
                        outBuffer.position(bufferInfo.offset)
                        outBuffer.limit(bufferInfo.offset + bufferInfo.size)
                        val bytes = ByteArray(bufferInfo.size)
                        outBuffer.get(bytes)

                        var flags = 0
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                            flags = flags or Protocol.FLAG_CODEC_CONFIG
                            lastCodecConfig = bytes
                        }
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0) {
                            flags = flags or Protocol.FLAG_KEY_FRAME
                        }
                        onEncodedPacket(flags, bufferInfo.presentationTimeUs, bytes)
                    }
                    try {
                        codec.releaseOutputBuffer(outIndex, false)
                    } catch (_: Throwable) {
                        break
                    }
                }
                outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> Unit
            }
        }
    }

    fun requestKeyFrame() {
        val codec = encoder ?: return
        try {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            codec.setParameters(params)
        } catch (_: Throwable) {
        }
    }

    fun getCachedCodecConfig(): ByteArray? = lastCodecConfig

    fun writeMetadata(out: DataOutputStream) {
        synchronized(out) {
            out.writeByte(Protocol.VIDEO_FRAME_META.toInt())
            out.writeInt(encodedWidth)
            out.writeInt(encodedHeight)
            out.writeInt(preset.fps)
            out.flush()
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try {
            virtualDisplay?.release()
        } catch (_: Throwable) {
        }
        virtualDisplay = null

        try {
            mediaProjection.unregisterCallback(projectionCallback)
            mediaProjection.stop()
        } catch (_: Throwable) {
        }

        try {
            encoder?.stop()
            encoder?.release()
        } catch (_: Throwable) {
        }
        encoder = null

        try {
            inputSurface?.release()
        } catch (_: Throwable) {
        }
        inputSurface = null

        workerThread?.quitSafely()
        workerThread = null
        workerHandler = null
    }

    companion object {
        fun computeScaledEvenSize(srcW: Int, srcH: Int, maxHeight: Int): Pair<Int, Int> {
            val safeW = srcW.coerceAtLeast(320)
            val safeH = srcH.coerceAtLeast(240)
            val scale = if (safeH > maxHeight) maxHeight.toFloat() / safeH.toFloat() else 1f
            var outW = (safeW * scale).toInt()
            var outH = (safeH * scale).toInt()
            // H.264 требует чётные размеры (желательно кратные 16/2)
            outW = (outW and 1.inv()).coerceAtLeast(2)
            outH = (outH and 1.inv()).coerceAtLeast(2)
            return outW to outH
        }
    }
}
