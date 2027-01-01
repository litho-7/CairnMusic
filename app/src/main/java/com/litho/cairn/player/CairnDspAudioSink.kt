package com.litho.cairn.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Wraps [AudioSink] ahead of ExoPlayer's internal PCM downconversion so every PCM encoding
 * (8/16/24/32-bit int and 32/64-bit float, both endiannesses) is processed in double precision
 * at native bit depth, and neutral settings forward decoder buffers 100% zero-copy and bit-exact.
 */
@OptIn(UnstableApi::class)
class CairnDspAudioSink(
    delegate: AudioSink,
    private val engine: CairnAudioDspEngine
) : ForwardingAudioSink(delegate) {

    private var encoding: Int = C.ENCODING_INVALID
    private var channelCount: Int = 0
    private var samples: DoubleArray = DoubleArray(0)
    private var processed: ByteBuffer = ByteBuffer.allocateDirect(0)

    private var pendingInput: ByteBuffer? = null
    private var pendingForwarded: ByteBuffer? = null

    override fun configure(config: AudioSink.AudioSinkConfig) {
        val inputFormat = config.format
        val isPcm = inputFormat.sampleMimeType == MimeTypes.AUDIO_RAW &&
            bytesPerSample(inputFormat.pcmEncoding) > 0 &&
            inputFormat.channelCount > 0
        encoding = if (isPcm) inputFormat.pcmEncoding else C.ENCODING_INVALID
        channelCount = inputFormat.channelCount
        if (isPcm) {
            engine.configure(inputFormat.sampleRate, channelCount)
        }
        super.configure(config)
    }

    override fun handleBuffer(
        buffer: ByteBuffer,
        presentationTimeUs: Long,
        encodedAccessUnitCount: Int
    ): Boolean {
        val forwarded = if (buffer === pendingInput) pendingForwarded!! else prepareBuffer(buffer)
        pendingInput = buffer
        pendingForwarded = forwarded
        if (!super.handleBuffer(forwarded, presentationTimeUs, encodedAccessUnitCount)) {
            return false
        }
        pendingInput = null
        pendingForwarded = null
        if (forwarded !== buffer) {
            buffer.position(buffer.limit())
        }
        return true
    }

    override fun flush() {
        super.flush()
        clearPending()
    }

    override fun reset() {
        super.reset()
        clearPending()
    }

    private fun clearPending() {
        pendingInput = null
        pendingForwarded = null
        engine.resetForFlush()
    }

    private fun prepareBuffer(input: ByteBuffer): ByteBuffer {
        if (encoding == C.ENCODING_INVALID) return input
        if (engine.isBitExactBypassed()) return input

        val remaining = input.remaining()
        if (remaining <= 0) return input

        val sampleBytes = bytesPerSample(encoding)
        val frameBytes = sampleBytes * channelCount
        val frames = remaining / frameBytes
        if (frames <= 0) return input
        val sampleCount = frames * channelCount

        if (samples.size < sampleCount) {
            samples = DoubleArray(sampleCount)
        }
        if (processed.capacity() < remaining) {
            processed = ByteBuffer.allocateDirect(remaining).order(ByteOrder.nativeOrder())
        }
        processed.clear()

        val order = if (isBigEndian(encoding)) ByteOrder.BIG_ENDIAN else ByteOrder.nativeOrder()
        val source = input.duplicate().order(order)
        val target = processed.duplicate().order(order)
        val base = input.position()

        readSamples(source, base, sampleCount)
        engine.process(samples, frames)
        writeSamples(target, sampleCount)

        val tailStart = sampleCount * sampleBytes
        for (i in tailStart until remaining) {
            target.put(i, source.get(base + i))
        }

        processed.position(0)
        processed.limit(remaining)
        return processed
    }

    private fun readSamples(source: ByteBuffer, base: Int, count: Int) {
        val dst = samples
        when (encoding) {
            C.ENCODING_PCM_8BIT -> {
                for (i in 0 until count) {
                    dst[i] = ((source.get(base + i).toInt() and 0xFF) - 128) / 128.0
                }
            }
            C.ENCODING_PCM_16BIT, C.ENCODING_PCM_16BIT_BIG_ENDIAN -> {
                for (i in 0 until count) {
                    dst[i] = source.getShort(base + i * 2) / 32_768.0
                }
            }
            C.ENCODING_PCM_24BIT, C.ENCODING_PCM_24BIT_BIG_ENDIAN -> {
                val bigEndian = isBigEndian(encoding)
                for (i in 0 until count) {
                    val o = base + i * 3
                    val low = if (bigEndian) source.get(o + 2) else source.get(o)
                    val high = if (bigEndian) source.get(o) else source.get(o + 2)
                    val bits = (high.toInt() shl 16) or
                        ((source.get(o + 1).toInt() and 0xFF) shl 8) or
                        (low.toInt() and 0xFF)
                    dst[i] = bits / 8_388_608.0
                }
            }
            C.ENCODING_PCM_32BIT, C.ENCODING_PCM_32BIT_BIG_ENDIAN -> {
                for (i in 0 until count) {
                    dst[i] = source.getInt(base + i * 4) / 2_147_483_648.0
                }
            }
            C.ENCODING_PCM_FLOAT -> {
                for (i in 0 until count) {
                    dst[i] = source.getFloat(base + i * 4).toDouble()
                }
            }
            C.ENCODING_PCM_DOUBLE -> {
                for (i in 0 until count) {
                    dst[i] = source.getDouble(base + i * 8)
                }
            }
        }
    }

    private fun writeSamples(target: ByteBuffer, count: Int) {
        val src = samples
        when (encoding) {
            C.ENCODING_PCM_8BIT -> {
                for (i in 0 until count) {
                    target.put(i, ((src[i] * 128.0).roundToInt().coerceIn(-128, 127) + 128).toByte())
                }
            }
            C.ENCODING_PCM_16BIT, C.ENCODING_PCM_16BIT_BIG_ENDIAN -> {
                for (i in 0 until count) {
                    target.putShort(i * 2, (src[i] * 32_768.0).roundToInt().coerceIn(-32_768, 32_767).toShort())
                }
            }
            C.ENCODING_PCM_24BIT, C.ENCODING_PCM_24BIT_BIG_ENDIAN -> {
                val bigEndian = isBigEndian(encoding)
                for (i in 0 until count) {
                    val bits = (src[i] * 8_388_608.0).roundToInt().coerceIn(-8_388_608, 8_388_607)
                    val o = i * 3
                    target.put(if (bigEndian) o + 2 else o, bits.toByte())
                    target.put(o + 1, (bits shr 8).toByte())
                    target.put(if (bigEndian) o else o + 2, (bits shr 16).toByte())
                }
            }
            C.ENCODING_PCM_32BIT, C.ENCODING_PCM_32BIT_BIG_ENDIAN -> {
                for (i in 0 until count) {
                    val bits = (src[i] * 2_147_483_648.0).roundToLong()
                        .coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())
                    target.putInt(i * 4, bits.toInt())
                }
            }
            C.ENCODING_PCM_FLOAT -> {
                for (i in 0 until count) {
                    target.putFloat(i * 4, src[i].toFloat())
                }
            }
            C.ENCODING_PCM_DOUBLE -> {
                for (i in 0 until count) {
                    target.putDouble(i * 8, src[i])
                }
            }
        }
    }

    private fun isBigEndian(enc: Int): Boolean =
        enc == C.ENCODING_PCM_16BIT_BIG_ENDIAN ||
            enc == C.ENCODING_PCM_24BIT_BIG_ENDIAN ||
            enc == C.ENCODING_PCM_32BIT_BIG_ENDIAN

    private fun bytesPerSample(enc: Int): Int = when (enc) {
        C.ENCODING_PCM_8BIT -> 1
        C.ENCODING_PCM_16BIT, C.ENCODING_PCM_16BIT_BIG_ENDIAN -> 2
        C.ENCODING_PCM_24BIT, C.ENCODING_PCM_24BIT_BIG_ENDIAN -> 3
        C.ENCODING_PCM_32BIT, C.ENCODING_PCM_32BIT_BIG_ENDIAN, C.ENCODING_PCM_FLOAT -> 4
        C.ENCODING_PCM_DOUBLE -> 8
        else -> 0
    }
}
