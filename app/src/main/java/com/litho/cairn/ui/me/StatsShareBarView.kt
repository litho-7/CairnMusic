package com.litho.cairn.ui.me

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import com.litho.cairn.theme.CairnPalette
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnThemeAware
import com.litho.cairn.theme.Role
import com.litho.cairn.ui.common.CairnMotion

/**
 * Editorial proportional frequency hairline bar for ranked listening rows.
 *
 * Draws a whisper-quiet baseline rule spanning the text column, overlaid on the left with a
 * theme-adaptive proportional bar weighted by rank tier.
 */
class StatsShareBarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr), CairnThemeAware {

    enum class Tier {
        LEAD,
        PODIUM,
        STANDARD
    }

    private val density = resources.displayMetrics.density
    private val trackHeightPx = 1f * density
    private val fillHeightPx = 2f * density
    private val fillRadiusPx = 1f * density

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val drawRect = RectF()

    @ColorInt private var primaryColor = 0
    @ColorInt private var secondaryColor = 0
    @ColorInt private var dividerColor = 0
    @ColorInt private var backgroundColor = 0
    private var isDark = false

    private var tier: Tier = Tier.STANDARD
    private var targetFraction: Float = 0f
    private var currentFraction: Float = 0f
    private var isHeldForEntrance: Boolean = false
    private var fillAnimator: ValueAnimator? = null
    private val entranceFallbackRunnable = Runnable {
        if (isHeldForEntrance) {
            cancelAndSettle()
        }
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        applyPalette(CairnTheme.palette(context))
    }

    fun setShare(
        fraction: Float,
        tier: Tier,
        animate: Boolean = false,
        startDelayMs: Long = 0L
    ) {
        this.tier = tier
        targetFraction = fraction.coerceIn(0f, 1f)
        isHeldForEntrance = false
        removeCallbacks(entranceFallbackRunnable)
        updatePaintColors()
        cancelAnimatorOnly()

        if (!animate || targetFraction <= 0f || !CairnMotion.areAnimatorsEnabled(context)) {
            currentFraction = targetFraction
            invalidate()
            return
        }

        startFillAnimation(startDelayMs = startDelayMs, durationMs = ENTER_DURATION_MS)
    }

    /**
     * Keeps the fill bar retracted at 0 while the Activity transition completes so bars never
     * animate ahead of the masthead metrics.
     */
    fun holdForEntrance(
        fraction: Float,
        tier: Tier,
        fallbackMs: Long = ENTRANCE_HOLD_TIMEOUT_MS
    ) {
        this.tier = tier
        targetFraction = fraction.coerceIn(0f, 1f)
        updatePaintColors()
        cancelAnimatorOnly()

        if (targetFraction <= 0f || !CairnMotion.areAnimatorsEnabled(context)) {
            isHeldForEntrance = false
            removeCallbacks(entranceFallbackRunnable)
            currentFraction = targetFraction
            invalidate()
            return
        }

        isHeldForEntrance = true
        currentFraction = 0f
        removeCallbacks(entranceFallbackRunnable)
        postDelayed(entranceFallbackRunnable, fallbackMs)
        invalidate()
    }

    /** Starts a previously held bar reveal without replaying if the fallback already settled it. */
    fun playHeldEntrance(
        startDelayMs: Long = 0L,
        durationMs: Long = ENTER_DURATION_MS
    ) {
        if (!isHeldForEntrance) return
        isHeldForEntrance = false
        removeCallbacks(entranceFallbackRunnable)
        if (targetFraction <= 0f || !CairnMotion.areAnimatorsEnabled(context)) {
            currentFraction = targetFraction
            invalidate()
            return
        }
        startFillAnimation(startDelayMs = startDelayMs, durationMs = durationMs)
    }

    private fun startFillAnimation(startDelayMs: Long, durationMs: Long) {
        currentFraction = 0f
        invalidate()
        var cancelled = false
        fillAnimator = ValueAnimator.ofFloat(0f, targetFraction).apply {
            this.startDelay = startDelayMs
            this.duration = durationMs
            interpolator = FastOutSlowInInterpolator()
            addUpdateListener { anim ->
                currentFraction = anim.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (!cancelled) {
                        currentFraction = targetFraction
                        invalidate()
                    }
                    fillAnimator = null
                }
            })
            start()
        }
    }

    fun cancelAndSettle() {
        isHeldForEntrance = false
        removeCallbacks(entranceFallbackRunnable)
        cancelAnimatorOnly()
        if (currentFraction != targetFraction) {
            currentFraction = targetFraction
            invalidate()
        }
    }

    private fun cancelAnimatorOnly() {
        fillAnimator?.cancel()
        fillAnimator = null
    }

    override fun onCairnThemeChanged(from: CairnPalette, to: CairnPalette) {
        applyPalette(to)
        invalidate()
    }

    private fun applyPalette(palette: CairnPalette) {
        primaryColor = palette[Role.PRIMARY]
        secondaryColor = palette[Role.SECONDARY]
        dividerColor = palette[Role.DIVIDER]
        backgroundColor = palette[Role.BACKGROUND]
        isDark = ColorUtils.calculateLuminance(backgroundColor) < 0.5
        updatePaintColors()
    }

    private fun updatePaintColors() {
        trackPaint.color = ColorUtils.setAlphaComponent(
            dividerColor,
            if (isDark) 0xA8 else 0xB8
        )
        fillPaint.color = when (tier) {
            Tier.LEAD -> primaryColor
            Tier.PODIUM -> ColorUtils.blendARGB(primaryColor, secondaryColor, 0.35f)
            Tier.STANDARD -> ColorUtils.blendARGB(
                primaryColor,
                dividerColor,
                if (isDark) 0.48f else 0.52f
            )
        }
    }

    override fun onDraw(canvas: Canvas) {
        val left = paddingLeft.toFloat()
        val right = (width - paddingRight).toFloat()
        val contentWidth = right - left
        if (contentWidth <= 0f || height <= 0) return

        val centerY = height * 0.5f

        val trackHalf = trackHeightPx * 0.5f
        drawRect.set(left, centerY - trackHalf, right, centerY + trackHalf)
        canvas.drawRect(drawRect, trackPaint)

        if (currentFraction > 0.001f) {
            val fillWidth = (contentWidth * currentFraction).coerceAtLeast(fillHeightPx * 1.5f)
            val fillRight = (left + fillWidth).coerceAtMost(right)
            val fillHalf = fillHeightPx * 0.5f
            drawRect.set(left, centerY - fillHalf, fillRight, centerY + fillHalf)
            canvas.drawRoundRect(drawRect, fillRadiusPx, fillRadiusPx, fillPaint)
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(entranceFallbackRunnable)
        isHeldForEntrance = false
        cancelAnimatorOnly()
    }

    companion object {
        private const val ENTER_DURATION_MS = 320L
        private const val ENTRANCE_HOLD_TIMEOUT_MS = 1500L
    }
}
