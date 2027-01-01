package com.litho.cairn.ui.player

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import com.litho.cairn.R
import com.litho.cairn.player.ShufflePreference
import com.litho.cairn.theme.CairnPalette
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnThemeAware
import com.litho.cairn.ui.common.CairnMotion
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure 5x5 square dot-matrix preference pad for personalized shuffle.
 * - Horizontal (col -2..+2): rarely played (-1f) to frequently played (+1f)
 * - Vertical (row -2..+2): style jump (-1f) to style similar (+1f)
 */
class ShufflePreferencePadView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr), CairnThemeAware {

    var onPreferenceChanged: ((ShufflePreference, Boolean) -> Unit)? = null

    private var selectedCol: Int = 0 // -2..+2
    private var selectedRow: Int = 0 // -2..+2
    private var visualCol: Float = 0f
    private var visualRow: Float = 0f
    private var isDragging: Boolean = false
    private var snapAnimator: ValueAnimator? = null

    private val density = resources.displayMetrics.density
    private val padRect = RectF()

    private val cornerRadius = 4f * density
    private val labelTopSpace = 26f * density
    private val labelBottomSpace = 26f * density
    private val labelSideSpace = 62f * density
    private val dotInset = 24f * density
    private val baseDotRadius = 2.6f * density
    private val thumbRadius = 8.5f * density
    private val thumbActiveRadius = 10f * density

    private var accentColor: Int = 0
    private var textPrimaryColor: Int = 0
    private var textSecondaryColor: Int = 0

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 0.75f * density
    }

    private val originRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
    }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val thumbShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val labelTextSize = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_SP,
        12f,
        resources.displayMetrics
    )

    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = labelTextSize
    }

    private val activeLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = labelTextSize
        isFakeBoldText = true
    }

    init {
        applyThemeColors()
    }

    override fun onCairnThemeChanged(from: CairnPalette, to: CairnPalette) {
        applyThemeColors()
        invalidate()
    }

    private fun applyThemeColors() {
        accentColor = CairnTheme.color(context, R.color.cairn_secondary)
        textPrimaryColor = CairnTheme.color(context, R.color.cairn_text_primary)
        textSecondaryColor = CairnTheme.color(context, R.color.cairn_text_secondary)

        bgPaint.color = applyAlpha(textPrimaryColor, 0.045f)
        borderPaint.color = applyAlpha(textPrimaryColor, 0.12f)
        originRingPaint.color = applyAlpha(textPrimaryColor, 0.28f)
        thumbPaint.color = accentColor
        thumbShadowPaint.color = applyAlpha(accentColor, 0.24f)
        labelPaint.color = textSecondaryColor
        activeLabelPaint.color = textPrimaryColor
    }

    private fun applyAlpha(color: Int, factor: Float): Int {
        val alpha = (Color.alpha(color) * factor).toInt().coerceIn(0, 255)
        return Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))
    }

    private fun blendColor(from: Int, to: Int, ratio: Float): Int {
        val t = ratio.coerceIn(0f, 1f)
        val a = (Color.alpha(from) + (Color.alpha(to) - Color.alpha(from)) * t).toInt()
        val r = (Color.red(from) + (Color.red(to) - Color.red(from)) * t).toInt()
        val g = (Color.green(from) + (Color.green(to) - Color.green(from)) * t).toInt()
        val b = (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * t).toInt()
        return Color.argb(a, r, g, b)
    }

    fun getPreference(): ShufflePreference = ShufflePreference(
        familiarity = selectedCol / MAX_STEP.toFloat(),
        similarity = selectedRow / MAX_STEP.toFloat()
    ).clamped()

    fun isCentered(): Boolean = selectedCol == 0 && selectedRow == 0

    fun setPreference(preference: ShufflePreference, notify: Boolean = false, animate: Boolean = false) {
        val clamped = preference.clamped()
        val col = (clamped.familiarity * MAX_STEP).roundToInt().coerceIn(-MAX_STEP, MAX_STEP)
        val row = (clamped.similarity * MAX_STEP).roundToInt().coerceIn(-MAX_STEP, MAX_STEP)
        selectedCol = col
        selectedRow = row
        if (animate) {
            animateThumbTo(col.toFloat(), row.toFloat())
        } else {
            snapAnimator?.cancel()
            visualCol = col.toFloat()
            visualRow = row.toFloat()
            invalidate()
        }
        if (notify) {
            onPreferenceChanged?.invoke(getPreference(), false)
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val horizontalExtras = (paddingLeft + paddingRight + labelSideSpace * 2f).roundToInt()
        val verticalExtras = (paddingTop + paddingBottom + labelTopSpace + labelBottomSpace).roundToInt()
        val desiredPadSide = (212f * density).roundToInt()
        val maxWidth = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) {
            desiredPadSide + horizontalExtras
        } else {
            MeasureSpec.getSize(widthMeasureSpec)
        }
        val availW = (maxWidth - horizontalExtras).coerceAtLeast((148f * density).roundToInt())
        val padSide = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) {
            min(desiredPadSide, availW)
        } else {
            val availH = (MeasureSpec.getSize(heightMeasureSpec) - verticalExtras)
                .coerceAtLeast((148f * density).roundToInt())
            min(availW, availH)
        }
        val finalW = resolveSize(padSide + horizontalExtras, widthMeasureSpec)
        val finalH = resolveSize(padSide + verticalExtras, heightMeasureSpec)
        setMeasuredDimension(finalW, finalH)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val availW = (w - paddingLeft - paddingRight - labelSideSpace * 2f).coerceAtLeast(1f)
        val availH = (h - paddingTop - paddingBottom - labelTopSpace - labelBottomSpace).coerceAtLeast(1f)
        val side = min(availW, availH)
        val cx = paddingLeft + labelSideSpace + availW / 2f
        val cy = paddingTop + labelTopSpace + availH / 2f
        padRect.set(cx - side / 2f, cy - side / 2f, cx + side / 2f, cy + side / 2f)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (padRect.width() <= 0f || padRect.height() <= 0f) return

        val cx = padRect.centerX()
        val cy = padRect.centerY()
        val dotSpan = (padRect.width() - dotInset * 2f).coerceAtLeast(1f)
        val step = dotSpan / (GRID_COUNT - 1f)
        val startX = padRect.left + dotInset
        val startY = padRect.top + dotInset

        // Flat, restrained MD2 square surface
        canvas.drawRoundRect(padRect, cornerRadius, cornerRadius, bgPaint)
        canvas.drawRoundRect(padRect, cornerRadius, cornerRadius, borderPaint)

        // Pure origin indicator ring so center is always unmistakable
        canvas.drawCircle(cx, cy, 5.8f * density, originRingPaint)

        val thumbX = startX + (visualCol + MAX_STEP) * step
        val thumbY = startY + (MAX_STEP - visualRow) * step
        val idleDotColor = applyAlpha(textPrimaryColor, 0.24f)
        val influenceRadius = step * 1.45f

        // Pure 5x5 dot matrix with proximity illumination
        for (rowIdx in 0 until GRID_COUNT) {
            val dy = startY + rowIdx * step
            for (colIdx in 0 until GRID_COUNT) {
                val dx = startX + colIdx * step
                val dist = hypot(dx - thumbX, dy - thumbY)
                val proximity = (1f - dist / influenceRadius).coerceIn(0f, 1f)
                val r = baseDotRadius + proximity * 1.3f * density
                dotPaint.color = blendColor(idleDotColor, accentColor, proximity * 0.75f)
                canvas.drawCircle(dx, dy, r, dotPaint)
            }
        }

        // Single clean solid anchor thumb
        val currentR = if (isDragging) thumbActiveRadius else thumbRadius
        if (isDragging) {
            canvas.drawCircle(thumbX, thumbY, currentR + 6f * density, thumbShadowPaint)
        } else {
            canvas.drawCircle(thumbX, thumbY, currentR + 3.5f * density, thumbShadowPaint)
        }
        canvas.drawCircle(thumbX, thumbY, currentR, thumbPaint)

        // Four axis labels
        drawCenteredText(
            canvas,
            context.getString(R.string.shuffle_axis_similar),
            cx,
            padRect.top - 10f * density,
            if (selectedRow > 0) activeLabelPaint else labelPaint
        )
        drawCenteredText(
            canvas,
            context.getString(R.string.shuffle_axis_jump),
            cx,
            padRect.bottom + 19f * density,
            if (selectedRow < 0) activeLabelPaint else labelPaint
        )
        drawSideText(
            canvas,
            context.getString(R.string.shuffle_axis_rare),
            padRect.left - 12f * density,
            cy,
            alignRight = true,
            if (selectedCol < 0) activeLabelPaint else labelPaint
        )
        drawSideText(
            canvas,
            context.getString(R.string.shuffle_axis_frequent),
            padRect.right + 12f * density,
            cy,
            alignRight = false,
            if (selectedCol > 0) activeLabelPaint else labelPaint
        )
    }

    private fun drawCenteredText(canvas: Canvas, text: String, x: Float, baselineY: Float, paint: Paint) {
        paint.textAlign = Paint.Align.CENTER
        canvas.drawText(text, x, baselineY, paint)
    }

    private fun drawSideText(canvas: Canvas, text: String, x: Float, centerY: Float, alignRight: Boolean, paint: Paint) {
        paint.textAlign = if (alignRight) Paint.Align.RIGHT else Paint.Align.LEFT
        val fm = paint.fontMetrics
        val baseline = centerY - (fm.ascent + fm.descent) / 2f
        canvas.drawText(text, x, baseline, paint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (padRect.width() <= 0f || padRect.height() <= 0f) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                isDragging = true
                snapToTouch(event.x, event.y, isFinal = false)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (isDragging) {
                    snapToTouch(event.x, event.y, isFinal = false)
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isDragging = false
                snapToTouch(event.x, event.y, isFinal = true)
                invalidate()
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun snapToTouch(touchX: Float, touchY: Float, isFinal: Boolean) {
        val dotSpan = (padRect.width() - dotInset * 2f).coerceAtLeast(1f)
        val step = dotSpan / (GRID_COUNT - 1f)
        val startX = padRect.left + dotInset
        val startY = padRect.top + dotInset

        val colIndex = ((touchX - startX) / step).roundToInt().coerceIn(0, GRID_COUNT - 1)
        val rowIndex = ((touchY - startY) / step).roundToInt().coerceIn(0, GRID_COUNT - 1)

        val newCol = colIndex - MAX_STEP
        val newRow = MAX_STEP - rowIndex
        val changed = newCol != selectedCol || newRow != selectedRow

        if (changed) {
            selectedCol = newCol
            selectedRow = newRow
            performHapticFeedback(
                HapticFeedbackConstants.CLOCK_TICK,
                HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING
            )
            animateThumbTo(newCol.toFloat(), newRow.toFloat())
            onPreferenceChanged?.invoke(getPreference(), isFinal)
        } else if (isFinal) {
            animateThumbTo(selectedCol.toFloat(), selectedRow.toFloat())
            onPreferenceChanged?.invoke(getPreference(), true)
        }
    }

    private fun animateThumbTo(targetCol: Float, targetRow: Float) {
        snapAnimator?.cancel()
        val startCol = visualCol
        val startRow = visualRow
        if (abs(startCol - targetCol) < 0.01f && abs(startRow - targetRow) < 0.01f) {
            visualCol = targetCol
            visualRow = targetRow
            invalidate()
            return
        }
        if (!CairnMotion.areAnimatorsEnabled(context)) {
            visualCol = targetCol
            visualRow = targetRow
            invalidate()
            return
        }
        snapAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = SNAP_ANIM_DURATION_MS
            interpolator = DecelerateInterpolator(2.2f)
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                visualCol = startCol + (targetCol - startCol) * f
                visualRow = startRow + (targetRow - startRow) * f
                invalidate()
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        snapAnimator?.cancel()
        snapAnimator = null
        super.onDetachedFromWindow()
    }

    companion object {
        private const val GRID_COUNT = 5
        private const val MAX_STEP = GRID_COUNT / 2
        private const val SNAP_ANIM_DURATION_MS = 100L
    }
}
