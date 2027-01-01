package com.litho.cairn.ui.settings

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.core.graphics.ColorUtils
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import com.litho.cairn.R
import com.litho.cairn.player.AudioEffectsConfig
import com.litho.cairn.theme.CairnPalette
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnThemeAware
import com.litho.cairn.theme.CairnTypography
import com.litho.cairn.ui.common.CairnMotion
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * MD2 music volume slider aligned with the app's standard Material Slider metrics
 * (3dp track, solid 6dp circular thumb, 16dp press halo):
 * - 0%..100% spans the left 60% of the track (default 100% rests at the 60% anchor).
 * - 100%..150% spans the right 40% warning boost region tinted with error color.
 * - Tapping the 100% anchor tick or label snaps directly back to 100%.
 */
class MusicVolumeSliderView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr), CairnThemeAware {

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private val minValue = AudioEffectsConfig.MIN_VOLUME_PERCENT
    private val anchorValue = AudioEffectsConfig.DEFAULT_VOLUME_PERCENT
    private val maxValue = AudioEffectsConfig.MAX_VOLUME_PERCENT

    private var currentPercent: Int = anchorValue
    private var displayedPercent: Float = anchorValue.toFloat()
    private var valueAnimator: ValueAnimator? = null

    private var isDragging = false
    private var downX = 0f
    private var downNearAnchor = false
    private var snappedAnchorDuringDrag = false

    var onVolumeChanged: ((percent: Int, fromUser: Boolean) -> Unit)? = null

    val volumePercent: Int
        get() = currentPercent

    private val inactiveNormalPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val inactiveWarnPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val activeNormalPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val activeWarnPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val anchorTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 1.5f * density
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val scaleLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 10.5f, resources.displayMetrics)
        fontFeatureSettings = "tnum"
    }
    private val anchorLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11f, resources.displayMetrics)
        fontFeatureSettings = "tnum"
    }

    private val trackRect = RectF()

    private var colorPrimary = 0
    private var colorError = 0
    private var colorDivider = 0
    private var colorTextPrimary = 0
    private var colorTextSecondary = 0

    // Match app's MD2 Slider dimensions (playerSeekBar & sliderMediaVolume): 3dp track, 6dp thumb, 16dp halo.
    private val horizontalInsetPx = 16f * density
    private val trackHeightPx = 3f * density
    private val trackRadiusPx = trackHeightPx * 0.5f
    private val trackCenterOffsetY = 20f * density
    private val anchorTickHalfHeightPx = 5.5f * density
    private val anchorHitRadiusPx = 24f * density
    private val thumbRadiusPx = 6f * density
    private val activeThumbRadiusPx = 7f * density
    private val haloRadiusPx = 16f * density

    init {
        isClickable = true
        isFocusable = true
        refreshThemeColors()
        updateContentDescription()
    }

    fun setVolumePercent(percent: Int, animate: Boolean = false) {
        val clamped = percent.coerceIn(minValue, maxValue)
        if (clamped == currentPercent && !isDragging && valueAnimator == null) {
            displayedPercent = clamped.toFloat()
            invalidate()
            return
        }
        applyValue(clamped, animate = animate, fromUser = false)
    }

    private fun applyValue(percent: Int, animate: Boolean, fromUser: Boolean) {
        val clamped = percent.coerceIn(minValue, maxValue)
        val changed = clamped != currentPercent
        currentPercent = clamped
        updateContentDescription()
        valueAnimator?.cancel()
        valueAnimator = null

        if (!animate || !isLaidOut || !CairnMotion.areAnimatorsEnabled(context)) {
            displayedPercent = clamped.toFloat()
            invalidate()
        } else {
            val start = displayedPercent
            val target = clamped.toFloat()
            valueAnimator = ValueAnimator.ofFloat(start, target).apply {
                duration = 160L
                interpolator = FastOutSlowInInterpolator()
                addUpdateListener { anim ->
                    displayedPercent = anim.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }
        if (changed) {
            onVolumeChanged?.invoke(clamped, fromUser)
        }
    }

    override fun onCairnThemeChanged(from: CairnPalette, to: CairnPalette) {
        refreshThemeColors()
        invalidate()
    }

    private fun refreshThemeColors() {
        colorPrimary = CairnTheme.color(context, R.color.cairn_primary)
        colorError = CairnTheme.color(context, R.color.cairn_error)
        colorDivider = CairnTheme.color(context, R.color.cairn_divider)
        colorTextPrimary = CairnTheme.color(context, R.color.cairn_text_primary)
        colorTextSecondary = CairnTheme.color(context, R.color.cairn_text_secondary)

        inactiveNormalPaint.color = colorDivider
        inactiveWarnPaint.color = ColorUtils.setAlphaComponent(colorError, 0x3D)
        activeNormalPaint.color = colorPrimary
        activeWarnPaint.color = colorError
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredH = (52f * density).roundToInt() + paddingTop + paddingBottom
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = resolveSize(desiredH, heightMeasureSpec)
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val trackLeft = paddingLeft + horizontalInsetPx
        val trackRight = (width - paddingRight - horizontalInsetPx).coerceAtLeast(trackLeft + 10f)
        val trackWidth = trackRight - trackLeft
        val trackY = paddingTop + trackCenterOffsetY
        val halfTrackH = trackHeightPx * 0.5f

        val anchorX = trackLeft + trackWidth * ANCHOR_FRACTION
        val thumbFraction = percentToFraction(displayedPercent)
        val thumbX = trackLeft + trackWidth * thumbFraction
        val isBoost = displayedPercent > anchorValue + 0.5f

        // Base inactive track: 0..100% standard divider + 100..150% subtle warning tint.
        trackRect.set(trackLeft, trackY - halfTrackH, anchorX, trackY + halfTrackH)
        canvas.drawRoundRect(trackRect, trackRadiusPx, trackRadiusPx, inactiveNormalPaint)
        trackRect.set(anchorX, trackY - halfTrackH, trackRight, trackY + halfTrackH)
        canvas.drawRoundRect(trackRect, trackRadiusPx, trackRadiusPx, inactiveWarnPaint)

        // Active fill: primary up to 100%, warning error color beyond 100%.
        val normalEnd = min(thumbX, anchorX)
        if (normalEnd > trackLeft + 0.5f) {
            trackRect.set(trackLeft, trackY - halfTrackH, normalEnd, trackY + halfTrackH)
            canvas.drawRoundRect(trackRect, trackRadiusPx, trackRadiusPx, activeNormalPaint)
        }
        if (thumbX > anchorX + 0.5f) {
            trackRect.set(anchorX, trackY - halfTrackH, thumbX, trackY + halfTrackH)
            canvas.drawRoundRect(trackRect, trackRadiusPx, trackRadiusPx, activeWarnPaint)
        }

        // Crisp 100% anchor tick mark.
        anchorTickPaint.color = when {
            isBoost -> colorError
            currentPercent != anchorValue -> colorPrimary
            else -> ColorUtils.setAlphaComponent(colorTextPrimary, 0x88)
        }
        canvas.drawLine(
            anchorX,
            trackY - anchorTickHalfHeightPx,
            anchorX,
            trackY + anchorTickHalfHeightPx,
            anchorTickPaint
        )

        // Pure MD2 solid circular thumb + translucent press halo.
        val thumbColor = if (isBoost) colorError else colorPrimary
        if (isDragging) {
            haloPaint.color = ColorUtils.setAlphaComponent(thumbColor, 0x29)
            canvas.drawCircle(thumbX, trackY, haloRadiusPx, haloPaint)
        }
        val radius = if (isDragging) activeThumbRadiusPx else thumbRadiusPx
        thumbPaint.color = thumbColor
        canvas.drawCircle(thumbX, trackY, radius, thumbPaint)

        // Scale & clickable 100% anchor labels below the track.
        val labelY = trackY + anchorTickHalfHeightPx + 15f * density

        val regularTf = CairnTypography.sansRegular(context)
        val mediumTf = CairnTypography.sansMedium(context)

        scaleLabelPaint.typeface = regularTf
        scaleLabelPaint.textAlign = Paint.Align.LEFT
        scaleLabelPaint.color = ColorUtils.setAlphaComponent(colorTextSecondary, 0xB8)
        canvas.drawText("0%", trackLeft, labelY, scaleLabelPaint)

        val atDefault = currentPercent == anchorValue
        anchorLabelPaint.color = if (atDefault) colorTextSecondary else colorPrimary
        anchorLabelPaint.typeface = if (atDefault) regularTf else mediumTf
        canvas.drawText("100%", anchorX, labelY, anchorLabelPaint)

        scaleLabelPaint.textAlign = Paint.Align.RIGHT
        scaleLabelPaint.color = ColorUtils.setAlphaComponent(colorError, 0xCC)
        canvas.drawText("150%", trackRight, labelY, scaleLabelPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        val trackLeft = paddingLeft + horizontalInsetPx
        val trackRight = (width - paddingRight - horizontalInsetPx).coerceAtLeast(trackLeft + 10f)
        val trackWidth = trackRight - trackLeft
        val anchorX = trackLeft + trackWidth * ANCHOR_FRACTION

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                valueAnimator?.cancel()
                valueAnimator = null
                parent?.requestDisallowInterceptTouchEvent(true)
                downX = event.x
                downNearAnchor = abs(event.x - anchorX) <= anchorHitRadiusPx
                isDragging = false
                snappedAnchorDuringDrag = currentPercent == anchorValue
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (!isDragging && abs(event.x - downX) >= touchSlop) {
                    isDragging = true
                }
                if (isDragging) {
                    updateFromTouchX(event.x, trackLeft, trackWidth, allowDetent = true)
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                if (!isDragging) {
                    if (downNearAnchor) {
                        if (currentPercent != anchorValue) {
                            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        }
                        applyValue(anchorValue, animate = true, fromUser = true)
                    } else {
                        val tappedPercent = touchXToPercent(event.x, trackLeft, trackWidth, allowDetent = true)
                        if (tappedPercent == anchorValue && currentPercent != anchorValue) {
                            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        }
                        applyValue(tappedPercent, animate = true, fromUser = true)
                    }
                    performClick()
                }
                isDragging = false
                invalidate()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                isDragging = false
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean = super.performClick()

    private fun updateFromTouchX(
        touchX: Float,
        trackLeft: Float,
        trackWidth: Float,
        allowDetent: Boolean
    ) {
        val next = touchXToPercent(touchX, trackLeft, trackWidth, allowDetent)
        if (next == anchorValue && !snappedAnchorDuringDrag) {
            snappedAnchorDuringDrag = true
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        } else if (next != anchorValue) {
            snappedAnchorDuringDrag = false
        }
        applyValue(next, animate = false, fromUser = true)
    }

    private fun touchXToPercent(
        touchX: Float,
        trackLeft: Float,
        trackWidth: Float,
        allowDetent: Boolean
    ): Int {
        val frac = ((touchX - trackLeft) / trackWidth).coerceIn(0f, 1f)
        val raw = fractionToPercent(frac)
        return if (allowDetent && abs(raw - anchorValue) <= ANCHOR_DETENT_PERCENT) {
            anchorValue
        } else {
            raw.coerceIn(minValue, maxValue)
        }
    }

    private fun percentToFraction(percent: Float): Float {
        val clamped = percent.coerceIn(minValue.toFloat(), maxValue.toFloat())
        return if (clamped <= anchorValue) {
            (clamped / anchorValue.toFloat()) * ANCHOR_FRACTION
        } else {
            ANCHOR_FRACTION + ((clamped - anchorValue) / (maxValue - anchorValue).toFloat()) * (1f - ANCHOR_FRACTION)
        }
    }

    private fun fractionToPercent(fraction: Float): Int {
        val clamped = fraction.coerceIn(0f, 1f)
        return if (clamped <= ANCHOR_FRACTION) {
            ((clamped / ANCHOR_FRACTION) * anchorValue).roundToInt()
        } else {
            (anchorValue + ((clamped - ANCHOR_FRACTION) / (1f - ANCHOR_FRACTION)) * (maxValue - anchorValue)).roundToInt()
        }
    }

    private fun updateContentDescription() {
        contentDescription = "$currentPercent%"
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        valueAnimator?.cancel()
        valueAnimator = null
    }

    companion object {
        const val ANCHOR_FRACTION = 0.60f
        private const val ANCHOR_DETENT_PERCENT = 2
    }
}
