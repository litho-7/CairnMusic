package com.litho.cairn.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Lightweight ExoPlayer [TeeAudioProcessor.AudioBufferSink] slicing incoming decoded PCM buffers
 * into ~8.7ms (115Hz) snapshots and computing 24 log-spaced frequency band magnitudes via
 * Goertzel filtering with zero per-buffer allocations.
 */
@OptIn(UnstableApi::class)
class WaveformAudioSink(
    private val bus: AudioWaveformBus
) : TeeAudioProcessor.AudioBufferSink {

    private var sampleRateHz: Int = 44_100
    private var channelCount: Int = 2
    private var encoding: Int = C.ENCODING_PCM_16BIT

    private val window = FloatArray(WINDOW_SIZE)
    private val smoothed = FloatArray(AudioWaveformBus.BAND_COUNT)
    private val coeffs = FloatArray(AudioWaveformBus.BAND_COUNT)

    init {
        recomputeCoeffs(44_100)
    }

    override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) {
        this.sampleRateHz = sampleRateHz.coerceAtLeast(8_000)
        this.channelCount = channelCount.coerceAtLeast(1)
        this.encoding = encoding
        smoothed.fill(0f)
        recomputeCoeffs(this.sampleRateHz)
        bus.clear()
    }

    override fun handleBuffer(buffer: ByteBuffer) {
        if (!bus.isObserved()) return

        val remaining = buffer.remaining()
        val bytesPerSample = when (encoding) {
            C.ENCODING_PCM_16BIT -> 2
            C.ENCODING_PCM_FLOAT -> 4
            else -> return
        }
        val frameSize = bytesPerSample * channelCount
        val totalFrames = remaining / frameSize
        if (totalFrames < WINDOW_SIZE) return

        val isLittleEndian = buffer.order() == ByteOrder.LITTLE_ENDIAN
        val basePos = buffer.position()

        // Slice each decoded PCM buffer into ~8.7ms segments so 120Hz UI Vsync gets continuous frames
        val sliceFrames = (sampleRateHz / TARGET_SLICE_HZ).coerceAtLeast(WINDOW_SIZE)
        var offsetFrames = 0
        while (offsetFrames < totalFrames) {
            val chunkFrames = (totalFrames - offsetFrames).coerceAtMost(sliceFrames)
            if (chunkFrames < WINDOW_SIZE && offsetFrames > 0) break

            val effectiveChunk = chunkFrames.coerceAtLeast(WINDOW_SIZE)
            val strideFrames = (effectiveChunk / WINDOW_SIZE).coerceAtLeast(1)

            var peak = 0f
            for (i in 0 until WINDOW_SIZE) {
                val frameIdx = (offsetFrames + i * strideFrames).coerceAtMost(totalFrames - 1)
                val framePos = basePos + frameIdx * frameSize
                var mono = 0f
                for (ch in 0 until channelCount) {
                    val samplePos = framePos + ch * bytesPerSample
                    mono += when (encoding) {
                        C.ENCODING_PCM_16BIT -> readPcm16(buffer, samplePos, isLittleEndian) / 32768f
                        C.ENCODING_PCM_FLOAT -> readPcmFloat(buffer, samplePos, isLittleEndian).coerceIn(-1f, 1f)
                        else -> 0f
                    }
                }
                mono /= channelCount
                val hann = 0.5f * (1f - cos(2.0 * PI * i / (WINDOW_SIZE - 1)).toFloat())
                window[i] = mono * hann
                val absVal = kotlin.math.abs(mono)
                if (absVal > peak) peak = absVal
            }

            val sliceDurMs = (chunkFrames * 1000f / sampleRateHz).coerceIn(4f, 45f)
            if (peak < 0.001f) {
                for (b in smoothed.indices) {
                    smoothed[b] *= 0.72f
                    if (smoothed[b] < 0.008f) smoothed[b] = 0f
                }
                bus.enqueueSlice(smoothed, sliceDurMs)
            } else {
                for (band in 0 until AudioWaveformBus.BAND_COUNT) {
                    val coeff = coeffs[band]
                    var q0: Float
                    var q1 = 0f
                    var q2 = 0f
                    for (n in 0 until WINDOW_SIZE) {
                        q0 = coeff * q1 - q2 + window[n]
                        q2 = q1
                        q1 = q0
                    }
                    val power = (q1 * q1 + q2 * q2 - coeff * q1 * q2).coerceAtLeast(0f)
                    val magnitude = sqrt(power) / (WINDOW_SIZE * 0.22f)
                    val normalized = (ln(1.0 + magnitude * 15.0) / ln(16.0)).toFloat().coerceIn(0f, 1f)
                    val prev = smoothed[band]
                    smoothed[band] = if (normalized > prev) {
                        prev + (normalized - prev) * 0.85f
                    } else {
                        prev + (normalized - prev) * 0.52f
                    }
                }
                bus.enqueueSlice(smoothed, sliceDurMs)
            }

            offsetFrames += chunkFrames
        }
    }

    private fun readPcm16(buffer: ByteBuffer, pos: Int, littleEndian: Boolean): Short {
        val b0 = buffer.get(pos).toInt() and 0xFF
        val b1 = buffer.get(pos + 1).toInt() and 0xFF
        return if (littleEndian) {
            ((b1 shl 8) or b0).toShort()
        } else {
            ((b0 shl 8) or b1).toShort()
        }
    }

    private fun readPcmFloat(buffer: ByteBuffer, pos: Int, littleEndian: Boolean): Float {
        val b0 = buffer.get(pos).toInt() and 0xFF
        val b1 = buffer.get(pos + 1).toInt() and 0xFF
        val b2 = buffer.get(pos + 2).toInt() and 0xFF
        val b3 = buffer.get(pos + 3).toInt() and 0xFF
        val bits = if (littleEndian) {
            b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
        } else {
            (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
        }
        return Float.fromBits(bits)
    }

    private fun recomputeCoeffs(rateHz: Int) {
        val minFreq = 80.0
        val maxFreq = (rateHz * 0.42).coerceAtMost(8_000.0)
        val bands = AudioWaveformBus.BAND_COUNT
        for (i in 0 until bands) {
            val fraction = i.toDouble() / (bands - 1).coerceAtLeast(1)
            val freq = minFreq * (maxFreq / minFreq).pow(fraction)
            val k = (WINDOW_SIZE * freq / rateHz).coerceIn(1.0, (WINDOW_SIZE / 2 - 1).toDouble())
            val omega = 2.0 * PI * k / WINDOW_SIZE
            coeffs[i] = (2.0 * cos(omega)).toFloat()
        }
    }

    companion object {
        private const val WINDOW_SIZE = 64
        private const val TARGET_SLICE_HZ = 115
    }
}
