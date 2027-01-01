package com.litho.cairn.ui.welcome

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
 * Editorial frontispiece artwork for onboarding Step 1.
 *
 * Renders Cairn's authentic stacked rounded-triangular stone geometry directly on Canvas
 * within an asymmetric architectural composition of concentric acoustic/contour grooves,
 * a left-keyline datum hairline, and a theme-adaptive stylus arc.
 */
class CairnWelcomeArtworkView @JvmOverloads constructor(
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
    private val ringRadii = FloatArray(4)

    private val ambientPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val datumPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 0.75f * density
        strokeCap = Paint.Cap.SQUARE
    }
    private val accentArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val innerArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.25f * density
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

    private var focalX = 0f
    private var focalY = 0f
    private var emblemSize = 0f
    private var leftKeylineX = 16f * density
    private var geometryReady = false

    private var entranceProgress = 1f
    private var entranceAnimator: ValueAnimator? = null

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

    fun playEntrance(startDelayMs: Long = 0L, durationMs: Long = ENTRANCE_DURATION_MS) {
        cancelEntranceAnimator()
        if (!CairnMotion.areAnimatorsEnabled(context)) {
            entranceProgress = 1f
            invalidate()
            return
        }
        entranceProgress = 0f
        invalidate()

        var cancelled = false
        entranceAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            this.startDelay = startDelayMs
            this.duration = durationMs
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                entranceProgress = anim.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (!cancelled) {
                        entranceProgress = 1f
                        invalidate()
                    }
                    entranceAnimator = null
                }
            })
            start()
        }
    }

    fun showSettled() {
        cancelEntranceAnimator()
        if (entranceProgress != 1f) {
            entranceProgress = 1f
            invalidate()
        }
    }

    fun cancelEntrance() {
        cancelEntranceAnimator()
        entranceProgress = 1f
    }

    private fun cancelEntranceAnimator() {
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
        emblemSize = min(w * 0.40f, h * 0.46f).coerceIn(112f * density, 160f * density)
        val rightSafeCenter = (w - emblemSize * 0.72f).coerceAtLeast(w * 0.50f)
        focalX = (w * 0.57f).coerceIn(w * 0.50f, rightSafeCenter)
        focalY = h * 0.52f
        leftKeylineX = 16f * density

        ringRadii[0] = emblemSize * 0.68f
        ringRadii[1] = emblemSize * 1.04f
        ringRadii[2] = emblemSize * 1.42f
        ringRadii[3] = emblemSize * 1.82f

        transformMatrix.reset()
        transformMatrix.setScale(emblemSize, emblemSize)
        backStoneUnitPath.transform(transformMatrix, backStonePath)
        frontStoneUnitPath.transform(transformMatrix, frontStonePath)
        geometryReady = true
    }

    private fun rebuildShaders() {
        val ambientColor = ColorUtils.setAlphaComponent(
            secondaryColor,
            if (isDark) 0x16 else 0x10
        )
        ambientPaint.shader = RadialGradient(
            0f,
            0f,
            emblemSize * 0.96f,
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
        val frontMid = primaryColor
        val frontEnd = primaryVariantColor
        frontStonePaint.shader = RadialGradient(
            -0.061f * emblemSize,
            -0.216f * emblemSize,
            0.74f * emblemSize,
            intArrayOf(frontStart, frontMid, frontEnd),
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

        val p = entranceProgress.coerceIn(0f, 1f)
        val ringsT = easeOutCubic(subProgress(p, 0.00f, 0.76f))
        val datumT = easeOutCubic(subProgress(p, 0.06f, 0.64f))
        val backT = easeOutCubic(subProgress(p, 0.06f, 0.66f))
        val frontT = easeOutCubic(subProgress(p, 0.14f, 0.74f))
        val arcT = easeOutCubic(subProgress(p, 0.28f, 1.00f))

        drawAmbientGlow(canvas, ringsT)
        drawConcentricRings(canvas, ringsT)
        drawRegistrationDatum(canvas, datumT)
        drawAcousticArcs(canvas, arcT)
        drawBackStone(canvas, backT)
        drawFrontStone(canvas, frontT)
    }

    private fun drawAmbientGlow(canvas: Canvas, t: Float) {
        if (t <= 0.01f) return
        ambientPaint.alpha = (255f * t).toInt().coerceIn(0, 255)
        canvas.save()
        canvas.translate(focalX, focalY)
        canvas.drawCircle(0f, 0f, emblemSize * 0.96f, ambientPaint)
        canvas.restore()
    }

    private fun drawConcentricRings(canvas: Canvas, t: Float) {
        if (t <= 0.01f) return
        val baseAlphas = if (isDark) DARK_RING_ALPHAS else LIGHT_RING_ALPHAS
        val ringTint = ColorUtils.blendARGB(dividerColor, primaryColor, if (isDark) 0.34f else 0.28f)
        val scale = 0.92f + 0.08f * t
        for (i in ringRadii.indices) {
            val alpha = (baseAlphas[i] * t * 255f).toInt().coerceIn(0, 255)
            if (alpha <= 0) continue
            ringPaint.color = ColorUtils.setAlphaComponent(ringTint, alpha)
            canvas.drawCircle(focalX, focalY, ringRadii[i] * scale, ringPaint)
        }
    }

    private fun drawRegistrationDatum(canvas: Canvas, t: Float) {
        if (t <= 0.01f) return
        val datumAlpha = (Color.alpha(dividerColor) * (if (isDark) 0.72f else 0.80f) * t).toInt().coerceIn(0, 255)
        datumPaint.color = ColorUtils.setAlphaComponent(dividerColor, datumAlpha)

        // Left horizontal datum aligned to the 16dp masthead keyline.
        val lineEnd = focalX - ringRadii[0] - 12f * density
        if (lineEnd - leftKeylineX >= 16f * density) {
            val animatedEnd = leftKeylineX + (lineEnd - leftKeylineX) * t
            canvas.drawLine(leftKeylineX, focalY, animatedEnd, focalY, datumPaint)
        }

        // Subtle north meridian tick above the inner ring.
        val tickBottom = focalY - ringRadii[0] - 8f * density
        val tickTop = tickBottom - 16f * density
        if (tickTop >= 8f * density) {
            val currentTop = tickBottom - (tickBottom - tickTop) * t
            canvas.drawLine(focalX, tickBottom, focalX, currentTop, datumPaint)
        }
    }

    private fun drawAcousticArcs(canvas: Canvas, t: Float) {
        if (t <= 0.01f) return

        // Inner pulse arc aligned with the forward apex of the stone.
        val rInner = ringRadii[0]
        arcRect.set(focalX - rInner, focalY - rInner, focalX + rInner, focalY + rInner)
        val innerAlpha = ((if (isDark) 0.34f else 0.28f) * t * 255f).toInt().coerceIn(0, 255)
        innerArcPaint.color = ColorUtils.setAlphaComponent(primaryColor, innerAlpha)
        canvas.drawArc(arcRect, INNER_ARC_START_DEG, INNER_ARC_SWEEP_DEG * t, false, innerArcPaint)

        // Outer stylus cue arc on r2 with a leading waymarker dot.
        val rOuter = ringRadii[1]
        arcRect.set(focalX - rOuter, focalY - rOuter, focalX + rOuter, focalY + rOuter)
        val outerSweep = OUTER_ARC_SWEEP_DEG * t
        val outerAlpha = ((if (isDark) 0.56f else 0.48f) * t * 255f).toInt().coerceIn(0, 255)
        accentArcPaint.color = ColorUtils.setAlphaComponent(secondaryColor, outerAlpha)
        canvas.drawArc(arcRect, OUTER_ARC_START_DEG, outerSweep, false, accentArcPaint)

        val tipRad = Math.toRadians((OUTER_ARC_START_DEG + outerSweep).toDouble())
        val tipX = focalX + (rOuter * cos(tipRad)).toFloat()
        val tipY = focalY + (rOuter * sin(tipRad)).toFloat()
        dotPaint.color = ColorUtils.setAlphaComponent(
            secondaryColor,
            (t * 255f).toInt().coerceIn(0, 255)
        )
        canvas.drawCircle(tipX, tipY, 2.5f * density * (0.6f + 0.4f * t), dotPaint)
    }

    private fun drawBackStone(canvas: Canvas, t: Float) {
        if (t <= 0.01f) return
        val offsetX = -6f * density * (1f - t)
        val offsetY = 5f * density * (1f - t)
        val scale = 0.96f + 0.04f * t

        canvas.save()
        canvas.translate(focalX + offsetX, focalY + offsetY)
        canvas.scale(scale, scale)
        drawSoftStoneShadow(canvas, backStonePath, t)
        backStonePaint.alpha = (t * 255f).toInt().coerceIn(0, 255)
        canvas.drawPath(backStonePath, backStonePaint)
        canvas.restore()
    }

    private fun drawFrontStone(canvas: Canvas, t: Float) {
        if (t <= 0.01f) return
        val offsetX = 5f * density * (1f - t)
        val offsetY = -4f * density * (1f - t)
        val scale = 0.94f + 0.06f * t

        canvas.save()
        canvas.translate(focalX + offsetX, focalY + offsetY)
        canvas.scale(scale, scale)
        drawSoftStoneShadow(canvas, frontStonePath, t)
        frontStonePaint.alpha = (t * 255f).toInt().coerceIn(0, 255)
        canvas.drawPath(frontStonePath, frontStonePaint)
        frontRimPaint.alpha = ((if (isDark) 0x36 else 0x26) * t).toInt().coerceIn(0, 255)
        canvas.drawPath(frontStonePath, frontRimPaint)
        canvas.restore()
    }

    private fun drawSoftStoneShadow(canvas: Canvas, path: Path, t: Float) {
        val dx = 0.8f * density
        val dy = 2.4f * density
        val baseFill = if (isDark) 0.14f else 0.055f
        val baseStroke = if (isDark) 0.08f else 0.032f

        canvas.save()
        canvas.translate(dx, dy)
        shadowFillPaint.alpha = (baseFill * t * 255f).toInt().coerceIn(0, 255)
        canvas.drawPath(path, shadowFillPaint)

        shadowStrokePaint.strokeWidth = 3.5f * density
        shadowStrokePaint.alpha = (baseStroke * 0.55f * t * 255f).toInt().coerceIn(0, 255)
        canvas.drawPath(path, shadowStrokePaint)

        shadowStrokePaint.strokeWidth = 1.6f * density
        shadowStrokePaint.alpha = (baseStroke * t * 255f).toInt().coerceIn(0, 255)
        canvas.drawPath(path, shadowStrokePaint)
        canvas.restore()
    }

    /**
     * Builds the canonical stacked stone paths directly from Cairn's launcher vector coordinates
     * (108x108 viewport), normalized around the optical center (52.5, 53.2) over a 49.50 unit span.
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
        cancelEntranceAnimator()
    }

    private fun subProgress(progress: Float, start: Float, end: Float): Float =
        ((progress - start) / (end - start)).coerceIn(0f, 1f)

    private fun easeOutCubic(t: Float): Float {
        val inv = 1f - t.coerceIn(0f, 1f)
        return 1f - inv * inv * inv
    }

    companion object {
        private const val ENTRANCE_DURATION_MS = 660L
        private const val OPTICAL_CENTER_X = 52.5f
        private const val OPTICAL_CENTER_Y = 53.2f
        private const val SOURCE_SPAN = 49.50f

        private const val INNER_ARC_START_DEG = 18f
        private const val INNER_ARC_SWEEP_DEG = 44f
        private const val OUTER_ARC_START_DEG = 210f
        private const val OUTER_ARC_SWEEP_DEG = 54f

        private val LIGHT_RING_ALPHAS = floatArrayOf(0.18f, 0.12f, 0.075f, 0.045f)
        private val DARK_RING_ALPHAS = floatArrayOf(0.22f, 0.14f, 0.085f, 0.05f)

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
