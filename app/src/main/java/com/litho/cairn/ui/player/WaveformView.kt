package com.litho.cairn.ui.player

import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils
import com.litho.cairn.R
import com.litho.cairn.theme.CairnPalette
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnThemeAware
import com.litho.cairn.player.AudioWaveformBus
import kotlin.math.exp

/**
 * Native-Vsync (60Hz–120Hz) blurred bottom audio spectrum visualizer with a prominent
 * center-high / edges-low Gaussian bell envelope. Pulls time-sliced frames directly
 * from [AudioWaveformBus] on every display frame.
 */
class WaveformView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr), CairnThemeAware {

    private val bandCount = AudioWaveformBus.BAND_COUNT
    private val barCount = 35
    private val targetLevels = FloatArray(bandCount)
    private val displayLevels = FloatArray(bandCount)

    private val bellEnvelope = FloatArray(barCount) { i ->
        val xNorm = (i / (barCount - 1).toFloat()) * 2f - 1f
        exp((-2.7f * xNorm * xNorm).toDouble()).toFloat()
    }
    private val bandIndex0 = IntArray(barCount)
    private val bandIndex1 = IntArray(barCount)
    private val bandFrac = FloatArray(barCount)

    init {
        val midIndex = (barCount - 1) / 2f
        for (i in 0 until barCount) {
            val distNorm = kotlin.math.abs(i - midIndex) / midIndex
            val bandPos = distNorm * (bandCount - 1)
            val b0 = bandPos.toInt().coerceIn(0, bandCount - 1)
            bandIndex0[i] = b0
            bandIndex1[i] = (b0 + 1).coerceIn(0, bandCount - 1)
            bandFrac[i] = bandPos - b0
        }
    }

    private var bus: AudioWaveformBus? = null
    private var isPlaying = false
    private var isAnimatingFrame = false
    private var lastFrameTimeMs = 0L
    private var baseColor: Int = CairnTheme.color(context, R.color.cairn_primary)
    private var energyEnvelope = 0f

    private val density = resources.displayMetrics.density

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private var cachedWidth = 0
    private var cachedHeight = 0

    init {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            setRenderEffect(
                RenderEffect.createBlurEffect(7f * density, 9f * density, Shader.TileMode.CLAMP)
            )
        } else {
            setLayerType(LAYER_TYPE_SOFTWARE, null)
            barPaint.maskFilter = BlurMaskFilter(8f * density, BlurMaskFilter.Blur.NORMAL)
            glowPaint.maskFilter = BlurMaskFilter(15f * density, BlurMaskFilter.Blur.NORMAL)
        }
    }

    private val frameRunnable = object : Runnable {
        override fun run() {
            val now = SystemClock.uptimeMillis()
            val dtMs = if (lastFrameTimeMs > 0L) (now - lastFrameTimeMs).coerceIn(1L, 48L).toFloat() else 16f
            lastFrameTimeMs = now

            if (isPlaying) {
                bus?.consumeFrame(dtMs, targetLevels)
            } else {
                targetLevels.fill(0f)
            }

            // Frame-rate independent exponential smoothing so 60Hz & 120Hz respond identically
            val attackFactor = (1f - exp((-dtMs / 18f).toDouble()).toFloat()).coerceIn(0.05f, 1f)
            val decayFactor = (1f - exp((-dtMs / 46f).toDouble()).toFloat()).coerceIn(0.03f, 1f)

            var needsAnotherFrame = false
            for (i in 0 until bandCount) {
                val target = targetLevels[i]
                val current = displayLevels[i]
                val diff = target - current
                if (kotlin.math.abs(diff) > 0.003f) {
                    val alpha = if (diff > 0f) attackFactor else decayFactor
                    displayLevels[i] = current + diff * alpha
                    needsAnotherFrame = true
                } else {
                    displayLevels[i] = target
                }
            }

            val targetEnergy = if (isPlaying) 1f else 0f
            val energyDiff = targetEnergy - energyEnvelope
            if (kotlin.math.abs(energyDiff) > 0.008f) {
                val eFactor = (1f - exp((-dtMs / 80f).toDouble()).toFloat()).coerceIn(0.03f, 1f)
                energyEnvelope += energyDiff * eFactor
                needsAnotherFrame = true
            } else {
                energyEnvelope = targetEnergy
            }

            invalidate()
            if (needsAnotherFrame || isPlaying) {
                postOnAnimation(this)
            } else {
                isAnimatingFrame = false
                lastFrameTimeMs = 0L
            }
        }
    }

    fun attachBus(waveformBus: AudioWaveformBus?) {
        this.bus = waveformBus
        if (isPlaying) ensureAnimationLoop()
    }

    fun setBarColor(@ColorInt color: Int) {
        if (baseColor != color) {
            baseColor = color
            rebuildShaders()
            invalidate()
        }
    }

    override fun onCairnThemeChanged(from: CairnPalette, to: CairnPalette) {
        setBarColor(CairnTheme.color(context, R.color.cairn_primary))
    }

    fun setPlaying(playing: Boolean) {
        if (isPlaying == playing) return
        isPlaying = playing
        if (!playing) {
            targetLevels.fill(0f)
        }
        ensureAnimationLoop()
    }

    fun updateLevels(levels: FloatArray) {
        val count = minOf(levels.size, bandCount)
        for (i in 0 until count) {
            targetLevels[i] = levels[i].coerceIn(0f, 1f)
        }
        ensureAnimationLoop()
    }

    fun reset() {
        isPlaying = false
        energyEnvelope = 0f
        lastFrameTimeMs = 0L
        targetLevels.fill(0f)
        displayLevels.fill(0f)
        removeCallbacks(frameRunnable)
        isAnimatingFrame = false
        invalidate()
    }

    private fun ensureAnimationLoop() {
        if (!isAttachedToWindow || visibility != VISIBLE) return
        if (!isAnimatingFrame) {
            isAnimatingFrame = true
            lastFrameTimeMs = SystemClock.uptimeMillis()
            postOnAnimation(frameRunnable)
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        cachedWidth = w
        cachedHeight = h
        rebuildShaders()
    }

    private fun rebuildShaders() {
        if (cachedWidth <= 0 || cachedHeight <= 0) return
        val bottomAlpha = ColorUtils.setAlphaComponent(baseColor, 175)
        val midAlpha = ColorUtils.setAlphaComponent(baseColor, 98)
        val glowBottom = ColorUtils.setAlphaComponent(baseColor, 92)

        barPaint.shader = LinearGradient(
            0f,
            cachedHeight.toFloat(),
            0f,
            0f,
            intArrayOf(bottomAlpha, midAlpha, Color.TRANSPARENT),
            floatArrayOf(0f, 0.58f, 1f),
            Shader.TileMode.CLAMP
        )
        glowPaint.shader = LinearGradient(
            0f,
            cachedHeight.toFloat(),
            0f,
            0f,
            intArrayOf(glowBottom, Color.TRANSPARENT),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility != VISIBLE) {
            removeCallbacks(frameRunnable)
            isAnimatingFrame = false
            lastFrameTimeMs = 0L
        } else if (isPlaying) {
            ensureAnimationLoop()
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(frameRunnable)
        isAnimatingFrame = false
        lastFrameTimeMs = 0L
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val slotW = w / barCount
        val barW = slotW * 0.62f
        val cornerR = barW * 0.5f
        val minBarH = h * (0.04f * energyEnvelope)
        val maxPeakH = h * 0.94f

        for (i in 0 until barCount) {
            val bell = bellEnvelope[i]
            val b0 = bandIndex0[i]
            val b1 = bandIndex1[i]
            val frac = bandFrac[i]
            val bandLevel = displayLevels[b0] * (1f - frac) + displayLevels[b1] * frac

            val effective = (0.10f * energyEnvelope + bandLevel * 0.92f).coerceIn(0f, 1f)
            val barH = (minBarH + (maxPeakH - minBarH) * bell * effective)
                .coerceIn(0f, maxPeakH)

            val cx = (i + 0.5f) * slotW
            val left = cx - barW * 0.5f
            val right = cx + barW * 0.5f
            val top = h - barH

            if (barH > 1f) {
                canvas.drawRoundRect(
                    left - barW * 0.35f,
                    (h - barH * 1.12f).coerceAtLeast(0f),
                    right + barW * 0.35f,
                    h + cornerR,
                    cornerR,
                    cornerR,
                    glowPaint
                )
                canvas.drawRoundRect(
                    left,
                    top,
                    right,
                    h + cornerR,
                    cornerR,
                    cornerR,
                    barPaint
                )
            }
        }
    }
}
