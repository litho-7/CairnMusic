package com.litho.cairn.player

import java.io.ByteArrayOutputStream
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioDspTest {

    @Test
    fun `volume perceptual gain curve covers mute, attenuation, unity, and boost`() {
        assertEquals(0f, AudioEffectsConfig(musicVolumePercent = 0).masterGainLinear(), 1e-5f)
        val half = AudioEffectsConfig(musicVolumePercent = 50).masterGainLinear()
        assertTrue("50% should perceptually attenuate below 0.5 linear (was $half)", half in 0.25f..0.35f)
        assertEquals(1f, AudioEffectsConfig(musicVolumePercent = 100).masterGainLinear(), 1e-5f)
        val maxBoost = AudioEffectsConfig(musicVolumePercent = 150).masterGainLinear()
        assertEquals(1.99526f, maxBoost, 0.01f)
    }

    @Test
    fun `neutral engine reports bit-exact bypass and leaves hot 0_98 peak completely untouched`() {
        val engine = CairnAudioDspEngine(AudioEffectsConfig())
        engine.configure(48_000, 2)
        assertTrue(engine.isBitExactBypassed())

        // Even when actively processed with loudness OFF and flat EQ, peaks up to 0.98 must suffer
        // zero nonlinear waveshaping distortion (unlike the old 0.90 tanh shaper).
        val samples = generateStereoSine(48_000, 2_400, freqHz = 1_000.0, amplitude = 0.98)
        val original = samples.copyOf()
        engine.process(samples, 2_400)
        for (i in samples.indices) {
            assertEquals(original[i], samples[i], 1e-12)
        }
    }

    @Test
    fun `automatic EQ peak headroom prevents clipping on heavy bass boost`() {
        val heavyBass = MutableList(AudioEffectsConfig.BAND_COUNT) { 0f }.apply {
            this[0] = 12f
            this[1] = 10f
            this[2] = 8f
        }
        val engine = CairnAudioDspEngine(
            AudioEffectsConfig(
                equalizerEnabled = true,
                eqPresetId = EqPreset.CUSTOM.id,
                eqBandGainsDb = heavyBass
            )
        )
        engine.configure(48_000, 2)
        assertFalse(engine.isBitExactBypassed())

        val samples = generateStereoSine(48_000, 4_800, freqHz = 62.0, amplitude = 0.95)
        engine.process(samples, 4_800)

        val maxPeak = samples.maxOf { abs(it) }
        assertTrue("Auto headroom + full-scale limiter must keep peaks <= 1.0 (was $maxPeak)", maxPeak <= 1.0001)
    }

    @Test
    fun `quiet intro followed by sudden loud chorus drop never clips or blasts under live loudness`() {
        val sampleRate = 48_000
        val engine = CairnAudioDspEngine(
            AudioEffectsConfig(
                loudnessEnabled = true,
                loudnessTargetLufs = LoudnessTarget.NORMAL.lufs
            )
        )
        engine.configure(sampleRate, 2)
        engine.onTrackChanged("online:dynamic_test")

        // 3 seconds of quiet intro (~ -28 dBFS)
        val introFrames = sampleRate * 3
        val intro = generateStereoSine(sampleRate, introFrames, freqHz = 440.0, amplitude = 0.04)
        engine.process(intro, introFrames)

        // Sudden loud chorus drop at 0.96 peak (~ -0.35 dBFS)
        val chorusFrames = sampleRate * 2
        val chorus = generateStereoSine(sampleRate, chorusFrames, freqHz = 1_000.0, amplitude = 0.96)
        engine.process(chorus, chorusFrames)

        val maxChorusPeak = chorus.maxOf { abs(it) }
        assertTrue("Sudden loud chorus must never exceed 1.0 full scale (was $maxChorusPeak)", maxChorusPeak <= 1.0001)

        // Steady-state loud chorus should be smoothly attenuated toward -14 LUFS rather than blasted.
        val tailRms = measureTailRms(chorus, lastSamples = sampleRate / 2)
        val inRms = 0.96 / sqrt(2.0)
        assertTrue("Loud chorus steady-state RMS ($tailRms) should be attenuated below raw RMS ($inRms)", tailRms < inRms * 0.75)
    }

    @Test
    fun `replaygain override applies exact constant attenuation and cached measurement persists`() {
        val sampleRate = 48_000
        val frames = 4_800
        val engine = CairnAudioDspEngine(
            AudioEffectsConfig(
                loudnessEnabled = true,
                loudnessTargetLufs = -18.0f
            )
        )
        engine.configure(sampleRate, 2)
        engine.onTrackChanged("local:rg_test")
        engine.setTrackReplayGain(
            "local:rg_test",
            ReplayGainInfo(trackGainDb = -6.0f, trackPeak = null, referenceLufs = -18.0f)
        )
        engine.resetForFlush()

        val samples = generateStereoSine(sampleRate, frames, freqHz = 440.0, amplitude = 0.5)
        engine.process(samples, frames)

        val outRms = measureTailRms(samples, lastSamples = frames)
        val inRms = 0.5 / sqrt(2.0)
        val ratio = outRms / inRms
        assertTrue("Expected -6dB ReplayGain to halve RMS (~0.5, was $ratio)", ratio in 0.48..0.52)

        // Verify cached measured loudness helper maps LUFS cleanly to target gain.
        val cached = ReplayGainInfo.fromMeasuredLoudness(integratedLufs = -8.0f, observedPeak = 0.98f)
        val gainAtMinus14 = cached.computeLinearGain(targetLufs = -14.0f)
        assertEquals(0.5012f, gainAtMinus14, 0.01f)
    }

    @Test
    fun `replaygain parser extracts ID3v2 TXXX and FLAC VorbisComment gain and peak`() {
        val id3 = buildId3v2WithTxxx(
            "REPLAYGAIN_TRACK_GAIN" to "-6.50 dB",
            "REPLAYGAIN_TRACK_PEAK" to "0.9500"
        )
        val parsedId3 = ReplayGainParser.parseBytes(id3)
        assertNotNull(parsedId3)
        assertEquals(-6.5f, parsedId3!!.trackGainDb, 0.01f)
        assertEquals(0.95f, parsedId3.trackPeak!!, 0.01f)

        val flac = buildFlacWithVorbisComments(
            "ARTIST=Test",
            "REPLAYGAIN_TRACK_GAIN=+3.25 dB",
            "REPLAYGAIN_TRACK_PEAK=0.80"
        )
        val parsedFlac = ReplayGainParser.parseBytes(flac)
        assertNotNull(parsedFlac)
        assertEquals(3.25f, parsedFlac!!.trackGainDb, 0.01f)
        assertEquals(0.80f, parsedFlac.trackPeak!!, 0.01f)

        val opusR128 = buildFlacWithVorbisComments("R128_TRACK_GAIN=-512")
        val parsedR128 = ReplayGainParser.parseBytes(opusR128)
        assertNotNull(parsedR128)
        assertEquals(-2.0f, parsedR128!!.trackGainDb, 0.01f)
        assertEquals(-23.0f, parsedR128.referenceLufs, 0.01f)

        assertNull(ReplayGainParser.parseBytes("not audio header".toByteArray()))
    }

    private fun generateStereoSine(
        sampleRate: Int,
        frames: Int,
        freqHz: Double,
        amplitude: Double
    ): DoubleArray {
        val out = DoubleArray(frames * 2)
        for (i in 0 until frames) {
            val v = sin(2.0 * PI * freqHz * i / sampleRate) * amplitude
            out[i * 2] = v
            out[i * 2 + 1] = v
        }
        return out
    }

    private fun measureTailRms(samples: DoubleArray, lastSamples: Int): Double {
        val start = (samples.size - lastSamples).coerceAtLeast(0)
        var sumSq = 0.0
        var count = 0
        for (i in start until samples.size) {
            sumSq += samples[i] * samples[i]
            count++
        }
        return if (count > 0) sqrt(sumSq / count) else 0.0
    }

    private fun buildId3v2WithTxxx(vararg entries: Pair<String, String>): ByteArray {
        val body = ByteArrayOutputStream()
        for ((k, v) in entries) {
            val payload = ByteArrayOutputStream()
            payload.write(3)
            payload.write(k.toByteArray(Charsets.UTF_8))
            payload.write(0)
            payload.write(v.toByteArray(Charsets.UTF_8))
            val bytes = payload.toByteArray()
            body.write("TXXX".toByteArray(Charsets.ISO_8859_1))
            val sz = bytes.size
            body.write((sz ushr 24) and 0xFF)
            body.write((sz ushr 16) and 0xFF)
            body.write((sz ushr 8) and 0xFF)
            body.write(sz and 0xFF)
            body.write(0)
            body.write(0)
            body.write(bytes)
        }
        val bodyBytes = body.toByteArray()
        val sz = bodyBytes.size
        val out = ByteArrayOutputStream()
        out.write("ID3".toByteArray(Charsets.ISO_8859_1))
        out.write(3)
        out.write(0)
        out.write(0)
        out.write((sz ushr 21) and 0x7F)
        out.write((sz ushr 14) and 0x7F)
        out.write((sz ushr 7) and 0x7F)
        out.write(sz and 0x7F)
        out.write(bodyBytes)
        return out.toByteArray()
    }

    private fun buildFlacWithVorbisComments(vararg comments: String): ByteArray {
        val vc = ByteArrayOutputStream()
        val vendor = "CairnTest".toByteArray(Charsets.UTF_8)
        writeLe32(vc, vendor.size)
        vc.write(vendor)
        writeLe32(vc, comments.size)
        for (c in comments) {
            val b = c.toByteArray(Charsets.UTF_8)
            writeLe32(vc, b.size)
            vc.write(b)
        }
        val vcBytes = vc.toByteArray()
        val out = ByteArrayOutputStream()
        out.write("fLaC".toByteArray(Charsets.ISO_8859_1))
        out.write(0x84)
        out.write((vcBytes.size ushr 16) and 0xFF)
        out.write((vcBytes.size ushr 8) and 0xFF)
        out.write(vcBytes.size and 0xFF)
        out.write(vcBytes)
        return out.toByteArray()
    }

    @Test
    fun `custom eq preset codec round trip clamps bands and resolves display labels`() {
        val original = listOf(
            CustomEqPreset(
                id = "rock",
                name = "摇滚微调",
                bandsDb = listOf(5f, 3.5f, 1.5f, -1f, -1.5f, 0.5f, 2.5f, 3.5f, 4f, 3.5f),
                updatedAtMs = 1_699_999_999_000L
            ),
            CustomEqPreset(
                id = "user:night_vocal",
                name = "深夜 \"人声\"",
                bandsDb = listOf(-2f, -1f, 0f, 2.5f, 4f, 3.5f, 2f, 0.5f, -0.5f, -1.5f),
                updatedAtMs = 1_700_000_000_000L
            ),
            CustomEqPreset(
                id = "user:bass_boost",
                name = "低频增强",
                bandsDb = listOf(15f, 6f, 3f, 0f, 0f, 0f, 0f, 0f, 0f, -14f),
                updatedAtMs = 1_700_000_005_000L
            )
        )
        val encoded = CustomEqPresetCodec.encode(original)
        val decoded = CustomEqPresetCodec.decode(encoded)
        assertEquals(3, decoded.size)
        assertEquals("rock", decoded[0].id)
        assertTrue(decoded[0].isDefaultScheme)
        assertEquals("摇滚微调", decoded[0].name)
        assertEquals("user:night_vocal", decoded[1].id)
        assertFalse(decoded[1].isDefaultScheme)
        assertEquals("深夜 \"人声\"", decoded[1].name)
        assertEquals(original[1].bandsDb, decoded[1].bandsDb)
        assertEquals(12f, decoded[2].bandsDb[0], 0.01f)
        assertEquals(-12f, decoded[2].bandsDb[9], 0.01f)

        val editedBuiltInCfg = AudioEffectsConfig(equalizerEnabled = true, eqPresetId = "rock")
        assertEquals("摇滚微调", editedBuiltInCfg.resolvePresetLabel(decoded))
        val cfg = AudioEffectsConfig(equalizerEnabled = true, eqPresetId = "user:night_vocal")
        assertEquals("深夜 \"人声\"", cfg.resolvePresetLabel(decoded))
        assertEquals("深夜 \"人声\"", cfg.formatSummary(decoded))
        assertEquals(EqPreset.CUSTOM.label, cfg.resolvePresetLabel(emptyList()))
    }

    private fun writeLe32(out: ByteArrayOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 24) and 0xFF)
    }
}
