package com.litho.cairn.ui.settings

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.util.AttributeSet
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import android.widget.EdgeEffect
import android.widget.OverScroller
import androidx.core.graphics.ColorUtils
import androidx.core.widget.EdgeEffectCompat
import com.litho.cairn.R
import com.litho.cairn.player.AudioEffectsConfig
import com.litho.cairn.theme.CairnPalette
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnThemeAware
import com.litho.cairn.theme.CairnTypography
import com.litho.cairn.ui.common.CairnMotion
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * Pure MD2 continuous 10-band graphic equalizer strip (`31Hz .. 16kHz`):
 * - All 10 bands sit in one continuous horizontally scrollable strip at a compact 44dp pitch
 *   with native Android [EdgeEffect] overscroll stretch (API 31+) / Material glow (API <31).
 * - Matches Cairn's standard MD2 Slider metrics (3dp tracks, solid 6dp circular thumbs, 16dp halo)
 *   with a crisp geometric MD2 polyline connecting all 10 band points and borderless micro dB labels.
 * - Includes smart hysteresis magnetic 0 dB detent: wide capture when sweeping toward 0 dB or
 *   tapping near center, smooth sticky hold to prevent lift-off jitter, and bias-compensated release
 *   so +/-0.5 dB can be dialed cleanly without getting pulled back to 0.
 */
class EqualizerBandView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr), CairnThemeAware {

    private enum class TouchMode {
        IDLE,
        PENDING,
        DRAG_BAND,
        SCROLL_STRIP
    }

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val minFlingVelocity = ViewConfiguration.get(context).scaledMinimumFlingVelocity
    private val maxFlingVelocity = ViewConfiguration.get(context).scaledMaximumFlingVelocity
    private val scroller = OverScroller(context, DecelerateInterpolator(2.0f))
    private val leftEdge = EdgeEffect(context)
    private val rightEdge = EdgeEffect(context)

    private val totalBands = AudioEffectsConfig.BAND_COUNT
    private val minDb = AudioEffectsConfig.MIN_BAND_DB
    private val maxDb = AudioEffectsConfig.MAX_BAND_DB

    private val displayedGains = FloatArray(totalBands)
    private val animStartGains = FloatArray(totalBands)
    private val animTargetGains = FloatArray(totalBands)
    private var presetAnimator: ValueAnimator? = null

    private var scrollOffsetPx: Float = 0f
    private var lastScrollTouchX: Float = 0f

    private var touchMode = TouchMode.IDLE
    private var velocityTracker: VelocityTracker? = null
    private var downX = 0f
    private var downY = 0f
    private var candidateBandIndex = -1
    private var downOnThumb = false
    private var downInFooterZone = false

    private var lockedBandIndex: Int = -1
    private var dragStartDb: Float = 0f
    private var isHeldAtZero: Boolean = false
    private var zeroHoldAnchorY: Float = 0f
    private var zeroEscapeBiasPx: Float = 0f

    var eqEnabledStyle: Boolean = true
        set(value) {
            if (field != value) {
                field = value
                if (!value) {
                    resetBandDragState()
                    if (touchMode == TouchMode.DRAG_BAND) {
                        touchMode = TouchMode.IDLE
                    }
                }
                invalidate()
            }
        }

    var onBandChanged: ((bandIndex: Int, gainDb: Float) -> Unit)? = null
    var onActiveBandChanged: ((bandIndex: Int?, gainDb: Float?) -> Unit)? = null

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = (1f * density).coerceAtLeast(1f)
    }
    private val zeroLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = (1f * density).coerceAtLeast(1f)
    }
    // Slim studio-EQ rails paired with a delicate translucent 0 dB stem and crisp 2dp curve.
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 1.5f * density
    }
    private val activeTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 1.75f * density
    }
    // Crisp geometric MD2 polyline connecting all 10 band points.
    private val connectLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 2.0f * density
    }
    private val presetCurveInterpolator = PathInterpolator(0.20f, 0.0f, 0.0f, 1.0f)
    private val curveFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val dbLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        fontFeatureSettings = "tnum"
    }
    private val freqLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11f, resources.displayMetrics)
        fontFeatureSettings = "tnum"
    }

    private val connectPath = Path()
    private val curveFillPath = Path()
    private val pointXs = FloatArray(totalBands)
    private val pointYs = FloatArray(totalBands)

    private var cachedFillTop = Float.NaN
    private var cachedFillBottom = Float.NaN
    private var cachedFillColor = 0
    private var cachedFillEnabled = false

    private val dbTextSizeRestPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 10f, resources.displayMetrics)
    private val dbTextSizeActivePx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11f, resources.displayMetrics)

    private var colorPrimary = 0
    private var colorBackground = 0
    private var colorDivider = 0
    private var colorTextSecondary = 0

    // Compact 36dp studio-EQ pitch; bottom frequency labels tilt automatically when horizontal room is tight.
    private val colStepPx: Float = 36f * density
    private val stripSideInsetPx = 16f * density
    private val maxFreqLabelWidthPx: Float = BAND_DISPLAY_LABELS.maxOf { freqLabelPaint.measureText(it) }
    private val tiltFreqLabels: Boolean = maxFreqLabelWidthPx > (colStepPx - 6f * density)
    private val dbLabelOffsetY = 16f * density
    private val plotTopInsetPx = 32f * density
    private val bottomAreaHeightPx = if (tiltFreqLabels) 42f * density else 32f * density
    private val thumbRadiusPx = 5.5f * density
    private val activeThumbRadiusPx = 6.75f * density
    private val haloRadiusPx = 16f * density
    private val thumbHitRadiusPx = 17f * density
    private val zeroTapSnapRadiusPx = 14f * density
    private val zeroBreakoutPx = 11f * density
    private val zeroBiasDecaySpanPx = 42f * density

    init {
        isClickable = true
        isFocusable = true
        setWillNotDraw(false)
        refreshThemeColors()
    }

    fun setBands(gainsDb: List<Float>, animate: Boolean = false) {
        if (!animate && presetAnimator?.isRunning == true) {
            var matchesRunningTarget = true
            for (i in 0 until totalBands) {
                val target = gainsDb.getOrElse(i) { 0f }.coerceIn(minDb, maxDb)
                if (abs(animTargetGains[i] - target) > 0.05f) {
                    matchesRunningTarget = false
                    break
                }
            }
            if (matchesRunningTarget) return
        }
        presetAnimator?.cancel()
        var anyDiff = false
        for (i in 0 until totalBands) {
            animStartGains[i] = displayedGains[i]
            val target = gainsDb.getOrElse(i) { 0f }.coerceIn(minDb, maxDb)
            animTargetGains[i] = target
            if (abs(displayedGains[i] - target) > 0.01f) {
                anyDiff = true
            }
        }
        if (!animate || !anyDiff || !isLaidOut || !CairnMotion.areAnimatorsEnabled(context)) {
            System.arraycopy(animTargetGains, 0, displayedGains, 0, totalBands)
            invalidate()
            return
        }
        val stepDelay = 0.028f
        val maxDelay = (totalBands - 1) * stepDelay
        val activeWindow = (1f - maxDelay).coerceAtLeast(0.4f)
        presetAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 360L
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                val rawT = anim.animatedValue as Float
                for (i in 0 until totalBands) {
                    val localT = ((rawT - i * stepDelay) / activeWindow).coerceIn(0f, 1f)
                    val eased = presetCurveInterpolator.getInterpolation(localT)
                    displayedGains[i] = animStartGains[i] + (animTargetGains[i] - animStartGains[i]) * eased
                }
                invalidate()
            }
            start()
        }
    }

    override fun onCairnThemeChanged(from: CairnPalette, to: CairnPalette) {
        refreshThemeColors()
        invalidate()
    }

    private fun refreshThemeColors() {
        colorPrimary = CairnTheme.color(context, R.color.cairn_primary)
        colorBackground = CairnTheme.color(context, R.color.cairn_background)
        colorDivider = CairnTheme.color(context, R.color.cairn_divider)
        colorTextSecondary = CairnTheme.color(context, R.color.cairn_text_secondary)
        leftEdge.color = colorPrimary
        rightEdge.color = colorPrimary
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0) {
            scrollOffsetPx = scrollOffsetPx.coerceIn(0f, maxScrollPx())
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredH = (230f * density).roundToInt() + paddingTop + paddingBottom
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = resolveSize(desiredH, heightMeasureSpec)
        setMeasuredDimension(w, h)
    }

    private fun viewportWidthPx(): Float = (width - paddingLeft - paddingRight).coerceAtLeast(1).toFloat()

    private fun totalStripWidthPx(): Float = totalBands * colStepPx + stripSideInsetPx * 2f

    private fun maxScrollPx(): Float = (totalStripWidthPx() - viewportWidthPx()).coerceAtLeast(0f)

    /** Screen X origin of column 0's left edge, centered when all 10 bands fit on screen. */
    private fun stripStartScreenX(): Float {
        val viewW = viewportWidthPx()
        val stripW = totalStripWidthPx()
        return if (stripW <= viewW) {
            paddingLeft + (viewW - stripW) * 0.5f + stripSideInsetPx
        } else {
            paddingLeft + stripSideInsetPx - scrollOffsetPx
        }
    }

    private fun plotTopPx(): Float = paddingTop + plotTopInsetPx

    private fun plotBottomPx(): Float = (height - paddingBottom - bottomAreaHeightPx).coerceAtLeast(plotTopPx() + 10f)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val viewW = viewportWidthPx()
        if (viewW <= 1f) return

        val plotTop = plotTopPx()
        val plotBottom = plotBottomPx()
        val plotHeight = plotBottom - plotTop
        val zeroY = plotTop + plotHeight * 0.5f
        val startX = stripStartScreenX()

        val enabled = eqEnabledStyle
        val inactiveTrackColor = if (enabled) {
            colorDivider
        } else {
            ColorUtils.blendARGB(colorBackground, colorTextSecondary, 0.14f)
        }
        val activeColor = if (enabled) {
            colorPrimary
        } else {
            ColorUtils.blendARGB(colorBackground, colorTextSecondary, 0.30f)
        }
        val lineColor = if (enabled) {
            ColorUtils.setAlphaComponent(colorPrimary, 0xCC)
        } else {
            ColorUtils.blendARGB(colorBackground, colorTextSecondary, 0.24f)
        }

        val gridAlpha = (Color.alpha(colorDivider) * (if (enabled) 0x70 else 0x36)) / 255
        gridPaint.color = ColorUtils.setAlphaComponent(colorDivider, gridAlpha)
        zeroLinePaint.color = ColorUtils.setAlphaComponent(colorTextSecondary, if (enabled) 0x52 else 0x24)
        trackPaint.color = inactiveTrackColor
        activeTrackPaint.color = activeColor
        connectLinePaint.color = lineColor
        thumbPaint.color = activeColor

        for (i in 0 until totalBands) {
            pointXs[i] = startX + colStepPx * (i + 0.5f)
            val norm = ((maxDb - displayedGains[i]) / (maxDb - minDb)).coerceIn(0f, 1f)
            pointYs[i] = plotTop + norm * plotHeight
        }

        canvas.save()
        canvas.clipRect(
            paddingLeft.toFloat(),
            paddingTop.toFloat(),
            (width - paddingRight).toFloat(),
            (height - paddingBottom).toFloat()
        )

        // Subtle continuous horizontal reference lines across all 10 bands.
        val gridLeft = pointXs[0] - colStepPx * 0.25f
        val gridRight = pointXs[totalBands - 1] + colStepPx * 0.25f
        canvas.drawLine(gridLeft, plotTop, gridRight, plotTop, gridPaint)
        canvas.drawLine(gridLeft, zeroY, gridRight, zeroY, zeroLinePaint)
        canvas.drawLine(gridLeft, plotBottom, gridRight, plotBottom, gridPaint)

        // Build continuous polyline and downward gradient fill area once per frame.
        connectPath.reset()
        curveFillPath.reset()
        connectPath.moveTo(pointXs[0], pointYs[0])
        curveFillPath.moveTo(pointXs[0], pointYs[0])
        for (i in 1 until totalBands) {
            connectPath.lineTo(pointXs[i], pointYs[i])
            curveFillPath.lineTo(pointXs[i], pointYs[i])
        }
        curveFillPath.lineTo(pointXs[totalBands - 1], plotBottom)
        curveFillPath.lineTo(pointXs[0], plotBottom)
        curveFillPath.close()

        // Layer 1: Soft vertical theme gradient underneath the EQ curve fading to transparent at bottom.
        ensureCurveFillShader(plotTop, plotBottom, enabled)
        canvas.drawPath(curveFillPath, curveFillPaint)

        // Layer 2: Slim 1.5dp vertical rails + soft translucent 0 dB anchor stems.
        val restStemColor = if (enabled) {
            ColorUtils.setAlphaComponent(colorPrimary, 0x52)
        } else {
            ColorUtils.setAlphaComponent(activeColor, 0x38)
        }
        val focusStemColor = ColorUtils.setAlphaComponent(colorPrimary, 0x8F)
        for (i in 0 until totalBands) {
            val x = pointXs[i]
            val y = pointYs[i]
            if (x < paddingLeft - colStepPx || x > width - paddingRight + colStepPx) continue
            canvas.drawLine(x, plotTop, x, plotBottom, trackPaint)
            if (abs(y - zeroY) > 1f) {
                activeTrackPaint.color = if (enabled && i == lockedBandIndex) focusStemColor else restStemColor
                canvas.drawLine(x, zeroY, x, y, activeTrackPaint)
            }
        }

        // Layer 3: Crisp continuous geometric MD2 polyline connecting all 10 bands.
        canvas.drawPath(connectPath, connectLinePaint)

        // Layer 4: Solid 6dp MD2 circular thumbs, micro dB labels, and frequency labels.
        val labelRegular = CairnTypography.sansRegular(context)
        val labelMedium = CairnTypography.sansMedium(context)
        val dbBaselineY = paddingTop + dbLabelOffsetY
        val freqBaselineY = plotBottom + 20f * density
        for (i in 0 until totalBands) {
            val x = pointXs[i]
            val y = pointYs[i]
            if (x < paddingLeft - colStepPx || x > width - paddingRight + colStepPx) continue

            val gainDb = displayedGains[i]
            val isFocused = enabled && i == lockedBandIndex
            val isAdjusted = abs(gainDb) >= 0.05f

            if (isFocused) {
                haloPaint.color = ColorUtils.setAlphaComponent(colorPrimary, 0x29)
                canvas.drawCircle(x, y, haloRadiusPx, haloPaint)
            }
            val r = if (isFocused) activeThumbRadiusPx else thumbRadiusPx
            canvas.drawCircle(x, y, r, thumbPaint)

            dbLabelPaint.textSize = if (isFocused) dbTextSizeActivePx else dbTextSizeRestPx
            dbLabelPaint.typeface = if (isFocused) labelMedium else labelRegular
            dbLabelPaint.color = when {
                !enabled -> ColorUtils.setAlphaComponent(colorTextSecondary, 0x4D)
                isFocused -> colorPrimary
                isAdjusted -> colorPrimary
                else -> ColorUtils.setAlphaComponent(colorTextSecondary, 0x99)
            }
            canvas.drawText(formatDbReadout(gainDb), x, dbBaselineY, dbLabelPaint)

            freqLabelPaint.color = when {
                !enabled -> ColorUtils.setAlphaComponent(colorTextSecondary, 0x55)
                isFocused -> colorPrimary
                else -> colorTextSecondary
            }
            freqLabelPaint.typeface = if (isFocused) labelMedium else labelRegular
            if (tiltFreqLabels) {
                canvas.save()
                canvas.translate(x + 4f * density, plotBottom + 16f * density)
                canvas.rotate(-32f)
                freqLabelPaint.textAlign = Paint.Align.RIGHT
                canvas.drawText(BAND_DISPLAY_LABELS[i], 0f, 0f, freqLabelPaint)
                canvas.restore()
            } else {
                freqLabelPaint.textAlign = Paint.Align.CENTER
                canvas.drawText(BAND_DISPLAY_LABELS[i], x, freqBaselineY, freqLabelPaint)
            }
        }

        canvas.restore()

        // Native Android Material EdgeEffect (horizontal stretch on Android 12+, MD2 glow on API <31).
        drawEdgeEffects(canvas)
    }

    private fun ensureCurveFillShader(plotTop: Float, plotBottom: Float, enabled: Boolean) {
        val tintBase = if (enabled) {
            ColorUtils.blendARGB(colorPrimary, colorBackground, 0.16f)
        } else {
            ColorUtils.blendARGB(colorBackground, colorTextSecondary, 0.22f)
        }
        if (cachedFillTop == plotTop &&
            cachedFillBottom == plotBottom &&
            cachedFillColor == tintBase &&
            cachedFillEnabled == enabled &&
            curveFillPaint.shader != null
        ) {
            return
        }
        cachedFillTop = plotTop
        cachedFillBottom = plotBottom
        cachedFillColor = tintBase
        cachedFillEnabled = enabled

        val colors = if (enabled) {
            intArrayOf(
                ColorUtils.setAlphaComponent(tintBase, 0x42),
                ColorUtils.setAlphaComponent(tintBase, 0x26),
                ColorUtils.setAlphaComponent(tintBase, 0x0C),
                ColorUtils.setAlphaComponent(tintBase, 0x00)
            )
        } else {
            intArrayOf(
                ColorUtils.setAlphaComponent(tintBase, 0x1A),
                ColorUtils.setAlphaComponent(tintBase, 0x0D),
                ColorUtils.setAlphaComponent(tintBase, 0x04),
                ColorUtils.setAlphaComponent(tintBase, 0x00)
            )
        }
        curveFillPaint.shader = LinearGradient(
            0f,
            plotTop,
            0f,
            plotBottom,
            colors,
            floatArrayOf(0f, 0.45f, 0.78f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    private fun drawEdgeEffects(canvas: Canvas) {
        var needsInvalidate = false
        val w = width
        val h = height
        if (!leftEdge.isFinished) {
            val restore = canvas.save()
            canvas.rotate(270f)
            canvas.translate(-h.toFloat(), 0f)
            leftEdge.setSize(h, w)
            if (leftEdge.draw(canvas)) {
                needsInvalidate = true
            }
            canvas.restoreToCount(restore)
        }
        if (!rightEdge.isFinished) {
            val restore = canvas.save()
            canvas.rotate(90f)
            canvas.translate(0f, -w.toFloat())
            rightEdge.setSize(h, w)
            if (rightEdge.draw(canvas)) {
                needsInvalidate = true
            }
            canvas.restoreToCount(restore)
        }
        if (needsInvalidate) {
            postInvalidateOnAnimation()
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled || !eqEnabledStyle) return false
        val maxScroll = maxScrollPx()

        if (velocityTracker == null) {
            velocityTracker = VelocityTracker.obtain()
        }
        velocityTracker?.addMovement(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                presetAnimator?.cancel()
                if (!scroller.isFinished) {
                    scroller.abortAnimation()
                }

                downX = event.x
                downY = event.y
                lastScrollTouchX = event.x
                touchMode = TouchMode.PENDING
                resetBandDragState()

                val plotTop = plotTopPx()
                val plotBottom = plotBottomPx()
                downInFooterZone = downY > plotBottom + 6f * density

                candidateBandIndex = -1
                downOnThumb = false

                if (eqEnabledStyle && !downInFooterZone && downY >= plotTop - 16f * density) {
                    val startX = stripStartScreenX()
                    val col = floor(((downX - startX) / colStepPx).toDouble()).toInt()
                    if (col in 0 until totalBands) {
                        val colCenterX = startX + colStepPx * (col + 0.5f)
                        if (abs(downX - colCenterX) <= colStepPx * 0.45f) {
                            candidateBandIndex = col
                            val norm = ((maxDb - displayedGains[col]) / (maxDb - minDb)).coerceIn(0f, 1f)
                            val thumbY = plotTop + norm * (plotBottom - plotTop)
                            downOnThumb = hypot(downX - colCenterX, downY - thumbY) <= thumbHitRadiusPx
                        }
                    }
                }

                if (candidateBandIndex >= 0 ||
                    EdgeEffectCompat.getDistance(leftEdge) != 0f ||
                    EdgeEffectCompat.getDistance(rightEdge) != 0f
                ) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = event.x - downX
                val dy = event.y - downY
                val absDx = abs(dx)
                val absDy = abs(dy)
                val canScrollH = maxScroll > 1f

                when (touchMode) {
                    TouchMode.PENDING -> {
                        if (downOnThumb && candidateBandIndex >= 0) {
                            if (absDy >= touchSlop * 0.5f && absDy >= absDx * 0.7f) {
                                beginBandDrag(candidateBandIndex, event.y)
                            } else if (canScrollH && absDx >= touchSlop * 1.4f && absDx > absDy * 1.7f) {
                                beginStripScroll(event.x)
                            }
                        } else if (candidateBandIndex >= 0) {
                            if (absDy >= touchSlop * 0.7f && absDy > absDx * 1.1f) {
                                beginBandDrag(candidateBandIndex, event.y)
                            } else if (canScrollH && absDx >= touchSlop * 0.9f && absDx > absDy * 1.2f) {
                                beginStripScroll(event.x)
                            }
                        } else {
                            if (canScrollH && absDx >= touchSlop * 0.7f && absDx > absDy * 1.1f) {
                                beginStripScroll(event.x)
                            } else if (absDy >= touchSlop * 1.1f && absDy > absDx * 1.3f) {
                                parent?.requestDisallowInterceptTouchEvent(false)
                                touchMode = TouchMode.IDLE
                                recycleVelocityTracker()
                                return false
                            }
                        }
                    }

                    TouchMode.DRAG_BAND -> {
                        // Strictly locked to the initial band until finger release; ignore horizontal drift.
                        updateLockedBandDragY(event.y)
                    }

                    TouchMode.SCROLL_STRIP -> {
                        updateStripScroll(event.x, event.y, maxScroll)
                    }

                    TouchMode.IDLE -> return false
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                when (touchMode) {
                    TouchMode.DRAG_BAND -> {
                        resetBandDragState()
                        onActiveBandChanged?.invoke(null, null)
                        invalidate()
                    }

                    TouchMode.SCROLL_STRIP -> {
                        finishStripScroll(maxScroll)
                    }

                    TouchMode.PENDING -> {
                        if (candidateBandIndex >= 0 && eqEnabledStyle) {
                            val plotTop = plotTopPx()
                            val plotBottom = plotBottomPx()
                            if (downY in (plotTop - 10f * density)..(plotBottom + 6f * density)) {
                                applySingleBandTap(candidateBandIndex, downY)
                            }
                        }
                        releaseEdgeEffects()
                        performClick()
                    }

                    TouchMode.IDLE -> releaseEdgeEffects()
                }
                touchMode = TouchMode.IDLE
                recycleVelocityTracker()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                if (touchMode == TouchMode.DRAG_BAND) {
                    resetBandDragState()
                    onActiveBandChanged?.invoke(null, null)
                }
                releaseEdgeEffects()
                touchMode = TouchMode.IDLE
                recycleVelocityTracker()
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun computeScroll() {
        if (!scroller.computeScrollOffset()) return
        val maxScroll = maxScrollPx()
        val prev = scrollOffsetPx
        val curr = scroller.currX.toFloat()
        if (curr <= 0f && prev > 0f) {
            scrollOffsetPx = 0f
            leftEdge.onAbsorb(scroller.currVelocity.roundToInt().coerceAtLeast(1))
            scroller.abortAnimation()
        } else if (curr >= maxScroll && prev < maxScroll) {
            scrollOffsetPx = maxScroll
            rightEdge.onAbsorb(scroller.currVelocity.roundToInt().coerceAtLeast(1))
            scroller.abortAnimation()
        } else {
            scrollOffsetPx = curr.coerceIn(0f, maxScroll)
        }
        invalidate()
        if (!scroller.isFinished || !leftEdge.isFinished || !rightEdge.isFinished) {
            postInvalidateOnAnimation()
        }
    }

    override fun performClick(): Boolean = super.performClick()

    private fun beginBandDrag(bandIndex: Int, currentY: Float) {
        touchMode = TouchMode.DRAG_BAND
        lockedBandIndex = bandIndex
        dragStartDb = displayedGains[bandIndex]
        isHeldAtZero = abs(dragStartDb) < 0.05f
        zeroHoldAnchorY = currentY
        zeroEscapeBiasPx = 0f
        parent?.requestDisallowInterceptTouchEvent(true)
        updateLockedBandDragY(currentY)
    }

    private fun resetBandDragState() {
        lockedBandIndex = -1
        isHeldAtZero = false
        zeroEscapeBiasPx = 0f
    }

    private fun beginStripScroll(currentX: Float) {
        touchMode = TouchMode.SCROLL_STRIP
        resetBandDragState()
        lastScrollTouchX = currentX
        parent?.requestDisallowInterceptTouchEvent(true)
    }

    private fun updateStripScroll(currentX: Float, currentY: Float, maxScroll: Float) {
        val viewW = viewportWidthPx()
        val viewH = height.coerceAtLeast(1).toFloat()
        // Positive scrollDelta moves viewport right (finger dragging left).
        var scrollDelta = lastScrollTouchX - currentX
        lastScrollTouchX = currentX

        // First release any active stretch smoothly if user reverses direction.
        if (scrollDelta > 0f && EdgeEffectCompat.getDistance(leftEdge) != 0f) {
            val consumedFrac = EdgeEffectCompat.onPullDistance(leftEdge, -scrollDelta / viewW, 1f - (currentY / viewH).coerceIn(0f, 1f))
            scrollDelta += consumedFrac * viewW
            if (EdgeEffectCompat.getDistance(leftEdge) == 0f) leftEdge.onRelease()
        } else if (scrollDelta < 0f && EdgeEffectCompat.getDistance(rightEdge) != 0f) {
            val consumedFrac = EdgeEffectCompat.onPullDistance(rightEdge, scrollDelta / viewW, (currentY / viewH).coerceIn(0f, 1f))
            scrollDelta -= consumedFrac * viewW
            if (EdgeEffectCompat.getDistance(rightEdge) == 0f) rightEdge.onRelease()
        }

        val target = scrollOffsetPx + scrollDelta
        when {
            target < 0f -> {
                val overscroll = -target
                scrollOffsetPx = 0f
                EdgeEffectCompat.onPullDistance(
                    leftEdge,
                    overscroll / viewW,
                    1f - (currentY / viewH).coerceIn(0f, 1f)
                )
            }

            target > maxScroll -> {
                val overscroll = target - maxScroll
                scrollOffsetPx = maxScroll
                EdgeEffectCompat.onPullDistance(
                    rightEdge,
                    overscroll / viewW,
                    (currentY / viewH).coerceIn(0f, 1f)
                )
            }

            else -> {
                scrollOffsetPx = target
            }
        }
        invalidate()
    }

    private fun finishStripScroll(maxScroll: Float) {
        val leftPulled = EdgeEffectCompat.getDistance(leftEdge) != 0f
        val rightPulled = EdgeEffectCompat.getDistance(rightEdge) != 0f
        releaseEdgeEffects()
        if (leftPulled || rightPulled) {
            invalidate()
            return
        }
        velocityTracker?.computeCurrentVelocity(1000, maxFlingVelocity.toFloat())
        val vx = velocityTracker?.xVelocity?.roundToInt() ?: 0
        if (abs(vx) >= minFlingVelocity && maxScroll > 0f) {
            scroller.fling(
                scrollOffsetPx.roundToInt(),
                0,
                -vx,
                0,
                -width,
                maxScroll.roundToInt() + width,
                0,
                0
            )
            postInvalidateOnAnimation()
        }
    }

    private fun releaseEdgeEffects() {
        var changed = false
        if (!leftEdge.isFinished) {
            leftEdge.onRelease()
            changed = true
        }
        if (!rightEdge.isFinished) {
            rightEdge.onRelease()
            changed = true
        }
        if (changed) {
            postInvalidateOnAnimation()
        }
    }

    private fun applySingleBandTap(bandIndex: Int, tapY: Float) {
        val plotTop = plotTopPx()
        val plotBottom = plotBottomPx()
        val plotHeight = plotBottom - plotTop
        val zeroY = plotTop + plotHeight * 0.5f

        val snappedDb = if (abs(tapY - zeroY) <= zeroTapSnapRadiusPx) {
            0f
        } else {
            val fraction = ((tapY - plotTop) / plotHeight).coerceIn(0f, 1f)
            val rawDb = maxDb - fraction * (maxDb - minDb)
            ((rawDb * 2f).roundToInt() / 2f).coerceIn(minDb, maxDb)
        }
        val prevDb = displayedGains[bandIndex]
        displayedGains[bandIndex] = snappedDb
        if (snappedDb == 0f && prevDb != 0f) {
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
        if (abs(prevDb - snappedDb) >= 0.05f) {
            onBandChanged?.invoke(bandIndex, snappedDb)
        }
        onActiveBandChanged?.invoke(null, null)
        invalidate()
    }

    private fun updateLockedBandDragY(touchY: Float) {
        val bandIndex = lockedBandIndex
        if (bandIndex !in 0 until totalBands) return

        val plotTop = plotTopPx()
        val plotBottom = plotBottomPx()
        val plotHeight = plotBottom - plotTop
        val zeroY = plotTop + plotHeight * 0.5f
        val prevDb = displayedGains[bandIndex]

        // 1. Sticky magnetic hold at 0 dB with bias-compensated breakout into +/-0.5 dB.
        if (isHeldAtZero) {
            val pullDeltaY = touchY - zeroHoldAnchorY
            if (abs(pullDeltaY) < zeroBreakoutPx) {
                if (prevDb != 0f) {
                    displayedGains[bandIndex] = 0f
                    onBandChanged?.invoke(bandIndex, 0f)
                }
                onActiveBandChanged?.invoke(bandIndex, 0f)
                invalidate()
                return
            }
            // Deliberate escape: transition smoothly into +0.5 dB (up) or -0.5 dB (down) first.
            isHeldAtZero = false
            dragStartDb = 0f
            val dirDb = if (pullDeltaY < 0f) 1f else -1f
            val halfDbPx = (0.5f / (maxDb - minDb)) * plotHeight
            val desiredFirstStepY = zeroY - dirDb * halfDbPx
            zeroEscapeBiasPx = touchY - desiredFirstStepY
        }

        // Smoothly fade escape bias back to zero as finger moves away from center so +/-12 dB remain exact.
        val distFromZeroPx = abs(touchY - zeroY)
        val decayWeight = (1f - (distFromZeroPx / zeroBiasDecaySpanPx)).coerceIn(0f, 1f)
        val effectiveY = touchY - zeroEscapeBiasPx * decayWeight

        val fraction = ((effectiveY - plotTop) / plotHeight).coerceIn(0f, 1f)
        val rawDb = maxDb - fraction * (maxDb - minDb)

        // Wide magnetic capture when sweeping from afar; narrow capture when fine-tuning around +/-0.5 dB.
        val captureRadiusDb = if (abs(dragStartDb) >= 1.5f) 0.85f else 0.30f
        val snappedDb = if (abs(rawDb) <= captureRadiusDb) {
            isHeldAtZero = true
            zeroHoldAnchorY = touchY
            zeroEscapeBiasPx = 0f
            0f
        } else {
            val quantized = ((rawDb * 2f).roundToInt() / 2f).coerceIn(minDb, maxDb)
            if (abs(quantized) < 0.25f) {
                0.5f * sign(rawDb).takeIf { it != 0f }.let { it ?: 1f }
            } else {
                quantized
            }
        }

        displayedGains[bandIndex] = snappedDb
        if (snappedDb == 0f && prevDb != 0f) {
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
        if (abs(prevDb - snappedDb) >= 0.05f) {
            onBandChanged?.invoke(bandIndex, snappedDb)
        }
        onActiveBandChanged?.invoke(bandIndex, snappedDb)
        invalidate()
    }

    private fun formatDbReadout(gainDb: Float): String {
        val roundedHalf = (gainDb * 2f).roundToInt() / 2f
        if (abs(roundedHalf) < 0.05f) return "0"
        val isWhole = abs(roundedHalf - roundedHalf.roundToInt()) < 0.05f
        return if (isWhole) {
            val whole = roundedHalf.roundToInt()
            if (whole > 0) "+$whole" else "$whole"
        } else {
            if (roundedHalf > 0f) {
                String.format(Locale.US, "+%.1f", roundedHalf)
            } else {
                String.format(Locale.US, "%.1f", roundedHalf)
            }
        }
    }

    private fun recycleVelocityTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
    }

    private val typographyListener = CairnTypography.Listener {
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        CairnTypography.addListener(typographyListener)
    }

    override fun onDetachedFromWindow() {
        CairnTypography.removeListener(typographyListener)
        super.onDetachedFromWindow()
        presetAnimator?.cancel()
        scroller.forceFinished(true)
        leftEdge.finish()
        rightEdge.finish()
        recycleVelocityTracker()
    }

    companion object {
        private val BAND_DISPLAY_LABELS = arrayOf(
            "31Hz", "62Hz", "125Hz", "250Hz", "500Hz",
            "1kHz", "2kHz", "4kHz", "8kHz", "16kHz"
        )
    }
}
