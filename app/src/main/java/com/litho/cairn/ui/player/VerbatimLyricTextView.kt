package com.litho.cairn.ui.player

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
import android.text.Layout
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import androidx.annotation.ColorInt
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.graphics.ColorUtils
import com.litho.cairn.lyrics.LyricWord
import com.litho.cairn.theme.CairnTypography
import com.litho.cairn.ui.common.CairnMotion
import java.text.BreakIterator
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * Lyric line view supporting:
 * 1. Reflow-free smooth color, scale, and lift transitions between inactive and active states.
 * 2. Independently configurable verbatim sweep style (smooth horizontal gradient vs. crisp hard cut).
 * 3. Independently configurable continuous silk-wave Y-axis lift following horizontal playback progress.
 * 4. Clean MD2 rendering with zero blur or glow filters.
 */
class VerbatimLyricTextView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : AppCompatTextView(context, attrs, defStyleAttr) {

    private data class GlyphCluster(
        val charStart: Int,
        val charEnd: Int,
        val visualLine: Int,
        val leftX: Float,
        val rightX: Float,
        val baselineY: Float,
        val lineTop: Float,
        val lineBottom: Float,
        val flowLeft: Float,
        val flowRight: Float
    ) {
        val width: Float get() = (rightX - leftX).coerceAtLeast(1f)
        val flowCenter: Float get() = (flowLeft + flowRight) * 0.5f
    }

    private val argbEvaluator = ArgbEvaluator()
    private var stateAnimator: ValueAnimator? = null

    private var activeColor: Int = currentTextColor
    private var currentDisplayColor: Int = currentTextColor
    private var currentLitColor: Int = currentTextColor
    private var currentUnlitColor: Int = currentTextColor
    private var currentScale = INACTIVE_SCALE
    private var activeLiftFactor = 0f

    private var isLineActive = false
    private var isLinePreview = false
    private var isInterludeMode = false
    private var karaokeLiftEnabled = true
    private var verbatimGradientEnabled = true
    private var words: List<LyricWord> = emptyList()
    private var wordCharRanges: List<IntRange> = emptyList()
    private var currentPositionMs: Long = 0L
    private var isCenteredGravity = false

    // Cached layout geometry for allocation-free 60/120fps karaoke frames.
    private var geometryDirty = true
    private var canUseSilkWave = true
    private var cachedLayoutRef: Layout? = null
    private var cachedLayoutWidth: Int = -1
    private var cachedLayoutTextSize: Float = -1f
    private var lineLefts: FloatArray = FloatArray(0)
    private var lineRights: FloatArray = FloatArray(0)
    private var lineFlowOffsets: FloatArray = FloatArray(0)
    private var totalFlowWidth: Float = 0f
    private var flowWordTimings: List<KaraokeLyricMath.FlowWordTiming> = emptyList()
    private var glyphClusters: List<GlyphCluster> = emptyList()

    // Per-cluster critically-damped spring state (primitive arrays keep 120fps frames allocation-free).
    private var clusterLifts: FloatArray = FloatArray(0)
    private var clusterVelocities: FloatArray = FloatArray(0)
    private var lastSpringTimeNanos: Long = 0L
    private var snapSpringOnNextDraw: Boolean = true
    private var hasPendingSpringSettle: Boolean = false

    // Reusable gradient shader & matrix so sweep frames stay allocation-free.
    private var sweepShader: LinearGradient? = null
    private var cachedShaderLitColor: Int = 0
    private var cachedShaderUnlitColor: Int = 0
    private val shaderMatrix = Matrix()

    private val density = resources.displayMetrics.density
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private var appliedFontMode: CairnTypography.FontMode? = null

    init {
        refreshTypography()
    }

    val isExitAnimating: Boolean
        get() = !isLineActive && (activeLiftFactor > LIFT_EPSILON || hasPendingSpringSettle)

    fun refreshTypography() {
        val currentMode = CairnTypography.mode
        val target = CairnTypography.lyricPrimary(context)
        if (appliedFontMode != currentMode || typeface !== target) {
            appliedFontMode = currentMode
            typeface = target
            paint.isFakeBoldText = shouldUseFakeBold() && isLineActive && words.isEmpty() && !isInterludeMode
            geometryDirty = true
            invalidate()
        }
    }

    private fun shouldUseFakeBold(): Boolean = CairnTypography.mode == CairnTypography.FontMode.SYSTEM

    fun bindStyle(
        lineText: String,
        lineWords: List<LyricWord>,
        isActive: Boolean,
        isPreview: Boolean,
        animateTransition: Boolean,
        @ColorInt targetActiveColor: Int,
        @ColorInt targetInactiveColor: Int,
        @ColorInt targetPreviewColor: Int,
        layoutTextSizeSp: Float,
        inactiveScaleRatio: Float,
        textGravity: Int,
        isInterlude: Boolean = false,
        @ColorInt targetActiveUnlitColor: Int = targetInactiveColor,
        enableKaraokeLift: Boolean = true,
        enableVerbatimGradient: Boolean = true
    ) {
        refreshTypography()
        val effectiveText = if (isInterlude) INTERLUDE_MEASURE_TEXT else lineText
        val textChanged = text?.toString() != effectiveText
        if (textChanged) {
            text = effectiveText
        }
        if (gravity != textGravity) {
            gravity = textGravity
            geometryDirty = true
        }
        isCenteredGravity = (textGravity and Gravity.HORIZONTAL_GRAVITY_MASK) == Gravity.CENTER_HORIZONTAL

        val targetPx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            layoutTextSizeSp,
            resources.displayMetrics
        )
        if (abs(textSize - targetPx) > 0.5f) {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, layoutTextSizeSp)
            geometryDirty = true
        }

        val wordsChanged = words !== lineWords && words != lineWords
        val liftModeChanged = karaokeLiftEnabled != enableKaraokeLift
        isInterludeMode = isInterlude
        karaokeLiftEnabled = enableKaraokeLift
        verbatimGradientEnabled = enableVerbatimGradient
        words = lineWords
        if (isInterlude) {
            wordCharRanges = emptyList()
            flowWordTimings = emptyList()
            glyphClusters = emptyList()
            resetSpringState(snapNext = true)
            geometryDirty = false
        } else if (textChanged || wordsChanged || wordCharRanges.size != lineWords.size) {
            wordCharRanges = computeWordCharRanges(effectiveText, lineWords)
            resetSpringState(snapNext = true)
            geometryDirty = true
        } else if (liftModeChanged || !animateTransition) {
            snapSpringOnNextDraw = !animateTransition || !enableKaraokeLift
            if (!enableKaraokeLift) {
                hasPendingSpringSettle = false
            }
        }

        activeColor = targetActiveColor
        val targetColor = when {
            isActive -> targetActiveColor
            isPreview -> targetPreviewColor
            else -> targetInactiveColor
        }
        val targetLitColor = if (isActive) targetActiveColor else targetColor
        val targetUnlitColor = if (isActive) targetActiveUnlitColor else targetColor
        val targetLiftFactor = if (isActive && !isInterlude && lineWords.isNotEmpty() && enableKaraokeLift) 1f else 0f
        val targetScale = when {
            isActive -> 1.0f
            isPreview -> (inactiveScaleRatio + 1.0f) * 0.5f
            else -> inactiveScaleRatio
        }

        paint.isFakeBoldText = shouldUseFakeBold() && isActive && lineWords.isEmpty() && !isInterlude
        val activeChanged = isLineActive != isActive
        isLineActive = isActive
        isLinePreview = isPreview

        updatePivot()

        val needsAnim = animateTransition && (
            activeChanged ||
                currentDisplayColor != targetColor ||
                currentLitColor != targetLitColor ||
                currentUnlitColor != targetUnlitColor ||
                abs(currentScale - targetScale) > 0.005f ||
                abs(activeLiftFactor - targetLiftFactor) > 0.005f
            )

        if (needsAnim) {
            startStateTransition(
                targetColor = targetColor,
                targetLitColor = targetLitColor,
                targetUnlitColor = targetUnlitColor,
                targetScale = targetScale,
                targetLiftFactor = targetLiftFactor
            )
        } else {
            stateAnimator?.cancel()
            stateAnimator = null
            currentDisplayColor = targetColor
            currentLitColor = targetLitColor
            currentUnlitColor = targetUnlitColor
            currentScale = targetScale
            activeLiftFactor = targetLiftFactor
            setTextColor(targetColor)
            scaleX = targetScale
            scaleY = targetScale
        }
        invalidate()
    }

    fun updateVerbatimPosition(positionMs: Long) {
        if (currentPositionMs == positionMs) return
        val prevPositionMs = currentPositionMs
        currentPositionMs = positionMs
        if (words.isEmpty()) return
        if (!isLineActive && activeLiftFactor <= LIFT_EPSILON) return

        val firstStart = words.first().startMs - KaraokeLyricMath.WAVE_PRE_ROLL_MS
        val settleEnd = words.last().endMs + KaraokeLyricMath.WAVE_TAIL_SETTLE_MS
        if (!hasPendingSpringSettle &&
            ((prevPositionMs < firstStart && positionMs < firstStart) ||
                (prevPositionMs > settleEnd && positionMs > settleEnd))
        ) {
            return
        }
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        geometryDirty = true
        updatePivot()
    }

    private fun updatePivot() {
        pivotX = if (isCenteredGravity) width * 0.5f else paddingLeft.toFloat()
        pivotY = height * 0.5f
    }

    private fun startStateTransition(
        @ColorInt targetColor: Int,
        @ColorInt targetLitColor: Int,
        @ColorInt targetUnlitColor: Int,
        targetScale: Float,
        targetLiftFactor: Float
    ) {
        stateAnimator?.cancel()
        val fromColor = currentDisplayColor
        val fromLitColor = currentLitColor
        val fromUnlitColor = currentUnlitColor
        val fromScale = currentScale
        val fromLift = activeLiftFactor

        if (fromColor == targetColor &&
            fromLitColor == targetLitColor &&
            fromUnlitColor == targetUnlitColor &&
            abs(fromScale - targetScale) < 0.005f &&
            abs(fromLift - targetLiftFactor) < 0.005f
        ) {
            currentDisplayColor = targetColor
            currentLitColor = targetLitColor
            currentUnlitColor = targetUnlitColor
            currentScale = targetScale
            activeLiftFactor = targetLiftFactor
            setTextColor(targetColor)
            scaleX = targetScale
            scaleY = targetScale
            return
        }
        if (!CairnMotion.areAnimatorsEnabled(context)) {
            stateAnimator = null
            currentDisplayColor = targetColor
            currentLitColor = targetLitColor
            currentUnlitColor = targetUnlitColor
            currentScale = targetScale
            activeLiftFactor = targetLiftFactor
            setTextColor(targetColor)
            scaleX = targetScale
            scaleY = targetScale
            invalidate()
            return
        }
        stateAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = STATE_TRANSITION_DURATION_MS
            interpolator = CairnMotion.standardInterpolator
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                val blended = argbEvaluator.evaluate(f, fromColor, targetColor) as Int
                val blendedLit = argbEvaluator.evaluate(f, fromLitColor, targetLitColor) as Int
                val blendedUnlit = argbEvaluator.evaluate(f, fromUnlitColor, targetUnlitColor) as Int
                val s = fromScale + (targetScale - fromScale) * f
                val lift = fromLift + (targetLiftFactor - fromLift) * f
                currentDisplayColor = blended
                currentLitColor = blendedLit
                currentUnlitColor = blendedUnlit
                currentScale = s
                activeLiftFactor = lift
                setTextColor(blended)
                scaleX = s
                scaleY = s
                invalidate()
            }
            start()
        }
    }

    fun cancelAnimations() {
        stateAnimator?.cancel()
        stateAnimator = null
        hasPendingSpringSettle = false
        lastSpringTimeNanos = 0L
    }

    private fun resetSpringState(snapNext: Boolean) {
        clusterLifts = FloatArray(0)
        clusterVelocities = FloatArray(0)
        lastSpringTimeNanos = 0L
        hasPendingSpringSettle = false
        snapSpringOnNextDraw = snapNext
    }

    override fun onDetachedFromWindow() {
        cancelAnimations()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        if (isInterludeMode) {
            drawInterludeDots(canvas)
            return
        }
        val textLayout = layout
        val shouldDrawVerbatim = words.isNotEmpty() &&
            wordCharRanges.isNotEmpty() &&
            textLayout != null &&
            (isLineActive || activeLiftFactor > LIFT_EPSILON || hasPendingSpringSettle)

        if (!shouldDrawVerbatim) {
            super.onDraw(canvas)
            return
        }

        ensureFlowGeometry(textLayout)
        if (flowWordTimings.isEmpty() || totalFlowWidth <= 0f) {
            super.onDraw(canvas)
            return
        }

        val useWaveLift = canUseSilkWave &&
            glyphClusters.isNotEmpty() &&
            (activeLiftFactor > LIFT_EPSILON || hasPendingSpringSettle)
        if (useWaveLift) {
            drawSilkWaveKaraoke(canvas)
        } else {
            drawFlatVerbatimSweep(canvas, textLayout)
        }
    }

    private fun ensureFlowGeometry(textLayout: Layout) {
        if (!geometryDirty &&
            cachedLayoutRef === textLayout &&
            cachedLayoutWidth == width &&
            abs(cachedLayoutTextSize - textSize) < 0.25f
        ) {
            return
        }
        cachedLayoutRef = textLayout
        cachedLayoutWidth = width
        cachedLayoutTextSize = textSize
        geometryDirty = false

        val lineStr = text?.toString().orEmpty()
        val lineCount = textLayout.lineCount
        if (lineStr.isEmpty() || lineCount <= 0 || words.isEmpty() || wordCharRanges.isEmpty()) {
            lineLefts = FloatArray(0)
            lineRights = FloatArray(0)
            lineFlowOffsets = FloatArray(0)
            totalFlowWidth = 0f
            flowWordTimings = emptyList()
            glyphClusters = emptyList()
            canUseSilkWave = false
            return
        }

        val lefts = FloatArray(lineCount)
        val rights = FloatArray(lineCount)
        val offsets = FloatArray(lineCount)
        var accWidth = 0f
        var pureLtr = true

        for (vLine in 0 until lineCount) {
            if (textLayout.getParagraphDirection(vLine) != Layout.DIR_LEFT_TO_RIGHT) {
                pureLtr = false
            }
            val l = textLayout.getLineLeft(vLine)
            val r = textLayout.getLineRight(vLine)
            lefts[vLine] = l
            rights[vLine] = maxOf(r, l + 1f)
            offsets[vLine] = accWidth
            accWidth += (rights[vLine] - lefts[vLine])
        }
        if (pureLtr) {
            for (idx in lineStr.indices) {
                if (textLayout.isRtlCharAt(idx)) {
                    pureLtr = false
                    break
                }
            }
        }

        lineLefts = lefts
        lineRights = rights
        lineFlowOffsets = offsets
        totalFlowWidth = accWidth
        canUseSilkWave = pureLtr

        // Map each LyricWord onto flattened monotonic flow-X coordinates so sweep and silk wave stay locked.
        val timings = ArrayList<KaraokeLyricMath.FlowWordTiming>(words.size)
        val count = minOf(words.size, wordCharRanges.size)
        var prevEndFlow = 0f
        for (i in 0 until count) {
            val word = words[i]
            val range = wordCharRanges[i]
            val startIdx = range.first.coerceIn(0, lineStr.length)
            val rawEndIdx = (range.last + 1).coerceIn(startIdx, lineStr.length)
            val visibleEndIdx = trimTrailingWhitespaceEnd(lineStr, startIdx, rawEndIdx).let {
                if (it > startIdx) it else rawEndIdx
            }
            val startFlow = charOffsetToFlowX(textLayout, lefts, rights, offsets, startIdx, isEnd = false)
                .coerceIn(prevEndFlow, accWidth)
            val endFlow = charOffsetToFlowX(textLayout, lefts, rights, offsets, visibleEndIdx, isEnd = true)
                .coerceIn(startFlow, accWidth)
            timings.add(
                KaraokeLyricMath.FlowWordTiming(
                    startMs = word.startMs,
                    endMs = word.endMs,
                    flowStart = startFlow,
                    flowEnd = endFlow
                )
            )
            prevEndFlow = maxOf(prevEndFlow, endFlow)
        }
        flowWordTimings = timings

        if (!pureLtr) {
            glyphClusters = emptyList()
            return
        }

        // Split each visual line into Unicode grapheme clusters so the silk wave flows continuously
        // across characters instead of stepping in discrete word/character blocks.
        val clusters = ArrayList<GlyphCluster>(lineStr.length)
        val breakIt = BreakIterator.getCharacterInstance()
        breakIt.setText(lineStr)

        for (vLine in 0 until lineCount) {
            val lineStart = textLayout.getLineStart(vLine)
            val lineEnd = textLayout.getLineEnd(vLine)
            val lineTop = textLayout.getLineTop(vLine).toFloat()
            val lineBottom = textLayout.getLineBottom(vLine).toFloat()
            val baselineY = textLayout.getLineBaseline(vLine).toFloat()
            val lineLeft = lefts[vLine]
            val lineRight = rights[vLine]
            val flowBase = offsets[vLine]

            var cur = lineStart
            while (cur < lineEnd) {
                val nextBoundary = breakIt.following(cur)
                var next = if (nextBoundary == BreakIterator.DONE) lineEnd else minOf(nextBoundary, lineEnd)
                if (next <= cur) next = cur + 1

                if (isAllWhitespace(lineStr, cur, next)) {
                    cur = next
                    continue
                }

                val leftX = textLayout.getPrimaryHorizontal(cur)
                // Merge ligature/composite runs if Layout reports identical horizontal advance.
                var endIdx = next
                var rightX = if (endIdx < lineEnd) {
                    textLayout.getPrimaryHorizontal(endIdx)
                } else {
                    lineRight
                }
                while (rightX <= leftX + 0.25f && endIdx < lineEnd) {
                    val after = breakIt.following(endIdx)
                    val nextEnd = if (after == BreakIterator.DONE) lineEnd else minOf(after, lineEnd)
                    if (nextEnd <= endIdx || isAllWhitespace(lineStr, endIdx, nextEnd)) break
                    endIdx = nextEnd
                    rightX = if (endIdx < lineEnd) {
                        textLayout.getPrimaryHorizontal(endIdx)
                    } else {
                        lineRight
                    }
                }
                if (rightX <= leftX + 0.25f) {
                    rightX = leftX + paint.measureText(lineStr, cur, endIdx).coerceAtLeast(1f)
                }

                val flowLeft = (flowBase + (leftX - lineLeft)).coerceIn(0f, accWidth)
                val flowRight = (flowBase + (rightX - lineLeft)).coerceIn(flowLeft + 0.5f, maxOf(accWidth, flowLeft + 0.5f))
                clusters.add(
                    GlyphCluster(
                        charStart = cur,
                        charEnd = endIdx,
                        visualLine = vLine,
                        leftX = leftX,
                        rightX = rightX,
                        baselineY = baselineY,
                        lineTop = lineTop,
                        lineBottom = lineBottom,
                        flowLeft = flowLeft,
                        flowRight = flowRight
                    )
                )
                cur = endIdx
            }
        }
        glyphClusters = clusters
        if (clusterLifts.size != clusters.size) {
            clusterLifts = FloatArray(clusters.size)
            clusterVelocities = FloatArray(clusters.size)
            lastSpringTimeNanos = 0L
            snapSpringOnNextDraw = true
        }
    }

    /**
     * Draws each grapheme cluster positioned on a temporally-damped C2-continuous silk-wave surface
     * driven by horizontal sweep progress, keeping fast vocals calm and liquid-smooth.
     */
    private fun drawSilkWaveKaraoke(canvas: Canvas) {
        val textStr = text?.toString() ?: return
        val padLeft = compoundPaddingLeft.toFloat()
        val padTop = extendedPaddingTop.toFloat()
        val viewWidth = width.toFloat()

        val maxLiftPx = (textSize * MAX_LIFT_TEXT_RATIO).coerceIn(3.0f * density, 5.2f * density)
        val waveHalfWidthPx = (textSize * SILK_WAVE_HALF_WIDTH_RATIO).coerceIn(44f * density, 88f * density)
        val sweepFlowX = KaraokeLyricMath.computeSweepFlowX(flowWordTimings, totalFlowWidth, currentPositionMs)
        val wavefrontFlowX = KaraokeLyricMath.computeSilkWavefrontFlowX(
            timings = flowWordTimings,
            totalFlowWidth = totalFlowWidth,
            waveHalfWidthPx = waveHalfWidthPx,
            positionMs = currentPositionMs
        )
        val featherPx = (textSize * SWEEP_GRADIENT_RATIO).coerceIn(12f * density, 26f * density)
        val halfFeather = featherPx * 0.5f
        val progressFrac = (sweepFlowX / totalFlowWidth).coerceIn(0f, 1f)
        val gradCenterFlow = -halfFeather + (totalFlowWidth + featherPx) * progressFrac
        val gradLeftFlow = gradCenterFlow - halfFeather
        val gradRightFlow = gradCenterFlow + halfFeather

        val nowNanos = System.nanoTime()
        val animatorsEnabled = CairnMotion.areAnimatorsEnabled(context)
        val shouldSnap = snapSpringOnNextDraw || !animatorsEnabled
        val rawDtSec = if (lastSpringTimeNanos > 0L) (nowNanos - lastSpringTimeNanos) / 1_000_000_000f else 0.016f
        val stepDtSec = when {
            rawDtSec > 0.12f -> 0.016f
            rawDtSec < 0.0005f -> 0f
            else -> rawDtSec.coerceAtMost(0.05f)
        }
        if (stepDtSec > 0f || lastSpringTimeNanos == 0L) {
            lastSpringTimeNanos = nowNanos
        }
        snapSpringOnNextDraw = false

        val omega = 2f / KaraokeLyricMath.SILK_SPRING_SMOOTH_TIME_SEC
        val springX = omega * stepDtSec
        val expFactor = if (stepDtSec > 0f) {
            1f / (1f + springX + 0.48f * springX * springX + 0.235f * springX * springX * springX)
        } else {
            1f
        }

        val savedColor = paint.color
        val savedBold = paint.isFakeBoldText
        val savedShader = paint.shader
        val savedAlign = paint.textAlign

        paint.textAlign = Paint.Align.LEFT
        paint.isFakeBoldText = false

        var anyStillSettling = false
        for (i in glyphClusters.indices) {
            val c = glyphClusters[i]
            val targetLift = KaraokeLyricMath.evaluateSilkWaveLift(
                sampleFlowX = c.flowCenter,
                wavefrontFlowX = wavefrontFlowX,
                waveHalfWidthPx = waveHalfWidthPx,
                activeLiftFactor = activeLiftFactor
            )

            val liftNorm: Float
            if (shouldSnap) {
                clusterLifts[i] = targetLift
                clusterVelocities[i] = 0f
                liftNorm = targetLift
            } else if (stepDtSec > 0f) {
                val cur = clusterLifts[i]
                val vel = clusterVelocities[i]
                val delta = cur - targetLift
                if (abs(delta) < SPRING_SETTLE_EPSILON && abs(vel) < SPRING_VELOCITY_EPSILON) {
                    clusterLifts[i] = targetLift
                    clusterVelocities[i] = 0f
                    liftNorm = targetLift
                } else {
                    val temp = (vel + omega * delta) * stepDtSec
                    val nextVel = (vel - omega * temp) * expFactor
                    val nextVal = (targetLift + (delta + temp) * expFactor).coerceIn(0f, 1.05f)
                    clusterLifts[i] = nextVal
                    clusterVelocities[i] = nextVel
                    liftNorm = nextVal
                    if (abs(nextVal - targetLift) >= SPRING_SETTLE_EPSILON || abs(nextVel) >= SPRING_VELOCITY_EPSILON) {
                        anyStillSettling = true
                    }
                }
            } else {
                liftNorm = clusterLifts[i]
                if (abs(liftNorm - targetLift) >= SPRING_SETTLE_EPSILON || abs(clusterVelocities[i]) >= SPRING_VELOCITY_EPSILON) {
                    anyStillSettling = true
                }
            }

            val liftOffsetPx = maxLiftPx * liftNorm
            val drawX = padLeft + c.leftX
            val drawY = padTop + c.baselineY - liftOffsetPx

            if (verbatimGradientEnabled) {
                when {
                    sweepFlowX <= 0f || c.flowLeft >= gradRightFlow -> {
                        paint.shader = null
                        paint.color = currentUnlitColor
                    }
                    sweepFlowX >= totalFlowWidth || c.flowRight <= gradLeftFlow -> {
                        paint.shader = null
                        paint.color = currentLitColor
                    }
                    else -> {
                        val shader = obtainSweepShader(currentLitColor, currentUnlitColor)
                        val localGradStart = drawX + (gradLeftFlow - c.flowLeft)
                        shaderMatrix.reset()
                        shaderMatrix.setScale(featherPx, 1f)
                        shaderMatrix.postTranslate(localGradStart, 0f)
                        shader.setLocalMatrix(shaderMatrix)
                        paint.color = Color.WHITE
                        paint.shader = shader
                    }
                }
                canvas.drawText(textStr, c.charStart, c.charEnd, drawX, drawY, paint)
            } else {
                paint.shader = null
                when {
                    sweepFlowX <= 0f || c.flowLeft >= sweepFlowX -> {
                        paint.color = currentUnlitColor
                        canvas.drawText(textStr, c.charStart, c.charEnd, drawX, drawY, paint)
                    }
                    sweepFlowX >= totalFlowWidth || c.flowRight <= sweepFlowX -> {
                        paint.color = currentLitColor
                        canvas.drawText(textStr, c.charStart, c.charEnd, drawX, drawY, paint)
                    }
                    else -> {
                        val splitX = (drawX + (sweepFlowX - c.flowLeft)).coerceIn(drawX, drawX + c.width)
                        val clipTop = padTop + c.lineTop - liftOffsetPx - 4f * density
                        val clipBottom = padTop + c.lineBottom - liftOffsetPx + 4f * density

                        canvas.save()
                        canvas.clipRect(0f, clipTop, splitX, clipBottom)
                        paint.color = currentLitColor
                        canvas.drawText(textStr, c.charStart, c.charEnd, drawX, drawY, paint)
                        canvas.restore()

                        canvas.save()
                        canvas.clipRect(splitX, clipTop, viewWidth, clipBottom)
                        paint.color = currentUnlitColor
                        canvas.drawText(textStr, c.charStart, c.charEnd, drawX, drawY, paint)
                        canvas.restore()
                    }
                }
            }
        }

        paint.shader = savedShader
        paint.color = savedColor
        paint.isFakeBoldText = savedBold
        paint.textAlign = savedAlign

        hasPendingSpringSettle = anyStillSettling
        if (anyStillSettling && isAttachedToWindow) {
            postInvalidateOnAnimation()
        }
    }

    /**
     * Fast whole-layout renderer used when Y-axis wave lift is disabled (or for RTL lines).
     * Supports both smooth horizontal gradient sweep and crisp hard-cut sweep.
     */
    private fun drawFlatVerbatimSweep(canvas: Canvas, textLayout: Layout) {
        val padLeft = compoundPaddingLeft.toFloat()
        val padTop = extendedPaddingTop.toFloat()
        val viewWidth = width.toFloat()
        val sweepFlowX = KaraokeLyricMath.computeSweepFlowX(flowWordTimings, totalFlowWidth, currentPositionMs)
        val featherPx = (textSize * SWEEP_GRADIENT_RATIO).coerceIn(12f * density, 26f * density)
        val halfFeather = featherPx * 0.5f

        val savedColor = paint.color
        val savedBold = paint.isFakeBoldText
        val savedShader = paint.shader
        paint.isFakeBoldText = false

        if (sweepFlowX <= 0f) {
            paint.shader = null
            paint.color = currentUnlitColor
            canvas.save()
            canvas.translate(padLeft, padTop)
            textLayout.draw(canvas)
            canvas.restore()
            paint.shader = savedShader
            paint.color = savedColor
            paint.isFakeBoldText = savedBold
            return
        }

        if (sweepFlowX >= totalFlowWidth) {
            paint.shader = null
            paint.color = currentLitColor
            canvas.save()
            canvas.translate(padLeft, padTop)
            textLayout.draw(canvas)
            canvas.restore()
            paint.shader = savedShader
            paint.color = savedColor
            paint.isFakeBoldText = savedBold
            return
        }

        if (verbatimGradientEnabled && canUseSilkWave) {
            val progressFrac = (sweepFlowX / totalFlowWidth).coerceIn(0f, 1f)
            val gradCenterFlow = -halfFeather + (totalFlowWidth + featherPx) * progressFrac
            val gradLeftFlow = gradCenterFlow - halfFeather
            val gradRightFlow = gradCenterFlow + halfFeather
            for (vLine in 0 until textLayout.lineCount) {
                val lineTop = padTop + textLayout.getLineTop(vLine)
                val lineBottom = padTop + textLayout.getLineBottom(vLine)
                val flowStart = lineFlowOffsets[vLine]
                val flowEnd = flowStart + (lineRights[vLine] - lineLefts[vLine])

                canvas.save()
                canvas.clipRect(0f, lineTop, viewWidth, lineBottom)
                canvas.translate(padLeft, padTop)
                when {
                    flowEnd <= gradLeftFlow -> {
                        paint.shader = null
                        paint.color = currentLitColor
                    }
                    flowStart >= gradRightFlow -> {
                        paint.shader = null
                        paint.color = currentUnlitColor
                    }
                    else -> {
                        val shader = obtainSweepShader(currentLitColor, currentUnlitColor)
                        val localGradStart = lineLefts[vLine] + (gradLeftFlow - flowStart)
                        shaderMatrix.reset()
                        shaderMatrix.setScale(featherPx, 1f)
                        shaderMatrix.postTranslate(localGradStart, 0f)
                        shader.setLocalMatrix(shaderMatrix)
                        paint.color = Color.WHITE
                        paint.shader = shader
                    }
                }
                textLayout.draw(canvas)
                canvas.restore()
            }
        } else {
            // Crisp hard-cut sweep
            paint.shader = null
            paint.color = currentUnlitColor
            canvas.save()
            canvas.translate(padLeft, padTop)
            textLayout.draw(canvas)
            canvas.restore()

            paint.color = currentLitColor
            for (vLine in 0 until textLayout.lineCount) {
                val flowStart = lineFlowOffsets[vLine]
                val flowWidth = lineRights[vLine] - lineLefts[vLine]
                val flowEnd = flowStart + flowWidth
                if (sweepFlowX <= flowStart) break
                val lineTop = padTop + textLayout.getLineTop(vLine)
                val lineBottom = padTop + textLayout.getLineBottom(vLine)
                val clipRight = if (sweepFlowX >= flowEnd) {
                    viewWidth
                } else {
                    (padLeft + lineLefts[vLine] + (sweepFlowX - flowStart)).coerceIn(0f, viewWidth)
                }
                if (clipRight > 0f) {
                    canvas.save()
                    canvas.clipRect(0f, lineTop, clipRight, lineBottom)
                    canvas.translate(padLeft, padTop)
                    textLayout.draw(canvas)
                    canvas.restore()
                }
                if (sweepFlowX < flowEnd) break
            }
        }

        paint.shader = savedShader
        paint.color = savedColor
        paint.isFakeBoldText = savedBold
    }

    private fun obtainSweepShader(@ColorInt litColor: Int, @ColorInt unlitColor: Int): LinearGradient {
        val existing = sweepShader
        if (existing != null && cachedShaderLitColor == litColor && cachedShaderUnlitColor == unlitColor) {
            return existing
        }
        cachedShaderLitColor = litColor
        cachedShaderUnlitColor = unlitColor
        return LinearGradient(
            0f,
            0f,
            1f,
            0f,
            litColor,
            unlitColor,
            Shader.TileMode.CLAMP
        ).also { sweepShader = it }
    }

    private fun drawInterludeDots(canvas: Canvas) {
        val activeAlpha = Color.alpha(activeColor).coerceAtLeast(1)
        val displayAlpha = Color.alpha(currentDisplayColor)
        if (displayAlpha <= 1) return

        val visibilityFactor = (displayAlpha.toFloat() / activeAlpha.toFloat()).coerceIn(0f, 1f)
        val dotRadius = (textSize * 0.21f).coerceIn(4f * density, 8f * density)
        val dotSpacing = dotRadius * 3.6f
        val firstCenterX = if (isCenteredGravity) {
            (width - dotSpacing * 2f) * 0.5f
        } else {
            compoundPaddingLeft.toFloat() + dotRadius * 1.4f
        }
        val centerY = height * 0.5f

        if (!isLineActive && isLinePreview) {
            dotPaint.color = currentDisplayColor
            for (i in 0 until INTERLUDE_DOT_COUNT) {
                canvas.drawCircle(firstCenterX + i * dotSpacing, centerY, dotRadius * 0.9f, dotPaint)
            }
            return
        }

        val dimDotColor = ColorUtils.setAlphaComponent(
            activeColor,
            (activeAlpha * 0.26f * visibilityFactor).toInt().coerceIn(0, 255)
        )
        val litDotColor = ColorUtils.setAlphaComponent(
            activeColor,
            (activeAlpha * visibilityFactor).toInt().coerceIn(0, 255)
        )
        val maxDotLift = if (karaokeLiftEnabled) (dotRadius * 0.50f).coerceIn(2f * density, 4f * density) else 0f

        for (i in 0 until INTERLUDE_DOT_COUNT) {
            val word = words.getOrNull(i)
            val progress = when {
                !isLineActive || word == null -> 0f
                currentPositionMs <= word.startMs -> 0f
                currentPositionMs >= word.endMs -> 1f
                else -> ((currentPositionMs - word.startMs).toFloat() / word.durationMs.coerceAtLeast(1L).toFloat())
                    .coerceIn(0f, 1f)
            }
            val smooth = KaraokeLyricMath.smootherstep(progress)
            val pulse = if (progress > 0f && progress < 1f) sin(progress * PI).toFloat() else 0f
            val dotY = centerY - maxDotLift * smooth
            dotPaint.color = ColorUtils.blendARGB(dimDotColor, litDotColor, progress)
            val radius = dotRadius * (0.86f + 0.16f * smooth + 0.04f * pulse)
            canvas.drawCircle(firstCenterX + i * dotSpacing, dotY, radius, dotPaint)
        }
    }

    private fun charOffsetToFlowX(
        textLayout: Layout,
        lefts: FloatArray,
        rights: FloatArray,
        offsets: FloatArray,
        charOffset: Int,
        isEnd: Boolean
    ): Float {
        val len = text?.length ?: 0
        if (len <= 0 || lefts.isEmpty() || charOffset <= 0) return 0f
        if (charOffset >= len) return offsets.last() + (rights.last() - lefts.last())

        val vLine = textLayout.getLineForOffset(charOffset).coerceIn(0, lefts.lastIndex)
        if (isEnd && vLine > 0 && charOffset == textLayout.getLineStart(vLine)) {
            val prev = vLine - 1
            return offsets[prev] + (rights[prev] - lefts[prev])
        }
        val x = textLayout.getPrimaryHorizontal(charOffset)
        return offsets[vLine] + (x - lefts[vLine]).coerceAtLeast(0f)
    }

    private fun trimTrailingWhitespaceEnd(text: String, start: Int, end: Int): Int {
        var cur = end
        while (cur > start) {
            val cp = Character.codePointBefore(text, cur)
            if (Character.isWhitespace(cp)) {
                cur -= Character.charCount(cp)
            } else {
                break
            }
        }
        return cur
    }

    private fun isAllWhitespace(text: String, start: Int, end: Int): Boolean {
        var i = start
        while (i < end) {
            val cp = Character.codePointAt(text, i)
            if (!Character.isWhitespace(cp)) return false
            i += Character.charCount(cp)
        }
        return true
    }

    private fun computeWordCharRanges(lineText: String, lineWords: List<LyricWord>): List<IntRange> {
        if (lineWords.isEmpty() || lineText.isEmpty()) return emptyList()
        val ranges = ArrayList<IntRange>(lineWords.size)
        var cursor = 0
        for (word in lineWords) {
            val w = word.text
            if (w.isEmpty()) {
                ranges.add(cursor until cursor)
                continue
            }
            val found = lineText.indexOf(w, startIndex = cursor)
            if (found >= 0) {
                val end = (found + w.length).coerceAtMost(lineText.length)
                ranges.add(found until end)
                cursor = end
            } else {
                val trimmed = w.trim()
                val fallbackIdx = if (trimmed.isNotEmpty()) lineText.indexOf(trimmed, startIndex = cursor) else -1
                if (fallbackIdx >= 0) {
                    val end = (fallbackIdx + trimmed.length).coerceAtMost(lineText.length)
                    ranges.add(fallbackIdx until end)
                    cursor = end
                } else {
                    val end = (cursor + w.length).coerceAtMost(lineText.length)
                    ranges.add(cursor until end)
                    cursor = end
                }
            }
        }
        return ranges
    }

    companion object {
        private const val INACTIVE_SCALE = 0.84f
        private const val INTERLUDE_DOT_COUNT = 3
        private const val INTERLUDE_MEASURE_TEXT = "•••"
        private const val STATE_TRANSITION_DURATION_MS = 300L
        private const val MAX_LIFT_TEXT_RATIO = 0.16f
        private const val SILK_WAVE_HALF_WIDTH_RATIO = 2.15f
        private const val SWEEP_GRADIENT_RATIO = 0.72f
        private const val LIFT_EPSILON = 0.005f
        private const val SPRING_SETTLE_EPSILON = 0.0025f
        private const val SPRING_VELOCITY_EPSILON = 0.015f
    }
}
