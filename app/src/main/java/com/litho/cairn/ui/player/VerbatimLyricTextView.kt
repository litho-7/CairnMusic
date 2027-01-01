package com.litho.cairn.ui.player

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import androidx.annotation.ColorInt
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.graphics.ColorUtils
import com.litho.cairn.lyrics.LyricWord
import com.litho.cairn.theme.CairnTypography
import com.litho.cairn.ui.common.CairnMotion

/**
 * Lyric line view supporting:
 * 1. Reflow-free smooth color, bold, and scale transitions between inactive (gray) and active states.
 * 2. Continuous word-by-word (karaoke) sweep highlighting across multi-line wrapped text.
 */
class VerbatimLyricTextView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : AppCompatTextView(context, attrs, defStyleAttr) {

    private val argbEvaluator = ArgbEvaluator()
    private var stateAnimator: ValueAnimator? = null

    private var inactiveColor: Int = currentTextColor
    private var activeColor: Int = currentTextColor
    private var currentDisplayColor: Int = currentTextColor
    private var currentScale = INACTIVE_SCALE

    private var isLineActive = false
    private var isLinePreview = false
    private var isInterludeMode = false
    private var words: List<LyricWord> = emptyList()
    private var wordCharRanges: List<IntRange> = emptyList()
    private var currentPositionMs: Long = 0L
    private var lastDrawnCharProgress: Float = -1f
    private var isCenteredGravity = false

    private val density = resources.displayMetrics.density
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private var appliedFontMode: CairnTypography.FontMode? = null

    init {
        refreshTypography()
    }

    fun refreshTypography() {
        val currentMode = CairnTypography.mode
        val target = CairnTypography.lyricPrimary(context)
        if (appliedFontMode != currentMode || typeface !== target) {
            appliedFontMode = currentMode
            typeface = target
            paint.isFakeBoldText = shouldUseFakeBold() && isLineActive && words.isEmpty() && !isInterludeMode
            lastDrawnCharProgress = -1f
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
        isInterlude: Boolean = false
    ) {
        refreshTypography()
        val effectiveText = if (isInterlude) INTERLUDE_MEASURE_TEXT else lineText
        val textChanged = text?.toString() != effectiveText
        if (textChanged) {
            text = effectiveText
        }
        if (gravity != textGravity) {
            gravity = textGravity
        }
        isCenteredGravity = (textGravity and Gravity.HORIZONTAL_GRAVITY_MASK) == Gravity.CENTER_HORIZONTAL

        val targetPx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            layoutTextSizeSp,
            resources.displayMetrics
        )
        if (kotlin.math.abs(textSize - targetPx) > 0.5f) {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, layoutTextSizeSp)
        }

        isInterludeMode = isInterlude
        words = lineWords
        wordCharRanges = if (isInterlude) {
            emptyList()
        } else if (textChanged || wordCharRanges.size != lineWords.size) {
            computeWordCharRanges(effectiveText, lineWords)
        } else {
            wordCharRanges
        }

        activeColor = targetActiveColor
        inactiveColor = targetInactiveColor
        val targetColor = when {
            isActive -> targetActiveColor
            isPreview -> targetPreviewColor
            else -> targetInactiveColor
        }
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
        lastDrawnCharProgress = -1f

        if (animateTransition && (activeChanged || currentDisplayColor != targetColor || kotlin.math.abs(currentScale - targetScale) > 0.005f)) {
            startStateTransition(targetColor, targetScale)
        } else {
            stateAnimator?.cancel()
            stateAnimator = null
            currentDisplayColor = targetColor
            currentScale = targetScale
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
        if (!isLineActive || words.isEmpty()) return

        val firstStart = words.first().startMs
        val lastEnd = words.last().endMs
        if ((prevPositionMs <= firstStart && positionMs <= firstStart) ||
            (prevPositionMs >= lastEnd && positionMs >= lastEnd)
        ) {
            return
        }

        if (!isInterludeMode) {
            val nextProgress = computeCharProgress(positionMs)
            val totalLen = (text?.length ?: 0).toFloat()
            val atBoundary = nextProgress <= 0f || nextProgress >= totalLen
            if (!atBoundary &&
                lastDrawnCharProgress >= 0f &&
                kotlin.math.abs(nextProgress - lastDrawnCharProgress) < MIN_CHAR_PROGRESS_DELTA
            ) {
                return
            }
            if (lastDrawnCharProgress == nextProgress) return
        }
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        lastDrawnCharProgress = -1f
        updatePivot()
    }

    private fun updatePivot() {
        pivotX = if (isCenteredGravity) width * 0.5f else paddingLeft.toFloat()
        pivotY = height * 0.5f
    }

    private fun startStateTransition(@ColorInt targetColor: Int, targetScale: Float) {
        stateAnimator?.cancel()
        val fromColor = currentDisplayColor
        val fromScale = currentScale
        if (fromColor == targetColor && kotlin.math.abs(fromScale - targetScale) < 0.005f) {
            setTextColor(targetColor)
            scaleX = targetScale
            scaleY = targetScale
            return
        }
        if (!CairnMotion.areAnimatorsEnabled(context)) {
            stateAnimator = null
            currentDisplayColor = targetColor
            currentScale = targetScale
            setTextColor(targetColor)
            scaleX = targetScale
            scaleY = targetScale
            invalidate()
            return
        }
        stateAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 280L
            interpolator = CairnMotion.standardInterpolator
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                val blended = argbEvaluator.evaluate(f, fromColor, targetColor) as Int
                val s = fromScale + (targetScale - fromScale) * f
                currentDisplayColor = blended
                currentScale = s
                setTextColor(blended)
                scaleX = s
                scaleY = s
                invalidate()
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        stateAnimator?.cancel()
        stateAnimator = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        if (isInterludeMode) {
            drawInterludeDots(canvas)
            return
        }
        val textLayout = layout
        if (!isLineActive || words.isEmpty() || textLayout == null || wordCharRanges.isEmpty()) {
            super.onDraw(canvas)
            return
        }

        val charProgress = computeCharProgress(currentPositionMs)
        lastDrawnCharProgress = charProgress
        val padLeft = compoundPaddingLeft.toFloat()
        val padTop = extendedPaddingTop.toFloat()
        val totalLen = (text?.length ?: 0).toFloat()

        val useFakeBold = shouldUseFakeBold()
        val prevBold = paint.isFakeBoldText
        if (charProgress >= totalLen && totalLen > 0f) {
            paint.isFakeBoldText = useFakeBold
            paint.color = currentDisplayColor
            canvas.save()
            canvas.translate(padLeft, padTop)
            textLayout.draw(canvas)
            canvas.restore()
            paint.isFakeBoldText = prevBold
            return
        }

        // Base pass: un-sung portion in inactive gray color (regular weight)
        paint.isFakeBoldText = false
        paint.color = inactiveColor
        canvas.save()
        canvas.translate(padLeft, padTop)
        textLayout.draw(canvas)
        canvas.restore()

        if (charProgress <= 0f) {
            paint.isFakeBoldText = prevBold
            return
        }

        // Foreground pass: batch fully sung lines into one clip rect, clip only the active line horizontally
        paint.isFakeBoldText = useFakeBold
        paint.color = currentDisplayColor
        var completedTop = -1f
        var completedBottom = -1f
        var partialLineIdx = -1
        for (lineIdx in 0 until textLayout.lineCount) {
            val lineStart = textLayout.getLineStart(lineIdx)
            val lineEnd = textLayout.getLineEnd(lineIdx)
            if (charProgress <= lineStart) break

            val lineTop = padTop + textLayout.getLineTop(lineIdx)
            val lineBottom = padTop + textLayout.getLineBottom(lineIdx)
            if (charProgress >= lineEnd) {
                if (completedTop < 0f) completedTop = lineTop
                completedBottom = lineBottom
            } else {
                partialLineIdx = lineIdx
                break
            }
        }

        val viewWidth = width.toFloat()
        if (completedTop >= 0f && completedBottom > completedTop && viewWidth > 0f) {
            canvas.save()
            canvas.clipRect(0f, completedTop, viewWidth, completedBottom)
            canvas.translate(padLeft, padTop)
            textLayout.draw(canvas)
            canvas.restore()
        }

        if (partialLineIdx >= 0) {
            val lineStart = textLayout.getLineStart(partialLineIdx)
            val lineEnd = textLayout.getLineEnd(partialLineIdx)
            val lineTop = padTop + textLayout.getLineTop(partialLineIdx)
            val lineBottom = padTop + textLayout.getLineBottom(partialLineIdx)
            val floorIdx = charProgress.toInt().coerceIn(lineStart, (lineEnd - 1).coerceAtLeast(lineStart))
            val ceilIdx = (floorIdx + 1).coerceIn(lineStart, lineEnd)
            val frac = (charProgress - floorIdx).coerceIn(0f, 1f)
            val x0 = textLayout.getPrimaryHorizontal(floorIdx)
            val x1 = if (ceilIdx > floorIdx && ceilIdx < lineEnd) {
                textLayout.getPrimaryHorizontal(ceilIdx)
            } else {
                textLayout.getLineRight(partialLineIdx)
            }
            val clipRight = (padLeft + x0 + (x1 - x0) * frac).coerceIn(0f, viewWidth)
            if (clipRight > 0f) {
                canvas.save()
                canvas.clipRect(0f, lineTop, clipRight, lineBottom)
                canvas.translate(padLeft, padTop)
                textLayout.draw(canvas)
                canvas.restore()
            }
        }
        paint.isFakeBoldText = prevBold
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

        for (i in 0 until INTERLUDE_DOT_COUNT) {
            val word = words.getOrNull(i)
            val progress = when {
                !isLineActive || word == null -> 0f
                currentPositionMs <= word.startMs -> 0f
                currentPositionMs >= word.endMs -> 1f
                else -> ((currentPositionMs - word.startMs).toFloat() / word.durationMs.coerceAtLeast(1L).toFloat())
                    .coerceIn(0f, 1f)
            }
            dotPaint.color = ColorUtils.blendARGB(dimDotColor, litDotColor, progress)
            val radius = dotRadius * (0.86f + 0.18f * progress)
            canvas.drawCircle(firstCenterX + i * dotSpacing, centerY, radius, dotPaint)
        }
    }

    private fun computeCharProgress(positionMs: Long): Float {
        if (words.isEmpty() || wordCharRanges.isEmpty()) return 0f
        if (positionMs < words.first().startMs) return 0f
        if (positionMs >= words.last().endMs) return text?.length?.toFloat() ?: 0f

        for (i in words.indices) {
            val word = words[i]
            val range = wordCharRanges.getOrNull(i) ?: continue
            if (positionMs < word.startMs) {
                return range.first.toFloat()
            }
            if (positionMs < word.endMs) {
                val frac = (positionMs - word.startMs).toFloat() / word.durationMs.coerceAtLeast(1L).toFloat()
                val len = (range.last - range.first + 1).coerceAtLeast(0)
                return range.first + len * frac.coerceIn(0f, 1f)
            }
        }
        return text?.length?.toFloat() ?: 0f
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
        private const val MIN_CHAR_PROGRESS_DELTA = 0.008f
    }
}
