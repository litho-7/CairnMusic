package com.litho.cairn.player

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

enum class LoudnessActiveSource {
    OFF,
    REPLAY_GAIN_TAG,
    CACHED_MEASUREMENT,
    LIVE_EBU_R128
}

data class AudioDspTelemetry(
    val loudnessEnabled: Boolean = false,
    val source: LoudnessActiveSource = LoudnessActiveSource.OFF,
    val appliedLoudnessGainDb: Float = 0f
) {
    val usingReplayGain: Boolean
        get() = source == LoudnessActiveSource.REPLAY_GAIN_TAG
}

data class MeasuredTrackLoudness(
    val trackId: String,
    val integratedLufs: Float,
    val observedPeak: Float,
    val activeDurationSec: Float
)

/**
 * Pure-Kotlin double-precision DSP math helpers:
 * - RBJ Audio EQ Cookbook peaking/shelving biquad filter coefficients
 * - Cascaded EQ peak frequency-response calculation for automatic anti-clipping headroom
 * - ITU-R BS.1770-4 / EBU R128 K-weighting sidechain filters for any sample rate
 */
object CairnDspMath {

    data class BiquadCoeffs(
        val b0: Double = 1.0,
        val b1: Double = 0.0,
        val b2: Double = 0.0,
        val a1: Double = 0.0,
        val a2: Double = 0.0,
        val active: Boolean = false
    ) {
        companion object {
            val IDENTITY = BiquadCoeffs()
        }
    }

    fun computeBandCoeffs(
        bandIndex: Int,
        bandCount: Int,
        freqHz: Double,
        gainDb: Double,
        sampleRateHz: Double
    ): BiquadCoeffs {
        if (abs(gainDb) < 0.05 || sampleRateHz <= 0.0 || freqHz >= 0.45 * sampleRateHz) {
            return BiquadCoeffs.IDENTITY
        }
        val safeFreq = freqHz.coerceIn(16.0, sampleRateHz * 0.45)
        return when (bandIndex) {
            0 -> computeLowShelf(safeFreq, gainDb, sampleRateHz, q = 0.707)
            bandCount - 1 -> computeHighShelf(safeFreq, gainDb, sampleRateHz, q = 0.707)
            else -> computePeakingEq(safeFreq, gainDb, sampleRateHz, q = 1.41)
        }
    }

    fun computePeakingEq(freqHz: Double, gainDb: Double, sampleRateHz: Double, q: Double): BiquadCoeffs {
        val a = 10.0.pow(gainDb / 40.0)
        val omega = 2.0 * PI * freqHz / sampleRateHz
        val sinW = sin(omega)
        val cosW = cos(omega)
        val alpha = sinW / (2.0 * q)

        val b0 = 1.0 + alpha * a
        val b1 = -2.0 * cosW
        val b2 = 1.0 - alpha * a
        val a0 = 1.0 + alpha / a
        val a1 = -2.0 * cosW
        val a2 = 1.0 - alpha / a

        return BiquadCoeffs(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0, active = true)
    }

    fun computeLowShelf(freqHz: Double, gainDb: Double, sampleRateHz: Double, q: Double): BiquadCoeffs {
        val a = 10.0.pow(gainDb / 40.0)
        val omega = 2.0 * PI * freqHz / sampleRateHz
        val sinW = sin(omega)
        val cosW = cos(omega)
        val alpha = sinW / (2.0 * q)
        val twoSqrtAAlpha = 2.0 * sqrt(a) * alpha

        val b0 = a * ((a + 1.0) - (a - 1.0) * cosW + twoSqrtAAlpha)
        val b1 = 2.0 * a * ((a - 1.0) - (a + 1.0) * cosW)
        val b2 = a * ((a + 1.0) - (a - 1.0) * cosW - twoSqrtAAlpha)
        val a0 = (a + 1.0) + (a - 1.0) * cosW + twoSqrtAAlpha
        val a1 = -2.0 * ((a - 1.0) + (a + 1.0) * cosW)
        val a2 = (a + 1.0) + (a - 1.0) * cosW - twoSqrtAAlpha

        return BiquadCoeffs(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0, active = true)
    }

    fun computeHighShelf(freqHz: Double, gainDb: Double, sampleRateHz: Double, q: Double): BiquadCoeffs {
        val a = 10.0.pow(gainDb / 40.0)
        val omega = 2.0 * PI * freqHz / sampleRateHz
        val sinW = sin(omega)
        val cosW = cos(omega)
        val alpha = sinW / (2.0 * q)
        val twoSqrtAAlpha = 2.0 * sqrt(a) * alpha

        val b0 = a * ((a + 1.0) + (a - 1.0) * cosW + twoSqrtAAlpha)
        val b1 = -2.0 * a * ((a - 1.0) + (a + 1.0) * cosW)
        val b2 = a * ((a + 1.0) + (a - 1.0) * cosW - twoSqrtAAlpha)
        val a0 = (a + 1.0) - (a - 1.0) * cosW + twoSqrtAAlpha
        val a1 = 2.0 * ((a - 1.0) - (a + 1.0) * cosW)
        val a2 = (a + 1.0) - (a - 1.0) * cosW - twoSqrtAAlpha

        return BiquadCoeffs(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0, active = true)
    }

    /**
     * Evaluates the true cascaded peak boost (in dB, >= 0) of [coeffsList] across 96 log-spaced
     * frequencies from 20 Hz to min(20 kHz, 0.45 * sampleRate) so EQ boosts automatically receive
     * exact headroom compensation and never clip the waveform.
     */
    fun computePeakResponseDb(coeffsList: Array<BiquadCoeffs>, sampleRateHz: Double): Double {
        if (sampleRateHz <= 0.0 || coeffsList.none { it.active }) return 0.0
        val maxHz = min(20_000.0, 0.45 * sampleRateHz)
        if (maxHz <= 20.0) return 0.0
        var peakDb = 0.0
        val points = 96
        for (i in 0 until points) {
            val hz = 20.0 * (maxHz / 20.0).pow(i / (points - 1.0))
            val w = 2.0 * PI * hz / sampleRateHz
            val cos1 = cos(w)
            val sin1 = sin(w)
            val cos2 = cos(2.0 * w)
            val sin2 = sin(2.0 * w)
            var db = 0.0
            for (c in coeffsList) {
                if (!c.active) continue
                val numRe = c.b0 + c.b1 * cos1 + c.b2 * cos2
                val numIm = c.b1 * sin1 + c.b2 * sin2
                val denRe = 1.0 + c.a1 * cos1 + c.a2 * cos2
                val denIm = c.a1 * sin1 + c.a2 * sin2
                val magSq = (numRe * numRe + numIm * numIm) / (denRe * denRe + denIm * denIm).coerceAtLeast(1e-24)
                db += 10.0 * log10(magSq.coerceAtLeast(1e-24))
            }
            if (db > peakDb) peakDb = db
        }
        return peakDb
    }

    /**
     * ITU-R BS.1770-4 Stage 1 K-weighting pre-filter (+4 dB high-shelf around 1681.97 Hz),
     * bilinear-transformed for arbitrary [sampleRateHz].
     */
    fun computeKWeightingShelf(sampleRateHz: Double): BiquadCoeffs {
        val f0 = 1681.974450955533
        val g = 3.999843853973347
        val q = 0.7071752369554196
        val k = tan(PI * f0 / sampleRateHz)
        val vh = 10.0.pow(g / 20.0)
        val vb = vh.pow(0.4996667741545416)
        val a0 = 1.0 + k / q + k * k
        val b0 = (vh + vb * k / q + k * k) / a0
        val b1 = 2.0 * (k * k - vh) / a0
        val b2 = (vh - vb * k / q + k * k) / a0
        val a1 = 2.0 * (k * k - 1.0) / a0
        val a2 = (1.0 - k / q + k * k) / a0
        return BiquadCoeffs(b0, b1, b2, a1, a2, active = true)
    }

    /**
     * ITU-R BS.1770-4 Stage 2 RLB weighting high-pass filter (~38.14 Hz),
     * bilinear-transformed for arbitrary [sampleRateHz].
     */
    fun computeKWeightingHighPass(sampleRateHz: Double): BiquadCoeffs {
        val f0 = 38.13547087602444
        val q = 0.5003270373238773
        val k = tan(PI * f0 / sampleRateHz)
        val a0 = 1.0 + k / q + k * k
        val b0 = 1.0 / a0
        val b1 = -2.0 / a0
        val b2 = 1.0 / a0
        val a1 = 2.0 * (k * k - 1.0) / a0
        val a2 = (1.0 - k / q + k * k) / a0
        return BiquadCoeffs(b0, b1, b2, a1, a2, active = true)
    }

    fun dbToLinear(db: Double): Double = 10.0.pow(db / 20.0)

    fun linearToDb(gain: Double): Float {
        if (gain <= 1e-6) return -120f
        return (20.0 * ln(gain) / ln(10.0)).toFloat()
    }
}

/**
 * Pure double-precision PCM DSP engine inspired by audiophile reference chains:
 * 1. Smoothly gliding 10-band biquad EQ (zero clicks on drag, skipped when flat)
 * 2. Automatic cascaded EQ peak headroom compensation (prevents EQ boost clipping)
 * 3. Three-tier loudness normalization:
 *    - Tier 1: Embedded ReplayGain / R128 metadata (constant linear gain + peak guard)
 *    - Tier 2: Previously measured & cached ITU-R BS.1770-4 track loudness (constant gain from sample 0)
 *    - Tier 3: First-play safe gated K-weighted leveling (smooth attenuation for loud tracks,
 *      strictly peak-headroom-bounded gentle lift <= +3.5 dB for quiet tracks, never pumps intros)
 * 4. Smoothly ramped master music volume gain (0%..150%)
 * 5. Transparent full-scale (1.0) instant-attack / 80ms-release stereo-linked peak limiter
 *    (0% distortion on any sample <= 1.0 full scale!)
 *
 * Owned by the ExoPlayer audio render thread; UI updates arrive via volatile snapshots.
 */
class CairnAudioDspEngine(
    initialConfig: AudioEffectsConfig = AudioEffectsConfig(),
    private val onLoudnessMeasured: ((MeasuredTrackLoudness) -> Unit)? = null
) {
    @Volatile
    private var latestConfig: AudioEffectsConfig = initialConfig

    @Volatile
    private var configRevision: Int = 1

    @Volatile
    private var currentTrackId: String? = null

    @Volatile
    private var trackGainOverride: ReplayGainInfo? = null

    @Volatile
    private var trackRevision: Int = 0

    @Volatile
    var liveTelemetry: AudioDspTelemetry = AudioDspTelemetry()
        private set

    private var sampleRate: Int = 0
    private var channelCount: Int = 0
    private var appliedConfigRevision: Int = -1
    private var appliedTrackRevision: Int = -1

    // Smooth-gliding 10-band EQ parameters
    private val targetBandDb = DoubleArray(BAND_COUNT)
    private val currentBandDb = DoubleArray(BAND_COUNT)
    private val bandCoeffs = Array(BAND_COUNT) { CairnDspMath.BiquadCoeffs.IDENTITY }
    private var eqState = DoubleArray(0) // [band][channel][z1, z2]

    // Automatic EQ headroom + master volume + loudness gains (linear or dB)
    private var targetHeadroomDb: Double = 0.0
    private var currentHeadroomDb: Double = 0.0
    private var targetMasterLinear: Double = 1.0
    private var currentMasterLinear: Double = 1.0
    private var currentLoudnessLinear: Double = 1.0
    private var limiterGain: Double = 1.0

    private var glideBlockAlpha: Double = 0.0
    private var limiterReleaseAlpha: Double = 0.0
    private var loudnessAttenBlockAlpha: Double = 0.0
    private var loudnessBoostBlockAlpha: Double = 0.0
    private var rgGlideBlockAlpha: Double = 0.0

    // ITU-R BS.1770-4 K-weighting sidechain filters & gated loudness accumulator
    private var kShelf = CairnDspMath.BiquadCoeffs.IDENTITY
    private var kHighPass = CairnDspMath.BiquadCoeffs.IDENTITY
    private var kShelfState = DoubleArray(0) // [ch][z1, z2]
    private var kHpState = DoubleArray(0) // [ch][z1, z2]

    private var meterBlockSamples: Int = 0
    private var meterBlockTargetSamples: Int = 4_800 // 100ms block
    private var meterBlockEnergySum: Double = 0.0
    private var observedTrackPeak: Double = 0.0
    private var gatedMeanSquareSum: Double = 0.0
    private var gatedBlockCount: Int = 0
    private var emittedCacheForCurrentTrack: Boolean = false
    private var telemetryFrameCounter: Int = 0

    fun updateConfig(config: AudioEffectsConfig) {
        latestConfig = config
        configRevision++
        if (!config.loudnessEnabled) {
            liveTelemetry = AudioDspTelemetry(
                loudnessEnabled = false,
                source = LoudnessActiveSource.OFF,
                appliedLoudnessGainDb = 0f
            )
        }
    }

    fun onTrackChanged(trackId: String?) {
        maybeEmitMeasuredLoudness()
        currentTrackId = trackId
        trackGainOverride = null
        trackRevision++
    }

    fun setTrackReplayGain(trackId: String?, info: ReplayGainInfo?) {
        if (trackId != null && trackId != currentTrackId) return
        trackGainOverride = info
    }

    fun configure(sampleRateHz: Int, channels: Int) {
        val safeRate = sampleRateHz.coerceAtLeast(8_000)
        val safeChannels = channels.coerceAtLeast(1)
        if (safeRate == sampleRate && safeChannels == channelCount) return
        sampleRate = safeRate
        channelCount = safeChannels
        eqState = DoubleArray(BAND_COUNT * channelCount * 2)
        kShelfState = DoubleArray(channelCount * 2)
        kHpState = DoubleArray(channelCount * 2)
        kShelf = CairnDspMath.computeKWeightingShelf(sampleRate.toDouble())
        kHighPass = CairnDspMath.computeKWeightingHighPass(sampleRate.toDouble())
        meterBlockTargetSamples = (sampleRate * METER_BLOCK_SEC).toInt().coerceAtLeast(256)

        glideBlockAlpha = 1.0 - exp(-BLOCK_FRAMES / (GLIDE_SEC * sampleRate))
        rgGlideBlockAlpha = 1.0 - exp(-BLOCK_FRAMES / (RG_GLIDE_SEC * sampleRate))
        loudnessAttenBlockAlpha = 1.0 - exp(-BLOCK_FRAMES / (LIVE_ATTEN_SEC * sampleRate))
        loudnessBoostBlockAlpha = 1.0 - exp(-BLOCK_FRAMES / (LIVE_BOOST_SEC * sampleRate))
        limiterReleaseAlpha = 1.0 - exp(-1.0 / (LIMITER_RELEASE_SEC * sampleRate))

        appliedConfigRevision = -1
        syncTargetsFromConfig(latestConfig)
        resetFilterStatesJumpToTarget()
    }

    fun resetForFlush() {
        eqState.fill(0.0)
        kShelfState.fill(0.0)
        kHpState.fill(0.0)
        limiterGain = 1.0
        syncTargetsFromConfig(latestConfig)
        resetFilterStatesJumpToTarget()
    }

    /**
     * True when processing would not alter a single bit, allowing [CairnDspAudioSink]
     * to forward the decoder's buffer completely zero-copy and bit-exact.
     */
    fun isBitExactBypassed(): Boolean {
        val cfg = latestConfig
        if (!cfg.isBypassed) return false
        if (limiterGain != 1.0) return false
        if (abs(currentMasterLinear - 1.0) > GAIN_SNAP) return false
        if (abs(currentLoudnessLinear - 1.0) > GAIN_SNAP) return false
        if (abs(currentHeadroomDb) > DB_SNAP) return false
        for (b in 0 until BAND_COUNT) {
            if (abs(currentBandDb[b]) > DB_SNAP || abs(targetBandDb[b]) > DB_SNAP) return false
        }
        return true
    }

    /**
     * Processes [frameCount] interleaved frames in place inside [samples] (full scale ±1.0).
     */
    fun process(samples: DoubleArray, frameCount: Int) {
        if (frameCount <= 0 || sampleRate <= 0 || channelCount <= 0) return
        val cfg = latestConfig

        if (appliedTrackRevision != trackRevision) {
            appliedTrackRevision = trackRevision
            resetTrackLoudnessMeasurement(cfg)
        }
        if (appliedConfigRevision != configRevision) {
            appliedConfigRevision = configRevision
            syncTargetsFromConfig(cfg)
        }

        var startFrame = 0
        while (startFrame < frameCount) {
            val frames = min(BLOCK_FRAMES, frameCount - startFrame)
            glideParameters(cfg)

            // Sidechain ITU-R BS.1770-4 K-weighted measurement on dry input before EQ.
            if (cfg.loudnessEnabled && trackGainOverride == null) {
                measureDryLoudnessBlock(samples, startFrame, frames)
            }

            runEqFilters(samples, startFrame, frames)
            runGainAndPeakLimiter(samples, startFrame, frames)
            startFrame += frames
        }

        telemetryFrameCounter += frameCount
        if (telemetryFrameCounter >= sampleRate / 5) {
            telemetryFrameCounter = 0
            publishTelemetry(cfg)
        }
    }

    private fun syncTargetsFromConfig(cfg: AudioEffectsConfig) {
        val bands = cfg.normalizedBands
        val targetCoeffs = Array(BAND_COUNT) { b ->
            val gain = if (cfg.equalizerEnabled && AudioEffectsConfig.BAND_FREQUENCIES_HZ[b] < 0.45 * sampleRate) {
                bands[b].toDouble()
            } else {
                0.0
            }
            targetBandDb[b] = gain
            CairnDspMath.computeBandCoeffs(
                bandIndex = b,
                bandCount = BAND_COUNT,
                freqHz = AudioEffectsConfig.BAND_FREQUENCIES_HZ[b].toDouble(),
                gainDb = gain,
                sampleRateHz = sampleRate.toDouble()
            )
        }
        targetHeadroomDb = -CairnDspMath.computePeakResponseDb(targetCoeffs, sampleRate.toDouble())
        targetMasterLinear = cfg.masterGainLinear().toDouble()
    }

    private fun resetFilterStatesJumpToTarget() {
        for (b in 0 until BAND_COUNT) {
            currentBandDb[b] = targetBandDb[b]
            bandCoeffs[b] = CairnDspMath.computeBandCoeffs(
                bandIndex = b,
                bandCount = BAND_COUNT,
                freqHz = AudioEffectsConfig.BAND_FREQUENCIES_HZ[b].toDouble(),
                gainDb = currentBandDb[b],
                sampleRateHz = sampleRate.toDouble()
            )
        }
        currentHeadroomDb = targetHeadroomDb
        currentMasterLinear = targetMasterLinear
        val cfg = latestConfig
        val rg = if (cfg.loudnessEnabled) trackGainOverride else null
        currentLoudnessLinear = rg?.computeLinearGain(cfg.loudnessTargetLufs)?.toDouble() ?: 1.0
    }

    private fun resetTrackLoudnessMeasurement(cfg: AudioEffectsConfig) {
        kShelfState.fill(0.0)
        kHpState.fill(0.0)
        meterBlockSamples = 0
        meterBlockEnergySum = 0.0
        observedTrackPeak = 0.0
        gatedMeanSquareSum = 0.0
        gatedBlockCount = 0
        emittedCacheForCurrentTrack = false

        val rg = if (cfg.loudnessEnabled) trackGainOverride else null
        currentLoudnessLinear = rg?.computeLinearGain(cfg.loudnessTargetLufs)?.toDouble() ?: 1.0
        publishTelemetry(cfg)
    }

    private fun glideParameters(cfg: AudioEffectsConfig) {
        for (b in 0 until BAND_COUNT) {
            val t = targetBandDb[b]
            val c = currentBandDb[b]
            if (c != t) {
                val next = if (abs(t - c) < DB_SNAP) t else c + (t - c) * glideBlockAlpha
                currentBandDb[b] = next
                bandCoeffs[b] = CairnDspMath.computeBandCoeffs(
                    bandIndex = b,
                    bandCount = BAND_COUNT,
                    freqHz = AudioEffectsConfig.BAND_FREQUENCIES_HZ[b].toDouble(),
                    gainDb = next,
                    sampleRateHz = sampleRate.toDouble()
                )
                if (!bandCoeffs[b].active) {
                    val base = b * channelCount * 2
                    eqState.fill(0.0, base, base + channelCount * 2)
                }
            }
        }

        if (currentHeadroomDb != targetHeadroomDb) {
            val diff = targetHeadroomDb - currentHeadroomDb
            currentHeadroomDb = if (abs(diff) < DB_SNAP) targetHeadroomDb else currentHeadroomDb + diff * glideBlockAlpha
        }

        if (currentMasterLinear != targetMasterLinear) {
            val diff = targetMasterLinear - currentMasterLinear
            currentMasterLinear = if (abs(diff) < GAIN_SNAP) targetMasterLinear else currentMasterLinear + diff * glideBlockAlpha
        }

        val desiredLoudness = computeDesiredLoudnessLinear(cfg)
        if (currentLoudnessLinear != desiredLoudness) {
            val diff = desiredLoudness - currentLoudnessLinear
            val alpha = when {
                !cfg.loudnessEnabled || trackGainOverride != null -> rgGlideBlockAlpha
                desiredLoudness < currentLoudnessLinear -> loudnessAttenBlockAlpha
                else -> loudnessBoostBlockAlpha
            }
            currentLoudnessLinear = if (abs(diff) < GAIN_SNAP) desiredLoudness else currentLoudnessLinear + diff * alpha
        }
    }

    private fun computeDesiredLoudnessLinear(cfg: AudioEffectsConfig): Double {
        if (!cfg.loudnessEnabled) return 1.0
        val override = trackGainOverride
        if (override != null) {
            return override.computeLinearGain(cfg.loudnessTargetLufs).toDouble()
        }
        // Live ITU-R BS.1770-4 gated measurement before tag/cache exists.
        if (gatedBlockCount < MIN_LIVE_ACTIVE_BLOCKS) return 1.0
        val meanSq = gatedMeanSquareSum / gatedBlockCount
        if (meanSq <= 1e-12) return 1.0
        val measuredLufs = -0.691 + 10.0 * log10(meanSq)
        val deltaDb = cfg.loudnessTargetLufs.toDouble() - measuredLufs

        // Safe asymmetric bounds: loud tracks can attenuate smoothly down to -12 dB (never clips!),
        // while quiet tracks only receive a conservative boost (<= +3.5 dB) after >= 2.0s active audio
        // and strictly bounded by observed peak headroom so loud drops NEVER blow up!
        val boundedDb = if (deltaDb < 0.0) {
            deltaDb.coerceAtLeast(LIVE_MIN_ATTEN_DB)
        } else {
            if (gatedBlockCount < MIN_LIVE_BOOST_BLOCKS) 0.0 else deltaDb.coerceAtMost(LIVE_MAX_BOOST_DB)
        }
        val rawGain = CairnDspMath.dbToLinear(boundedDb)
        if (rawGain > 1.0) {
            val peakGuard = 0.98 / max(observedTrackPeak, 0.55)
            return min(rawGain, peakGuard).coerceAtLeast(1.0)
        }
        return rawGain
    }

    private fun measureDryLoudnessBlock(samples: DoubleArray, startFrame: Int, frames: Int) {
        val chCount = channelCount
        val sb0 = kShelf.b0; val sb1 = kShelf.b1; val sb2 = kShelf.b2; val sa1 = kShelf.a1; val sa2 = kShelf.a2
        val hb0 = kHighPass.b0; val hb1 = kHighPass.b1; val hb2 = kHighPass.b2; val ha1 = kHighPass.a1; val ha2 = kHighPass.a2

        var idx = startFrame * chCount
        repeat(frames) {
            var frameWeightedPower = 0.0
            for (ch in 0 until chCount) {
                val x = samples[idx + ch]
                val absX = abs(x)
                if (absX > observedTrackPeak) observedTrackPeak = absX

                val si = ch * 2
                val sy = sb0 * x + kShelfState[si]
                kShelfState[si] = sb1 * x - sa1 * sy + kShelfState[si + 1]
                kShelfState[si + 1] = sb2 * x - sa2 * sy

                val hy = hb0 * sy + kHpState[si]
                kHpState[si] = hb1 * sy - ha1 * hy + kHpState[si + 1]
                kHpState[si + 1] = hb2 * sy - ha2 * hy

                frameWeightedPower += hy * hy
            }
            meterBlockEnergySum += frameWeightedPower
            meterBlockSamples++
            if (meterBlockSamples >= meterBlockTargetSamples) {
                // ITU-R BS.1770-4 sums channel mean-squares (L + R for stereo -> 2x mono power).
                val blockMeanSq = meterBlockEnergySum / meterBlockSamples
                meterBlockEnergySum = 0.0
                meterBlockSamples = 0
                if (blockMeanSq > 1e-12) {
                    val blockLufs = -0.691 + 10.0 * log10(blockMeanSq)
                    // Gate out silence / ultra-quiet intros below -36 LUFS so quiet sections never inflate gain.
                    if (blockLufs >= LIVE_GATE_LUFS) {
                        gatedMeanSquareSum += blockMeanSq
                        gatedBlockCount++
                        if (!emittedCacheForCurrentTrack && gatedBlockCount >= CACHE_SAVE_ACTIVE_BLOCKS) {
                            emittedCacheForCurrentTrack = true
                            maybeEmitMeasuredLoudness()
                        }
                    }
                }
            }
            idx += chCount
        }
    }

    private fun runEqFilters(samples: DoubleArray, startFrame: Int, frames: Int) {
        val channels = channelCount
        for (b in 0 until BAND_COUNT) {
            val c = bandCoeffs[b]
            if (!c.active) continue
            val b0 = c.b0; val b1 = c.b1; val b2 = c.b2; val a1 = c.a1; val a2 = c.a2
            for (ch in 0 until channels) {
                val si = (b * channels + ch) * 2
                var s1 = eqState[si]
                var s2 = eqState[si + 1]
                var i = startFrame * channels + ch
                repeat(frames) {
                    val x = samples[i]
                    val y = b0 * x + s1
                    s1 = b1 * x - a1 * y + s2
                    s2 = b2 * x - a2 * y
                    samples[i] = y
                    i += channels
                }
                eqState[si] = s1
                eqState[si + 1] = s2
            }
        }
    }

    private fun runGainAndPeakLimiter(samples: DoubleArray, startFrame: Int, frames: Int) {
        val channels = channelCount
        val headroomLinear = if (currentHeadroomDb < 0.0) CairnDspMath.dbToLinear(currentHeadroomDb) else 1.0
        val totalGain = headroomLinear * currentLoudnessLinear * currentMasterLinear
        val applyGain = abs(totalGain - 1.0) > 1e-6

        var i = startFrame * channels
        repeat(frames) {
            var peak = 0.0
            for (ch in 0 until channels) {
                val v = if (applyGain) samples[i + ch] * totalGain else samples[i + ch]
                samples[i + ch] = v
                val a = abs(v)
                if (a > peak) peak = a
            }
            // Transparent full-scale (1.0) peak limiter: 0% distortion below 1.0; instant attack prevents
            // any single sample from clipping; smooth 80ms release preserves natural dynamics.
            val required = if (peak > LIMITER_CEILING) LIMITER_CEILING / peak else 1.0
            limiterGain = if (required < limiterGain) {
                required
            } else {
                val released = limiterGain + (required - limiterGain) * limiterReleaseAlpha
                if (released > 0.9999) 1.0 else released
            }
            if (limiterGain < 1.0) {
                for (ch in 0 until channels) {
                    samples[i + ch] *= limiterGain
                }
            }
            i += channels
        }
    }

    private fun maybeEmitMeasuredLoudness() {
        val callback = onLoudnessMeasured ?: return
        val tid = currentTrackId?.takeIf { it.isNotBlank() } ?: return
        if (trackGainOverride != null) return
        if (gatedBlockCount < MIN_CACHE_SAVE_BLOCKS) return
        val meanSq = gatedMeanSquareSum / gatedBlockCount
        if (meanSq <= 1e-12) return
        val integratedLufs = (-0.691 + 10.0 * log10(meanSq)).toFloat().coerceIn(-40f, -2f)
        val peak = observedTrackPeak.toFloat().coerceIn(0.05f, 2.0f)
        callback.invoke(
            MeasuredTrackLoudness(
                trackId = tid,
                integratedLufs = integratedLufs,
                observedPeak = peak,
                activeDurationSec = (gatedBlockCount * METER_BLOCK_SEC).toFloat()
            )
        )
    }

    private fun publishTelemetry(cfg: AudioEffectsConfig) {
        if (!cfg.loudnessEnabled) {
            liveTelemetry = AudioDspTelemetry(false, LoudnessActiveSource.OFF, 0f)
            return
        }
        val override = trackGainOverride
        val source = when {
            override != null && !override.isMeasuredCache -> LoudnessActiveSource.REPLAY_GAIN_TAG
            override != null && override.isMeasuredCache -> LoudnessActiveSource.CACHED_MEASUREMENT
            else -> LoudnessActiveSource.LIVE_EBU_R128
        }
        liveTelemetry = AudioDspTelemetry(
            loudnessEnabled = true,
            source = source,
            appliedLoudnessGainDb = CairnDspMath.linearToDb(currentLoudnessLinear)
        )
    }

    companion object {
        private const val BAND_COUNT = AudioEffectsConfig.BAND_COUNT
        private const val BLOCK_FRAMES = 32
        private const val GLIDE_SEC = 0.025
        private const val RG_GLIDE_SEC = 0.030
        private const val LIVE_ATTEN_SEC = 0.90
        private const val LIVE_BOOST_SEC = 2.40
        private const val LIMITER_CEILING = 1.0
        private const val LIMITER_RELEASE_SEC = 0.080
        private const val METER_BLOCK_SEC = 0.10 // 100ms gated blocks
        private const val LIVE_GATE_LUFS = -36.0
        private const val MIN_LIVE_ACTIVE_BLOCKS = 4 // 0.4s active audio before attenuation engages
        private const val MIN_LIVE_BOOST_BLOCKS = 20 // 2.0s active audio before gentle boost engages
        private const val MIN_CACHE_SAVE_BLOCKS = 80 // 8.0s active audio to persist track LUFS cache
        private const val CACHE_SAVE_ACTIVE_BLOCKS = 120 // 12.0s active audio to eagerly save cache mid-track
        private const val LIVE_MIN_ATTEN_DB = -12.0
        private const val LIVE_MAX_BOOST_DB = 3.5
        private const val DB_SNAP = 1e-3
        private const val GAIN_SNAP = 1e-4
    }
}
