package com.zedgehost.camlink.encode

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Bundle
import android.util.Log
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Hardware H.264 encoder (MediaCodec, video/avc) in synchronous mode on its
 * own thread - deterministic, no async-callback / dequeueInputBuffer clash.
 *
 * Input: NV12 frames via [encodeFrame] (newest frame wins if the queue is
 * full - dropping is correct for a live webcam). Output: Annex B byte arrays
 * delivered to [onFrame] - each call is one complete access unit (one video
 * frame), already prefixed with 00 00 00 01 start codes. The SPS/PPS (codec
 * config) is delivered first via [onSpsPps] and re-sent before every
 * keyframe, so a client that connects mid-stream can start decoding at once.
 */
class H264Encoder(
    private val width: Int,
    private val height: Int,
    private val bitrateBps: Int = 4_000_000,
    private val frameRate: Int = 30,
    private val onSpsPps: (ByteArray) -> Unit,
    private val onFrame: (frame: ByteArray, isKeyFrame: Boolean, presentationTimeUs: Long) -> Unit
) {
    private data class PendingFrame(val data: ByteArray, val ptsUs: Long)

    private var codec: MediaCodec? = null
    @Volatile private var running = false
    @Volatile private var spsPps: ByteArray? = null
    private val pending = ArrayBlockingQueue<PendingFrame>(2)
    private var worker: Thread? = null

    fun start() {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar)
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
        format.setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2) // keyframe every 2 s
        format.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        this.codec = codec
        running = true
        worker = Thread(::encoderLoop, "CamLink-Encoder").apply { start() }
    }

    fun encodeFrame(nv12: ByteArray, presentationTimeUs: Long) {
        if (!running) return
        // Queue holds at most 2 frames; if full, drop the oldest, keep newest.
        if (!pending.offer(PendingFrame(nv12, presentationTimeUs))) {
            pending.poll()
            pending.offer(PendingFrame(nv12, presentationTimeUs))
        }
    }

    private fun encoderLoop() {
        val codec = this.codec ?: return
        val info = MediaCodec.BufferInfo()
        while (running) {
            try {
                val frame = pending.poll(10, TimeUnit.MILLISECONDS)
                if (frame != null) {
                    val index = codec.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        val buffer = codec.getInputBuffer(index)
                        if (buffer != null) {
                            buffer.clear()
                            buffer.put(frame.data)
                            codec.queueInputBuffer(index, 0, frame.data.size, frame.ptsUs, 0)
                        }
                    }
                }
                var outputIndex = codec.dequeueOutputBuffer(info, 0)
                while (outputIndex >= 0) {
                    handleOutput(codec, outputIndex, info)
                    outputIndex = codec.dequeueOutputBuffer(info, 0)
                }
            } catch (e: IllegalStateException) {
                Log.e(TAG, "Encoder loop stopped", e)
                break
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
    }

    private fun handleOutput(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
        try {
            val buffer = codec.getOutputBuffer(index) ?: return
            val bytes = ByteArray(info.size)
            buffer.get(bytes)
            val flags = info.flags
            if (flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                val annexB = avccToAnnexB(bytes)
                spsPps = annexB
                onSpsPps(annexB)
            } else if (info.size > 0) {
                val isKeyFrame = flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                val annexB = avccToAnnexB(bytes)
                if (isKeyFrame) {
                    spsPps?.let { config ->
                        onFrame(config + annexB, true, info.presentationTimeUs)
                        return
                    }
                }
                onFrame(annexB, isKeyFrame, info.presentationTimeUs)
            }
        } finally {
            codec.releaseOutputBuffer(index, false)
        }
    }

    /** MediaCodec emits AVCC length-prefixed NALs; convert each to Annex B start codes. */
    fun avccToAnnexB(data: ByteArray): ByteArray {
        val out = ArrayList<Byte>(data.size + 16)
        var offset = 0
        while (offset + 4 <= data.size) {
            val nalLength = ((data[offset].toInt() and 0xFF) shl 24) or
                ((data[offset + 1].toInt() and 0xFF) shl 16) or
                ((data[offset + 2].toInt() and 0xFF) shl 8) or
                (data[offset + 3].toInt() and 0xFF)
            if (nalLength <= 0 || offset + 4 + nalLength > data.size) break
            out.add(0); out.add(0); out.add(0); out.add(1)
            for (i in 0 until nalLength) out.add(data[offset + 4 + i])
            offset += 4 + nalLength
        }
        // If the buffer was already Annex B (no valid length prefix), pass it through.
        if (out.isEmpty()) return data
        return out.toByteArray()
    }

    fun requestKeyFrame() {
        try {
            codec?.setParameters(Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            })
        } catch (_: IllegalStateException) {
        }
    }

    /** Latest SPS/PPS (Annex B), or null if the encoder has not emitted it yet. */
    fun currentSpsPps(): ByteArray? = spsPps

    fun setBitrate(bitrateBps: Int) {
        try {
            codec?.setParameters(Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bitrateBps)
            })
        } catch (_: IllegalStateException) {
        }
    }

    fun stop() {
        running = false
        pending.clear()
        worker?.join(500)
        worker = null
        try {
            codec?.stop()
            codec?.release()
        } catch (_: IllegalStateException) {
        }
        codec = null
    }

    companion object {
        private const val TAG = "H264Encoder"
    }
}
