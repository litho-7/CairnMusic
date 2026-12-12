package com.litho.cairn.player

import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Lightweight ExoPlayer [TeeAudioProcessor.AudioBufferSink] computing 24 log-spaced
 * frequency band magnitudes via Goertzel filtering with zero per-buffer allocations.
 * Immediately no-ops when no UI observer is attached.
 */
@OptIn(UnstableApi::class)
class WaveformAudioSink(
    private val bus: AudioWaveformBus
) : TeeAudioProcessor.AudioBufferSink {

    private var sampleRateHz: Int = 44_100
    private var channelCount: Int = 2
    private var encoding: Int = C.ENCODING_PCM_16BIT
    private var lastPublishElapsedMs: Long = 0L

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
        recomputeCoeffs(this.sampleRateHz)
    }

    override fun handleBuffer(buffer: ByteBuffer) {
        if (!bus.isObserved()) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastPublishElapsedMs < PUBLISH_INTERVAL_MS) return

        val remaining = buffer.remaining()
        val bytesPerSample = when (encoding) {
            C.ENCODING_PCM_16BIT -> 2
            C.ENCODING_PCM_FLOAT -> 4
            else -> return
        }
        val frameSize = bytesPerSample * channelCount
        val totalFrames = remaining / frameSize
        if (totalFrames < WINDOW_SIZE) return

        lastPublishElapsedMs = now

        val slice = buffer.asReadOnlyBuffer().order(buffer.order())
        val basePos = slice.position()
        val strideFrames = (totalFrames / WINDOW_SIZE).coerceAtLeast(1)

        var peak = 0f
        for (i in 0 until WINDOW_SIZE) {
            val framePos = basePos + i * strideFrames * frameSize
            var mono = 0f
            for (ch in 0 until channelCount) {
                val samplePos = framePos + ch * bytesPerSample
                mono += when (encoding) {
                    C.ENCODING_PCM_16BIT -> slice.getShort(samplePos) / 32768f
                    C.ENCODING_PCM_FLOAT -> slice.getFloat(samplePos).coerceIn(-1f, 1f)
                    else -> 0f
                }
            }
            mono /= channelCount
            // Hann window reduces spectral leakage across bins
            val hann = 0.5f * (1f - cos(2.0 * PI * i / (WINDOW_SIZE - 1)).toFloat())
            val windowed = mono * hann
            window[i] = windowed
            val absVal = kotlin.math.abs(mono)
            if (absVal > peak) peak = absVal
        }

        if (peak < 0.001f) {
            var anyNonZero = false
            for (b in smoothed.indices) {
                smoothed[b] *= 0.72f
                if (smoothed[b] < 0.01f) smoothed[b] = 0f else anyNonZero = true
            }
            if (anyNonZero) bus.publish(smoothed) else bus.clear()
            return
        }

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
            val magnitude = sqrt(power) / (WINDOW_SIZE * 0.35f)
            // Log-like compression so quiet dynamics remain expressive without clipping
            val normalized = (ln(1.0 + magnitude * 9.0) / ln(10.0)).toFloat().coerceIn(0f, 1f)
            val prev = smoothed[band]
            smoothed[band] = if (normalized > prev) {
                prev + (normalized - prev) * 0.55f
            } else {
                prev + (normalized - prev) * 0.25f
            }
        }

        bus.publish(smoothed)
    }

    private fun recomputeCoeffs(rateHz: Int) {
        // Because we stride-downsample across totalFrames, target perceptual bins across normalized spectrum
        val minFreq = 85.0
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
        private const val PUBLISH_INTERVAL_MS = 33L
    }
}
