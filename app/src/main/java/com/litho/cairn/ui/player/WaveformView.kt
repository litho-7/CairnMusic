package com.litho.cairn.ui.player

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import androidx.annotation.ColorInt
import androidx.core.content.ContextCompat
import com.litho.cairn.R
import com.litho.cairn.player.AudioWaveformBus

/**
 * Minimalist MD2-styled 24-bar centered audio waveform visualizer.
 * Smoothly interpolates toward live spectrum targets while playing and rests quietly when paused.
 */
class WaveformView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val barCount = AudioWaveformBus.BAND_COUNT
    private val targetLevels = FloatArray(barCount)
    private val displayLevels = FloatArray(barCount)
    private var isPlaying = false
    private var isAnimatingFrame = false

    private val density = resources.displayMetrics.density
    private val barWidthPx = 3f * density
    private val minBarHeightPx = 3f * density
    private val cornerRadiusPx = 1.5f * density

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = ContextCompat.getColor(context, R.color.cairn_secondary)
    }

    private val frameRunnable = object : Runnable {
        override fun run() {
            var needsAnotherFrame = false
            for (i in 0 until barCount) {
                val target = if (isPlaying) targetLevels[i] else 0f
                val current = displayLevels[i]
                val diff = target - current
                if (kotlin.math.abs(diff) > 0.008f) {
                    displayLevels[i] = current + diff * if (diff > 0f) 0.42f else 0.22f
                    needsAnotherFrame = true
                } else {
                    displayLevels[i] = target
                }
            }
            invalidate()
            if (needsAnotherFrame || isPlaying) {
                postOnAnimation(this)
            } else {
                isAnimatingFrame = false
            }
        }
    }

    fun setBarColor(@ColorInt color: Int) {
        if (paint.color != color) {
            paint.color = color
            invalidate()
        }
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
        val count = minOf(levels.size, barCount)
        for (i in 0 until count) {
            targetLevels[i] = levels[i].coerceIn(0f, 1f)
        }
        ensureAnimationLoop()
    }

    fun reset() {
        isPlaying = false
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
            postOnAnimation(frameRunnable)
        }
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility != VISIBLE) {
            removeCallbacks(frameRunnable)
            isAnimatingFrame = false
        } else if (isPlaying) {
            ensureAnimationLoop()
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(frameRunnable)
        isAnimatingFrame = false
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val availW = (width - paddingLeft - paddingRight).toFloat()
        val availH = (height - paddingTop - paddingBottom).toFloat()
        if (availW <= 0f || availH <= 0f) return

        val totalBarsWidth = barCount * barWidthPx
        val gap = ((availW - totalBarsWidth) / (barCount - 1).coerceAtLeast(1)).coerceAtLeast(2f * density)
        val contentWidth = totalBarsWidth + gap * (barCount - 1)
        val startX = paddingLeft + (availW - contentWidth) / 2f
        val centerY = paddingTop + availH / 2f

        for (i in 0 until barCount) {
            val level = displayLevels[i]
            // Subtle symmetrical weighting so outer bars taper cleanly
            val distFromCenter = kotlin.math.abs(i - (barCount - 1) / 2f) / ((barCount - 1) / 2f)
            val envelope = 1f - distFromCenter * 0.22f
            val h = (minBarHeightPx + (availH - minBarHeightPx) * level * envelope)
                .coerceIn(minBarHeightPx, availH)
            val left = startX + i * (barWidthPx + gap)
            val top = centerY - h / 2f
            paint.alpha = (110 + (level * 145).toInt()).coerceIn(110, 255)
            canvas.drawRoundRect(
                left,
                top,
                left + barWidthPx,
                top + h,
                cornerRadiusPx,
                cornerRadiusPx,
                paint
            )
        }
    }
}
