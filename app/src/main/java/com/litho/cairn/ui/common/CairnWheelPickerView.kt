package com.litho.cairn.ui.common

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.widget.OverScroller
import androidx.core.graphics.ColorUtils
import com.litho.cairn.R
import com.litho.cairn.theme.CairnPalette
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnThemeAware
import com.litho.cairn.theme.CairnTypography
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Custom MD2 vertical scroll wheel picker with momentum fling, center-slot snapping,
 * haptic tick feedback, and runtime [CairnThemeAware] palette updates.
 */
class CairnWheelPickerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr), CairnThemeAware {

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val minFlingVelocity = ViewConfiguration.get(context).scaledMinimumFlingVelocity
    private val maxFlingVelocity = ViewConfiguration.get(context).scaledMaximumFlingVelocity

    private val scroller = OverScroller(context, DecelerateInterpolator(2.2f))
    private var velocityTracker: VelocityTracker? = null

    private val itemHeightPx = (40f * density).roundToInt().coerceAtLeast(1)
    private val visibleItemCount = 5
    private val halfVisibleCount = visibleItemCount / 2
    private val dividerInsetPx = 8f * density

    private val centerTextSizePx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 22f, resources.displayMetrics)
    private val edgeTextSizePx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 15f, resources.displayMetrics)
    private val minRowAlpha = 52

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        fontFeatureSettings = "tnum"
    }
    private val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = (1f * density).coerceAtLeast(1f)
    }

    private var colorTextPrimary = 0
    private var colorTextSecondary = 0
    private var colorPrimary = 0
    private var colorDivider = 0

    private var minVal = 0
    private var maxVal = 59
    var wrapAround: Boolean = true
        set(value) {
            if (field != value) {
                field = value
                snapImmediatelyToCurrent()
            }
        }

    var formatter: (Int) -> String = { "%02d".format(it) }
        set(value) {
            field = value
            updateContentDescription()
            invalidate()
        }

    var onValueChangedListener: ((Int) -> Unit)? = null
    var onUserInteractionListener: (() -> Unit)? = null

    /**
     * Continuous vertical scroll position in pixels; item index `i` aligns with center when
     * `scrollOffsetPx == i * itemHeightPx`.
     */
    private var scrollOffsetPx = 0f
    private var currentValue = 0
    private var programmaticTargetValue: Int? = null
    private var isDragging = false
    private var downY = 0f
    private var lastY = 0f
    private var lastNotifiedIndex = 0
    private var hasNotifiedTouchInteraction = false

    val value: Int
        get() = currentValue

    init {
        isClickable = true
        isFocusable = true
        refreshThemeColors()
        updateContentDescription()
    }

    fun setRange(minValue: Int, maxValue: Int) {
        require(maxValue >= minValue) { "maxValue ($maxValue) must be >= minValue ($minValue)" }
        minVal = minValue
        maxVal = maxValue
        setValue(currentValue.coerceIn(minVal, maxVal), animate = false, notify = false)
    }

    fun setValue(newValue: Int, animate: Boolean = false, notify: Boolean = false) {
        val clamped = newValue.coerceIn(minVal, maxVal)
        val targetIndex = clamped - minVal
        val count = itemCount()
        if (count <= 0) return

        scroller.forceFinished(true)
        programmaticTargetValue = null
        if (!animate || !isLaidOut || !CairnMotion.areAnimatorsEnabled(context)) {
            scrollOffsetPx = targetIndex * itemHeightPx.toFloat()
            currentValue = clamped
            lastNotifiedIndex = targetIndex
            updateContentDescription()
            if (notify) {
                onValueChangedListener?.invoke(currentValue)
            }
            invalidate()
            return
        }

        val period = count * itemHeightPx.toFloat()
        val currentWrapped = normalizeOffset(scrollOffsetPx, period)
        val targetPx = targetIndex * itemHeightPx.toFloat()
        var delta = targetPx - currentWrapped
        if (wrapAround && period > 0f) {
            if (delta > period / 2f) delta -= period
            if (delta < -period / 2f) delta += period
        }
        scrollOffsetPx = currentWrapped
        val changed = clamped != currentValue
        currentValue = clamped
        lastNotifiedIndex = targetIndex
        updateContentDescription()
        if (notify && changed) {
            onValueChangedListener?.invoke(currentValue)
        }
        val startY = currentWrapped.roundToInt()
        val dy = delta.roundToInt()
        if (dy == 0) {
            invalidate()
            return
        }
        programmaticTargetValue = clamped
        scroller.startScroll(0, startY, 0, dy, 220)
        postInvalidateOnAnimation()
    }

    override fun onCairnThemeChanged(from: CairnPalette, to: CairnPalette) {
        refreshThemeColors()
        invalidate()
    }

    private fun refreshThemeColors() {
        colorTextPrimary = CairnTheme.color(context, R.color.cairn_text_primary)
        colorTextSecondary = CairnTheme.color(context, R.color.cairn_text_secondary)
        colorPrimary = CairnTheme.color(context, R.color.cairn_primary)
        colorDivider = CairnTheme.color(context, R.color.cairn_divider)
        dividerPaint.color = ColorUtils.setAlphaComponent(colorDivider, (Color.alpha(colorDivider) * 0xA8) / 255)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredWidth = (76f * density).roundToInt() + paddingLeft + paddingRight
        val desiredHeight = itemHeightPx * visibleItemCount + paddingTop + paddingBottom
        val measuredW = resolveSize(desiredWidth, widthMeasureSpec)
        val measuredH = resolveSize(desiredHeight, heightMeasureSpec)
        setMeasuredDimension(measuredW, measuredH)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val count = itemCount()
        if (count <= 0) return

        val contentLeft = paddingLeft.toFloat()
        val contentRight = (width - paddingRight).toFloat()
        val centerX = (contentLeft + contentRight) * 0.5f
        val centerY = paddingTop + (height - paddingTop - paddingBottom) * 0.5f
        val halfBand = itemHeightPx * 0.5f
        val bandTop = centerY - halfBand
        val bandBottom = centerY + halfBand

        val lineLeft = (contentLeft + dividerInsetPx).coerceAtMost(centerX)
        val lineRight = (contentRight - dividerInsetPx).coerceAtLeast(centerX)
        canvas.drawLine(lineLeft, bandTop, lineRight, bandTop, dividerPaint)
        canvas.drawLine(lineLeft, bandBottom, lineRight, bandBottom, dividerPaint)

        val exactIndex = scrollOffsetPx / itemHeightPx.toFloat()
        val baseIndex = kotlin.math.floor(exactIndex.toDouble()).toInt()
        val maxSpanPx = (halfVisibleCount + 0.6f) * itemHeightPx

        val regularTypeface = CairnTypography.sansRegular(context)
        val focusTypeface = CairnTypography.sansBold(context)
        for (offset in -(halfVisibleCount + 1)..(halfVisibleCount + 1)) {
            val rawIndex = baseIndex + offset
            val itemIndex = if (wrapAround) {
                floorMod(rawIndex, count)
            } else {
                if (rawIndex !in 0 until count) continue
                rawIndex
            }

            val linearDistPx = rawIndex * itemHeightPx.toFloat() - scrollOffsetPx
            val normalized = (linearDistPx / maxSpanPx).coerceIn(-1f, 1f)
            val absNorm = abs(normalized)
            if (absNorm >= 1f) continue

            // Gentle drum curvature for vertical spacing, size, and alpha falloff.
            val angle = normalized * (PI.toFloat() * 0.44f)
            val drawnCenterY = centerY + sin(angle) * (maxSpanPx * 0.92f)
            val focus = cos(angle).coerceIn(0f, 1f)

            textPaint.textSize = edgeTextSizePx + (centerTextSizePx - edgeTextSizePx) * focus
            textPaint.typeface = if (absNorm < 0.22f) focusTypeface else regularTypeface
            val targetFocusColor = if (absNorm < 0.22f) colorPrimary else colorTextPrimary
            val blendedColor = ColorUtils.blendARGB(colorTextSecondary, targetFocusColor, focus)
            val alpha = (minRowAlpha + (255 - minRowAlpha) * focus * focus).roundToInt().coerceIn(minRowAlpha, 255)
            textPaint.color = ColorUtils.setAlphaComponent(blendedColor, alpha)

            val label = formatter(minVal + itemIndex)
            val fm = textPaint.fontMetrics
            val baseline = drawnCenterY - (fm.ascent + fm.descent) * 0.5f
            canvas.drawText(label, centerX, baseline, textPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled || itemCount() <= 0) return false

        if (velocityTracker == null) {
            velocityTracker = VelocityTracker.obtain()
        }
        velocityTracker?.addMovement(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!scroller.isFinished) {
                    scroller.abortAnimation()
                }
                if (programmaticTargetValue != null) {
                    programmaticTargetValue = null
                    syncCurrentValueFromOffset(playHaptic = false, notify = false)
                }
                parent?.requestDisallowInterceptTouchEvent(true)
                downY = event.y
                lastY = event.y
                isDragging = false
                hasNotifiedTouchInteraction = false
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val dy = event.y - lastY
                lastY = event.y
                if (!isDragging && abs(event.y - downY) >= touchSlop) {
                    isDragging = true
                    notifyTouchInteractionOnce()
                }
                if (isDragging) {
                    applyDragDelta(dy)
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                notifyTouchInteractionOnce()
                if (!isDragging) {
                    handleTap(event.y)
                    performClick()
                } else {
                    velocityTracker?.computeCurrentVelocity(1000, maxFlingVelocity.toFloat())
                    val vy = velocityTracker?.yVelocity?.roundToInt() ?: 0
                    if (abs(vy) >= minFlingVelocity) {
                        startFling(-vy)
                    } else {
                        snapToNearestAnimated()
                    }
                }
                recycleVelocityTracker()
                isDragging = false
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                snapToNearestAnimated()
                recycleVelocityTracker()
                isDragging = false
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        return super.performClick()
    }

    override fun computeScroll() {
        if (!scroller.computeScrollOffset()) return
        val count = itemCount()
        if (count <= 0) return

        val curr = scroller.currY.toFloat()
        scrollOffsetPx = if (wrapAround) {
            normalizeOffset(curr, count * itemHeightPx.toFloat())
        } else {
            curr
        }
        val target = programmaticTargetValue
        if (target != null) {
            if (!scroller.isFinished) {
                postInvalidateOnAnimation()
            } else {
                programmaticTargetValue = null
                val targetIndex = (target - minVal).coerceIn(0, count - 1)
                scrollOffsetPx = targetIndex * itemHeightPx.toFloat()
                currentValue = target
                lastNotifiedIndex = targetIndex
                updateContentDescription()
                invalidate()
            }
            return
        }
        syncCurrentValueFromOffset(playHaptic = true, notify = true)
        if (!scroller.isFinished) {
            postInvalidateOnAnimation()
        } else {
            snapImmediatelyToCurrent()
        }
    }

    private fun notifyTouchInteractionOnce() {
        if (!hasNotifiedTouchInteraction) {
            hasNotifiedTouchInteraction = true
            onUserInteractionListener?.invoke()
        }
    }

    private fun applyDragDelta(dy: Float) {
        val count = itemCount()
        if (count <= 0) return
        val maxScroll = (count - 1) * itemHeightPx.toFloat()
        var next = scrollOffsetPx - dy
        if (wrapAround) {
            next = normalizeOffset(next, count * itemHeightPx.toFloat())
        } else {
            val overscrollMax = itemHeightPx * 0.65f
            if (next < 0f) {
                next = (scrollOffsetPx - dy * 0.35f).coerceAtLeast(-overscrollMax)
            } else if (next > maxScroll) {
                next = (scrollOffsetPx - dy * 0.35f).coerceAtMost(maxScroll + overscrollMax)
            }
        }
        scrollOffsetPx = next
        syncCurrentValueFromOffset(playHaptic = true, notify = true)
        invalidate()
    }

    private fun handleTap(tapY: Float) {
        val centerY = paddingTop + (height - paddingTop - paddingBottom) * 0.5f
        val stepRows = ((tapY - centerY) / itemHeightPx.toFloat()).roundToInt()
        if (stepRows == 0) {
            snapToNearestAnimated()
            return
        }
        val count = itemCount()
        val currentIdx = (scrollOffsetPx / itemHeightPx.toFloat()).roundToInt()
        val targetIdx = if (wrapAround) {
            currentIdx + stepRows
        } else {
            (currentIdx + stepRows).coerceIn(0, count - 1)
        }
        val startY = scrollOffsetPx.roundToInt()
        val targetY = targetIdx * itemHeightPx
        scroller.startScroll(0, startY, 0, targetY - startY, 200)
        postInvalidateOnAnimation()
    }

    private fun startFling(velocityY: Int) {
        val count = itemCount()
        if (count <= 0) return
        val startY = scrollOffsetPx.roundToInt()
        val minY = if (wrapAround) Int.MIN_VALUE / 4 else 0
        val maxY = if (wrapAround) Int.MAX_VALUE / 4 else (count - 1) * itemHeightPx

        scroller.fling(0, startY, 0, velocityY, 0, 0, minY, maxY)
        val rawFinalY = scroller.finalY
        var snappedFinalY = (rawFinalY.toFloat() / itemHeightPx.toFloat()).roundToInt() * itemHeightPx
        if (!wrapAround) {
            snappedFinalY = snappedFinalY.coerceIn(0, (count - 1) * itemHeightPx)
        }
        scroller.abortAnimation()
        val deltaY = snappedFinalY - startY
        if (deltaY == 0) {
            snapImmediatelyToCurrent()
            return
        }
        val durationMs = ((abs(deltaY) * 1800f) / abs(velocityY).coerceAtLeast(1)).roundToInt().coerceIn(220, 720)
        scroller.startScroll(0, startY, 0, deltaY, durationMs)
        postInvalidateOnAnimation()
    }

    private fun snapToNearestAnimated() {
        val count = itemCount()
        if (count <= 0) return
        val nearestIndex = (scrollOffsetPx / itemHeightPx.toFloat()).roundToInt().let { idx ->
            if (wrapAround) idx else idx.coerceIn(0, count - 1)
        }
        val startY = scrollOffsetPx.roundToInt()
        val targetY = nearestIndex * itemHeightPx
        if (startY == targetY) {
            snapImmediatelyToCurrent()
            return
        }
        scroller.startScroll(0, startY, 0, targetY - startY, 180)
        postInvalidateOnAnimation()
    }

    private fun snapImmediatelyToCurrent() {
        val count = itemCount()
        if (count <= 0) return
        val nearestRaw = (scrollOffsetPx / itemHeightPx.toFloat()).roundToInt()
        val resolvedIndex = if (wrapAround) floorMod(nearestRaw, count) else nearestRaw.coerceIn(0, count - 1)
        scrollOffsetPx = resolvedIndex * itemHeightPx.toFloat()
        syncCurrentValueFromOffset(playHaptic = false, notify = true)
        invalidate()
    }

    private fun syncCurrentValueFromOffset(playHaptic: Boolean, notify: Boolean) {
        val count = itemCount()
        if (count <= 0) return
        val rawIndex = (scrollOffsetPx / itemHeightPx.toFloat()).roundToInt()
        val resolvedIndex = if (wrapAround) floorMod(rawIndex, count) else rawIndex.coerceIn(0, count - 1)
        val newValue = minVal + resolvedIndex
        if (resolvedIndex != lastNotifiedIndex) {
            lastNotifiedIndex = resolvedIndex
            currentValue = newValue
            updateContentDescription()
            if (playHaptic) {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
            if (notify) {
                onValueChangedListener?.invoke(currentValue)
            }
        }
    }

    private fun updateContentDescription() {
        contentDescription = formatter(currentValue)
    }

    private fun itemCount(): Int = (maxVal - minVal + 1).coerceAtLeast(0)

    private fun normalizeOffset(offset: Float, period: Float): Float {
        if (period <= 0f) return 0f
        val mod = offset % period
        return if (mod < 0f) mod + period else mod
    }

    private fun floorMod(x: Int, m: Int): Int {
        val r = x % m
        return if (r < 0) r + m else r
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
        scroller.forceFinished(true)
        recycleVelocityTracker()
    }
}
