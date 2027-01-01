package com.litho.cairn.ui.settings

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils
import com.litho.cairn.theme.CairnPalette
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnThemeAware
import com.litho.cairn.theme.Role
import com.litho.cairn.ui.common.CairnMotion
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Compact editorial colophon seal for [AboutActivity].
 *
 * Renders Cairn's canonical stacked rounded-triangular stone geometry framed by subtle
 * concentric contour grooves, letterpress registration ticks, and a theme-adaptive stylus arc
 * with a leading waymarker dot.
 */
class CairnColophonMarkView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr), CairnThemeAware {

    private val density = resources.displayMetrics.density

    private val backStoneUnitPath = Path()
    private val frontStoneUnitPath = Path()
    private val backStonePath = Path()
    private val frontStonePath = Path()
    private val transformMatrix = Matrix()
    private val arcRect = RectF()

    private val ambientPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 0.75f * density
        strokeCap = Paint.Cap.SQUARE
    }
    private val innerArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.25f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val outerArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val shadowFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val shadowStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }
    private val backStonePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val frontStonePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val frontRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 0.75f * density
    }

    @ColorInt private var primaryColor = 0
    @ColorInt private var primaryVariantColor = 0
    @ColorInt private var secondaryColor = 0
    @ColorInt private var secondaryVariantColor = 0
    @ColorInt private var backgroundColor = 0
    @ColorInt private var dividerColor = 0
    private var isDark = false

    private var centerX = 0f
    private var centerY = 0f
    private var innerRadius = 0f
    private var outerRadius = 0f
    private var emblemSize = 0f
    private var geometryReady = false

    private var arcProgress = 1f
    private var isHoldingEntrance = false
    private var entranceAnimator: ValueAnimator? = null
    private val fallbackRunnable = Runnable {
        if (isHoldingEntrance) {
            showSettled()
        }
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        buildUnitStonePaths()
        refreshThemeColors()
    }

    fun refreshThemeColors() {
        applyPalette(CairnTheme.palette(context))
        invalidate()
    }

    override fun onCairnThemeChanged(from: CairnPalette, to: CairnPalette) {
        applyPalette(to)
        invalidate()
    }

    /**
     * Holds the stylus arc retracted prior to [playHeldEntrance] while keeping the core stone
     * seal anchored so the masthead stays balanced during Activity slide transitions.
     */
    fun holdArcForEntrance(fallbackMs: Long = ENTRANCE_HOLD_TIMEOUT_MS) {
        if (!CairnMotion.areAnimatorsEnabled(context)) {
            showSettled()
            return
        }
        cancelAnimatorOnly()
        isHoldingEntrance = true
        arcProgress = 0f
        removeCallbacks(fallbackRunnable)
        postDelayed(fallbackRunnable, fallbackMs)
        invalidate()
    }

    /** Traces the held stylus cue arcs into place once the page transition finishes. */
    fun playHeldEntrance(startDelayMs: Long = 40L, durationMs: Long = ENTRANCE_DURATION_MS) {
        if (!isHoldingEntrance) return
        isHoldingEntrance = false
        removeCallbacks(fallbackRunnable)
        if (!CairnMotion.areAnimatorsEnabled(context)) {
            showSettled()
            return
        }
        cancelAnimatorOnly()
        arcProgress = 0f
        invalidate()

        var cancelled = false
        entranceAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            this.startDelay = startDelayMs
            this.duration = durationMs
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                arcProgress = anim.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (!cancelled) {
                        arcProgress = 1f
                        invalidate()
                    }
                    entranceAnimator = null
                }
            })
            start()
        }
    }

    fun showSettled() {
        isHoldingEntrance = false
        removeCallbacks(fallbackRunnable)
        cancelAnimatorOnly()
        if (arcProgress != 1f) {
            arcProgress = 1f
            invalidate()
        }
    }

    fun cancelEntrance() {
        showSettled()
    }

    private fun cancelAnimatorOnly() {
        entranceAnimator?.cancel()
        entranceAnimator = null
    }

    private fun applyPalette(palette: CairnPalette) {
        primaryColor = palette[Role.PRIMARY]
        primaryVariantColor = palette[Role.PRIMARY_VARIANT]
        secondaryColor = palette[Role.SECONDARY]
        secondaryVariantColor = palette[Role.SECONDARY_VARIANT]
        backgroundColor = palette[Role.BACKGROUND]
        dividerColor = palette[Role.DIVIDER]
        isDark = ColorUtils.calculateLuminance(backgroundColor) < 0.5
        if (geometryReady) {
            rebuildShaders()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) {
            geometryReady = false
            return
        }
        rebuildGeometry(w.toFloat(), h.toFloat())
        rebuildShaders()
    }

    private fun rebuildGeometry(w: Float, h: Float) {
        val contentW = (w - paddingLeft - paddingRight).coerceAtLeast(1f)
        val contentH = (h - paddingTop - paddingBottom).coerceAtLeast(1f)
        val size = min(contentW, contentH)

        centerX = paddingLeft + contentW * 0.5f
        centerY = paddingTop + contentH * 0.5f
        outerRadius = size * 0.44f
        innerRadius = size * 0.34f
        emblemSize = size * 0.48f

        transformMatrix.reset()
        transformMatrix.setScale(emblemSize, emblemSize)
        backStoneUnitPath.transform(transformMatrix, backStonePath)
        frontStoneUnitPath.transform(transformMatrix, frontStonePath)
        geometryReady = true
    }

    private fun rebuildShaders() {
        val ambientColor = ColorUtils.setAlphaComponent(
            secondaryColor,
            if (isDark) 0x16 else 0x0F
        )
        ambientPaint.shader = RadialGradient(
            0f,
            0f,
            outerRadius,
            intArrayOf(ambientColor, Color.TRANSPARENT),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP
        )

        val backStart = if (isDark) {
            ColorUtils.blendARGB(secondaryColor, backgroundColor, 0.08f)
        } else {
            ColorUtils.blendARGB(secondaryColor, Color.WHITE, 0.14f)
        }
        val backMid = if (isDark) {
            ColorUtils.blendARGB(secondaryColor, secondaryVariantColor, 0.35f)
        } else {
            secondaryColor
        }
        val backEnd = if (isDark) {
            ColorUtils.blendARGB(secondaryVariantColor, backgroundColor, 0.18f)
        } else {
            secondaryVariantColor
        }
        backStonePaint.shader = LinearGradient(
            -0.288f * emblemSize,
            -0.223f * emblemSize,
            0.231f * emblemSize,
            0.424f * emblemSize,
            intArrayOf(backStart, backMid, backEnd),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )

        val frontStart = ColorUtils.blendARGB(
            primaryColor,
            Color.WHITE,
            if (isDark) 0.22f else 0.14f
        )
        frontStonePaint.shader = RadialGradient(
            -0.061f * emblemSize,
            -0.216f * emblemSize,
            0.74f * emblemSize,
            intArrayOf(frontStart, primaryColor, primaryVariantColor),
            floatArrayOf(0f, 0.56f, 1f),
            Shader.TileMode.CLAMP
        )

        frontRimPaint.color = ColorUtils.setAlphaComponent(
            Color.WHITE,
            if (isDark) 0x36 else 0x26
        )

        val shadowBase = if (isDark) {
            Color.BLACK
        } else {
            ColorUtils.blendARGB(primaryVariantColor, Color.BLACK, 0.65f)
        }
        shadowFillPaint.color = shadowBase
        shadowStrokePaint.color = shadowBase
    }

    override fun onDraw(canvas: Canvas) {
        if (!geometryReady) return

        val arcT = easeOutCubic(arcProgress.coerceIn(0f, 1f))

        drawAmbientWash(canvas)
        drawConcentricGrooves(canvas)
        drawRegistrationTicks(canvas)
        drawStylusArcs(canvas, arcT)
        drawStackedStones(canvas)
    }

    private fun drawAmbientWash(canvas: Canvas) {
        canvas.save()
        canvas.translate(centerX, centerY)
        canvas.drawCircle(0f, 0f, outerRadius, ambientPaint)
        canvas.restore()
    }

    private fun drawConcentricGrooves(canvas: Canvas) {
        val ringTint = ColorUtils.blendARGB(dividerColor, primaryColor, if (isDark) 0.34f else 0.28f)
        val innerAlpha = ((if (isDark) 0.24f else 0.20f) * 255f).toInt().coerceIn(0, 255)
        ringPaint.color = ColorUtils.setAlphaComponent(ringTint, innerAlpha)
        canvas.drawCircle(centerX, centerY, innerRadius, ringPaint)

        val outerAlpha = ((if (isDark) 0.14f else 0.12f) * 255f).toInt().coerceIn(0, 255)
        ringPaint.color = ColorUtils.setAlphaComponent(ringTint, outerAlpha)
        canvas.drawCircle(centerX, centerY, outerRadius, ringPaint)
    }

    private fun drawRegistrationTicks(canvas: Canvas) {
        val tickAlpha = (Color.alpha(dividerColor) * (if (isDark) 0.68f else 0.76f)).toInt().coerceIn(0, 255)
        tickPaint.color = ColorUtils.setAlphaComponent(dividerColor, tickAlpha)
        val halfTick = 2.5f * density

        // North and west registration hairlines echoing print colophon crop marks.
        val northY = centerY - outerRadius
        canvas.drawLine(centerX, northY - halfTick, centerX, northY + halfTick, tickPaint)

        val westX = centerX - outerRadius
        canvas.drawLine(westX - halfTick, centerY, westX + halfTick, centerY, tickPaint)
    }

    private fun drawStylusArcs(canvas: Canvas, t: Float) {
        if (t <= 0.01f) return

        // Inner counter-arc aligned with the forward apex of the stone.
        arcRect.set(
            centerX - innerRadius,
            centerY - innerRadius,
            centerX + innerRadius,
            centerY + innerRadius
        )
        val innerAlpha = ((if (isDark) 0.36f else 0.30f) * t * 255f).toInt().coerceIn(0, 255)
        innerArcPaint.color = ColorUtils.setAlphaComponent(primaryColor, innerAlpha)
        canvas.drawArc(arcRect, INNER_ARC_START_DEG, INNER_ARC_SWEEP_DEG * t, false, innerArcPaint)

        // Outer stylus cue arc on outerRadius with a leading waymarker dot.
        arcRect.set(
            centerX - outerRadius,
            centerY - outerRadius,
            centerX + outerRadius,
            centerY + outerRadius
        )
        val outerSweep = OUTER_ARC_SWEEP_DEG * t
        val outerAlpha = ((if (isDark) 0.62f else 0.54f) * t * 255f).toInt().coerceIn(0, 255)
        outerArcPaint.color = ColorUtils.setAlphaComponent(secondaryColor, outerAlpha)
        canvas.drawArc(arcRect, OUTER_ARC_START_DEG, outerSweep, false, outerArcPaint)

        val tipRad = Math.toRadians((OUTER_ARC_START_DEG + outerSweep).toDouble())
        val tipX = centerX + (outerRadius * cos(tipRad)).toFloat()
        val tipY = centerY + (outerRadius * sin(tipRad)).toFloat()
        dotPaint.color = ColorUtils.setAlphaComponent(
            secondaryColor,
            (t * 255f).toInt().coerceIn(0, 255)
        )
        canvas.drawCircle(tipX, tipY, 2f * density * (0.65f + 0.35f * t), dotPaint)
    }

    private fun drawStackedStones(canvas: Canvas) {
        canvas.save()
        canvas.translate(centerX, centerY)

        drawSoftStoneShadow(canvas, backStonePath)
        canvas.drawPath(backStonePath, backStonePaint)

        drawSoftStoneShadow(canvas, frontStonePath)
        canvas.drawPath(frontStonePath, frontStonePaint)
        canvas.drawPath(frontStonePath, frontRimPaint)

        canvas.restore()
    }

    private fun drawSoftStoneShadow(canvas: Canvas, path: Path) {
        val dx = 0.6f * density
        val dy = 1.6f * density
        val baseFill = if (isDark) 0.14f else 0.055f
        val baseStroke = if (isDark) 0.08f else 0.032f

        canvas.save()
        canvas.translate(dx, dy)
        shadowFillPaint.alpha = (baseFill * 255f).toInt().coerceIn(0, 255)
        canvas.drawPath(path, shadowFillPaint)

        shadowStrokePaint.strokeWidth = 2.4f * density
        shadowStrokePaint.alpha = (baseStroke * 0.55f * 255f).toInt().coerceIn(0, 255)
        canvas.drawPath(path, shadowStrokePaint)

        shadowStrokePaint.strokeWidth = 1.2f * density
        shadowStrokePaint.alpha = (baseStroke * 255f).toInt().coerceIn(0, 255)
        canvas.drawPath(path, shadowStrokePaint)
        canvas.restore()
    }

    /**
     * Builds the canonical stacked stone paths from Cairn's 108x108 launcher vector coordinates,
     * normalized around the optical center (52.5, 53.2) over a 49.50 unit span.
     */
    private fun buildUnitStonePaths() {
        fun nx(x: Float): Float = (x - OPTICAL_CENTER_X) / SOURCE_SPAN
        fun ny(y: Float): Float = (y - OPTICAL_CENTER_Y) / SOURCE_SPAN

        backStoneUnitPath.reset()
        for (i in BACK_STONE_POINTS.indices step 2) {
            val x = nx(BACK_STONE_POINTS[i])
            val y = ny(BACK_STONE_POINTS[i + 1])
            if (i == 0) backStoneUnitPath.moveTo(x, y) else backStoneUnitPath.lineTo(x, y)
        }
        backStoneUnitPath.close()

        frontStoneUnitPath.reset()
        frontStoneUnitPath.moveTo(nx(38.63f), ny(65.23f))
        frontStoneUnitPath.cubicTo(
            nx(39.28f), ny(57.30f),
            nx(39.28f), ny(47.58f),
            nx(38.63f), ny(39.65f)
        )
        frontStoneUnitPath.cubicTo(
            nx(38.04f), ny(32.35f),
            nx(43.69f), ny(28.65f),
            nx(50.13f), ny(33.01f)
        )
        frontStoneUnitPath.cubicTo(
            nx(57.06f), ny(37.70f),
            nx(63.36f), ny(41.33f),
            nx(72.69f), ny(45.99f)
        )
        frontStoneUnitPath.cubicTo(
            nx(79.23f), ny(49.27f),
            nx(79.23f), ny(55.61f),
            nx(72.69f), ny(58.88f)
        )
        frontStoneUnitPath.cubicTo(
            nx(63.36f), ny(63.54f),
            nx(57.06f), ny(67.18f),
            nx(50.13f), ny(71.87f)
        )
        frontStoneUnitPath.cubicTo(
            nx(43.69f), ny(76.23f),
            nx(38.04f), ny(72.52f),
            nx(38.63f), ny(65.23f)
        )
        frontStoneUnitPath.close()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(fallbackRunnable)
        cancelAnimatorOnly()
    }

    private fun easeOutCubic(t: Float): Float {
        val inv = 1f - t.coerceIn(0f, 1f)
        return 1f - inv * inv * inv
    }

    companion object {
        private const val ENTRANCE_DURATION_MS = 520L
        private const val ENTRANCE_HOLD_TIMEOUT_MS = 1500L

        private const val OPTICAL_CENTER_X = 52.5f
        private const val OPTICAL_CENTER_Y = 53.2f
        private const val SOURCE_SPAN = 49.50f

        private const val INNER_ARC_START_DEG = 16f
        private const val INNER_ARC_SWEEP_DEG = 42f
        private const val OUTER_ARC_START_DEG = 212f
        private const val OUTER_ARC_SWEEP_DEG = 64f

        private val BACK_STONE_POINTS = floatArrayOf(
            36.81f, 38.42f, 36.90f, 38.52f, 37.25f, 43.73f, 37.45f, 50.12f,
            37.40f, 57.18f, 37.25f, 61.18f, 36.90f, 65.73f, 36.90f, 66.82f,
            37.12f, 68.53f, 37.45f, 69.82f, 38.21f, 71.58f, 39.09f, 72.77f,
            39.73f, 73.47f, 40.87f, 74.33f, 41.92f, 74.85f, 43.87f, 75.34f,
            45.10f, 75.37f, 42.73f, 76.98f, 41.52f, 77.53f, 40.62f, 77.84f,
            39.27f, 78.15f, 37.73f, 78.15f, 36.27f, 77.73f, 35.42f, 77.24f,
            34.28f, 76.18f, 33.73f, 75.38f, 33.32f, 74.57f, 33.03f, 73.68f,
            32.75f, 72.12f, 32.75f, 70.23f, 33.00f, 67.08f, 33.20f, 62.07f,
            33.20f, 54.23f, 33.00f, 49.23f, 32.75f, 46.07f, 32.75f, 44.17f,
            32.97f, 42.88f, 33.25f, 41.98f, 34.16f, 40.27f, 34.93f, 39.48f,
            35.48f, 39.06f
        )
    }
}
