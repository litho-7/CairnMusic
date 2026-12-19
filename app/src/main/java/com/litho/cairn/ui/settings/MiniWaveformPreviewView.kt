package com.litho.cairn.ui.settings

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import com.litho.cairn.R
import com.litho.cairn.theme.CairnPalette
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnThemeAware
import com.litho.cairn.theme.Role
import kotlin.math.abs
import kotlin.math.sin

/**
 * Lightweight symmetric bar waveform preview for the Player settings screen.
 * Produces gentle ambient motion without attaching to any audio session.
 */
class MiniWaveformPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr), CairnThemeAware {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val barCount = 29
    private var customBarColor: Int? = null
    private var phase = 0f
    private var animator: ValueAnimator? = null
    private var animationsAllowed = false

    init {
        resolveBarColor()
    }

    fun setBarColor(color: Int?) {
        customBarColor = color
        resolveBarColor()
        invalidate()
    }

    fun setAnimating(allowed: Boolean) {
        animationsAllowed = allowed
        updateAnimatorState()
    }

    override fun onCairnThemeChanged(from: CairnPalette, to: CairnPalette) {
        if (customBarColor == null) {
            resolveBarColor(to[Role.PRIMARY])
            invalidate()
        }
    }

    private fun resolveBarColor(overrideBase: Int? = null) {
        val base = overrideBase ?: customBarColor ?: CairnTheme.color(context, R.color.cairn_primary)
        paint.color = Color.argb(
            84,
            Color.red(base),
            Color.green(base),
            Color.blue(base)
        )
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        updateAnimatorState()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateAnimatorState()
    }

    override fun onDetachedFromWindow() {
        stopAnimator()
        super.onDetachedFromWindow()
    }

    private fun updateAnimatorState() {
        val shouldRun = animationsAllowed && isAttachedToWindow && visibility == VISIBLE
        if (shouldRun) {
            if (animator == null) {
                animator = ValueAnimator.ofFloat(0f, (Math.PI * 2.0).toFloat()).apply {
                    duration = 3200L
                    repeatCount = ValueAnimator.INFINITE
                    interpolator = LinearInterpolator()
                    addUpdateListener {
                        phase = it.animatedValue as Float
                        invalidate()
                    }
                    start()
                }
            }
        } else {
            stopAnimator()
        }
    }

    private fun stopAnimator() {
        animator?.cancel()
        animator = null
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val density = resources.displayMetrics.density
        val slotWidth = w / barCount
        val barWidth = (slotWidth * 0.56f).coerceAtLeast(2f * density)
        val radius = barWidth / 2f
        val mid = (barCount - 1) / 2f
        val maxHeight = h * 0.85f
        val minHeight = 4f * density

        for (i in 0 until barCount) {
            val dist = abs(i - mid) / mid
            val envelope = (1f - dist * dist * 0.82f).coerceAtLeast(0.18f)
            val wave = 0.55f + 0.45f * (0.5f + 0.5f * sin(phase + i * 0.55f)).toFloat()
            val barH = (maxHeight * envelope * wave).coerceAtLeast(minHeight)
            val left = i * slotWidth + (slotWidth - barWidth) / 2f
            val top = h - barH
            canvas.drawRoundRect(left, top, left + barWidth, h + radius, radius, radius, paint)
        }
    }
}
