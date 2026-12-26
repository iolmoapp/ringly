package com.ringly.app.ble

import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Decodes SR116's raw 40-byte 16 kHz mono Opus frames using Android's built-in
 * AOSP libopus decoder (c2.android.opus.decoder), outputting 16 kHz mono PCM16 LE.
 */
class OpusFrameDecoder {
    private var codec: MediaCodec? = null
    private var outputSampleRate = 16000
    private var presentationUs = 0L

    fun start() {
        release()
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, 16000, 1)
        format.setByteBuffer("csd-0", buildOpusHead(16000, 1))
        format.setByteBuffer("csd-1", longLeBuffer(0L))          // pre-skip ns
        format.setByteBuffer("csd-2", longLeBuffer(80_000_000L)) // seek pre-roll 80ms

        val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
        c.configure(format, null, null, 0)
        c.start()
        codec = c
        outputSampleRate = 16000
        presentationUs = 0L
    }

    fun decodeFrames(frames: List<ByteArray>): ByteArray {
        val c = codec ?: return ByteArray(0)
        val out = ByteArrayOutputStream()
        val info = MediaCodec.BufferInfo()

        for (frame in frames) {
            if (frame.isEmpty()) continue
            val inIdx = c.dequeueInputBuffer(15_000)
            if (inIdx >= 0) {
                val inBuf = c.getInputBuffer(inIdx)
                inBuf?.clear()
                inBuf?.put(frame)
                c.queueInputBuffer(inIdx, 0, frame.size, presentationUs, 0)
                presentationUs += 20_000L // 20ms per 40-byte frame
            }
            drainOutput(c, info, out)
        }
        return normalizeTo16kPcm16(out.toByteArray(), outputSampleRate)
    }

    fun flush(): ByteArray {
        val c = codec ?: return ByteArray(0)
        val out = ByteArrayOutputStream()
        val info = MediaCodec.BufferInfo()
        val inIdx = c.dequeueInputBuffer(15_000)
        if (inIdx >= 0) {
            c.queueInputBuffer(inIdx, 0, 0, presentationUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        }
        for (i in 0 until 10) {
            val status = drainOutputOnce(c, info, out, 10_000)
            if (status == MediaCodec.INFO_TRY_AGAIN_LATER) break
            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
        }
        return normalizeTo16kPcm16(out.toByteArray(), outputSampleRate)
    }

    fun release() {
        try {
            codec?.stop()
        } catch (_: Throwable) {
        }
        try {
            codec?.release()
        } catch (_: Throwable) {
        }
        codec = null
    }

    private fun drainOutput(c: MediaCodec, info: MediaCodec.BufferInfo, out: ByteArrayOutputStream) {
        while (true) {
            val res = drainOutputOnce(c, info, out, 2_000)
            if (res == MediaCodec.INFO_TRY_AGAIN_LATER) break
        }
    }

    private fun drainOutputOnce(
        c: MediaCodec,
        info: MediaCodec.BufferInfo,
        out: ByteArrayOutputStream,
        timeoutUs: Long,
    ): Int {
        val outIdx = c.dequeueOutputBuffer(info, timeoutUs)
        when {
            outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                val fmt = c.outputFormat
                if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                    outputSampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    Log.d(TAG, "Opus decoder output sample rate: $outputSampleRate Hz")
                }
            }
            outIdx >= 0 -> {
                if (info.size > 0) {
                    val buf = c.getOutputBuffer(outIdx)
                    if (buf != null) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        val chunk = ByteArray(info.size)
                        buf.get(chunk)
                        out.write(chunk)
                    }
                }
                c.releaseOutputBuffer(outIdx, false)
            }
        }
        return outIdx
    }

    private fun normalizeTo16kPcm16(raw: ByteArray, rate: Int): ByteArray {
        if (raw.isEmpty() || rate == 16000) return raw
        // Android's c2.android.opus.decoder commonly outputs 48 kHz mono -> exact 3:1 boxcar downsample.
        if (rate == 48000) {
            val inSamples = raw.size / 2
            val outSamples = inSamples / 3
            if (outSamples <= 0) return ByteArray(0)
            val inBuf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            val outBuf = ByteBuffer.allocate(outSamples * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until outSamples) {
                val s0 = inBuf.short.toInt()
                val s1 = inBuf.short.toInt()
                val s2 = inBuf.short.toInt()
                outBuf.putShort(((s0 + s1 + s2) / 3).toShort())
            }
            return outBuf.array()
        }
        // Generic linear resample to 16 kHz.
        val inSamples = raw.size / 2
        if (inSamples < 2) return raw
        val ratio = rate.toDouble() / 16000.0
        val outSamples = (inSamples / ratio).toInt().coerceAtLeast(1)
        val inBuf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val src = ShortArray(inSamples) { inBuf.short }
        val outBuf = ByteBuffer.allocate(outSamples * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until outSamples) {
            val pos = i * ratio
            val idx = pos.toInt().coerceIn(0, inSamples - 1)
            val next = (idx + 1).coerceIn(0, inSamples - 1)
            val frac = pos - idx
            val v = (src[idx] + (src[next] - src[idx]) * frac).toInt().coerceIn(-32768, 32767)
            outBuf.putShort(v.toShort())
        }
        return outBuf.array()
    }

    private fun buildOpusHead(sampleRate: Int, channels: Int): ByteBuffer {
        val buf = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("OpusHead".toByteArray(Charsets.US_ASCII))
        buf.put(1) // version
        buf.put(channels.toByte())
        buf.putShort(0) // pre-skip
        buf.putInt(sampleRate)
        buf.putShort(0) // output gain
        buf.put(0) // channel mapping family
        buf.flip()
        return buf
    }

    private fun longLeBuffer(value: Long): ByteBuffer =
        ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value).apply { flip() }

    companion object {
        private const val TAG = "OpusFrameDecoder"
    }
}
