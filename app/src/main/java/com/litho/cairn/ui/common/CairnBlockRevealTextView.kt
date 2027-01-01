package com.litho.cairn.ui.common

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewTreeObserver
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import androidx.annotation.ColorInt
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.graphics.ColorUtils
import com.litho.cairn.R
import com.litho.cairn.theme.CairnPalette
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnThemeAware
import com.litho.cairn.theme.CairnTypography
import kotlin.math.max
import kotlin.math.min

/**
 * Editorial kinetic-typography TextView implementing Cairn's signature color-block expand & wipe
 * reveal:
 * - Phase 1 (0.00..0.42): opaque theme ribbon expands decisively left-to-right across tight glyph bounds.
 * - Micro-hold (0.42..0.46): underlying text swaps invisibly behind the solid ribbon.
 * - Phase 2 (0.46..1.00): ribbon whips off left-to-right, unveiling crisp text behind its trailing edge.
 *
 * Uses a 3-state machine (`IDLE` / `PENDING_ENTRANCE_HIDDEN` / `ANIMATING`) synchronized via
 * [ViewTreeObserver.OnPreDrawListener] so entrance animations never flash the text on Frame 0.
 * At rest (`IDLE`), delegates directly to [AppCompatTextView.onDraw] with zero overhead.
 */
class CairnBlockRevealTextView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = android.R.attr.textViewStyle
) : AppCompatTextView(context, attrs, defStyleAttr), CairnThemeAware {

    enum class BlockTone {
        /** Primary editorial ribbon for hero headlines and key figures. */
        ACCENT,
        /** Softer low-glare opaque ribbon for compact status readouts and secondary metrics. */
        SUBTLE
    }

    private enum class RevealState {
        IDLE,
        PENDING_ENTRANCE_HIDDEN,
        ANIMATING
    }

    private data class PendingEntrance(
        val tone: BlockTone,
        @param:ColorInt val blockColor: Int?,
        val startDelayMs: Long,
        val durationMs: Long
    )

    private val density = resources.displayMetrics.density
    private val enterInterpolator = PathInterpolator(0.22f, 1.0f, 0.36f, 1.0f)
    private val exitInterpolator = PathInterpolator(0.55f, 0.0f, 0.15f, 1.0f)

    private val blockPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val blockRect = RectF()
    private val inkBounds = Rect()
    private val fontMetrics = Paint.FontMetrics()

    private var revealState = RevealState.IDLE
    private var revealAnimator: ValueAnimator? = null
    private var revealProgress = 1f
    private var hideOldDuringExpand = false
    private var swappedAtMidpoint = true
    private var pendingNewText: CharSequence? = null
    private var activeTone: BlockTone = BlockTone.ACCENT
    private var customBlockColor: Int? = null
    private var blockSpanWidthPx = 0f
    private var cachedBlockTop = 0f
    private var cachedBlockBottom = 0f

    private var pendingEntrance: PendingEntrance? = null
    private var preDrawListener: ViewTreeObserver.OnPreDrawListener? = null
    private val entranceFallbackRunnable = Runnable {
        if (revealState == RevealState.PENDING_ENTRANCE_HIDDEN && isShown) {
            clearPendingEntrance()
            revealState = RevealState.IDLE
            invalidate()
        }
    }

    init {
        blockPaint.color = resolveBlockColor(BlockTone.ACCENT)
    }

    /**
     * Keeps the view cleanly blank while waiting for async data (e.g. SQLite stats) so placeholder
     * values never flash before [prepareEntranceReveal] runs. Includes a safety timeout fallback.
     */
    fun holdHiddenForEntrance(fallbackMs: Long = ENTRANCE_HOLD_TIMEOUT_MS) {
        if (!CairnMotion.areAnimatorsEnabled(context)) return
        cancelRevealInternal(commitPendingText = false)
        revealState = RevealState.PENDING_ENTRANCE_HIDDEN
        removeCallbacks(entranceFallbackRunnable)
        postDelayed(entranceFallbackRunnable, fallbackMs)
        invalidate()
    }

    /** Starts a held reveal after a transition, without replaying if the fallback already ran. */
    fun revealHeldEntrance(
        durationMs: Long,
        tone: BlockTone = BlockTone.ACCENT,
        startDelayMs: Long = 0L
    ) {
        if (revealState != RevealState.PENDING_ENTRANCE_HIDDEN || pendingEntrance != null) return
        prepareEntranceReveal(tone = tone, startDelayMs = startDelayMs, durationMs = durationMs)
    }

    /**
     * Arms a zero-flash entrance wipe synchronously before Frame 0, then starts on the exact
     * pre-draw frame once laid out and visible.
     */
    fun prepareEntranceReveal(
        targetText: CharSequence? = null,
        tone: BlockTone = BlockTone.ACCENT,
        @ColorInt blockColor: Int? = null,
        startDelayMs: Long = 80L,
        durationMs: Long = 440L
    ) {
        cancelRevealInternal(commitPendingText = false)
        if (targetText != null && text?.toString() != targetText.toString()) {
            text = targetText
        }
        val currentText = text
        if (currentText.isNullOrEmpty() || !CairnMotion.areAnimatorsEnabled(context)) {
            revealState = RevealState.IDLE
            invalidate()
            return
        }

        activeTone = tone
        customBlockColor = blockColor
        revealState = RevealState.PENDING_ENTRANCE_HIDDEN
        pendingEntrance = PendingEntrance(
            tone = tone,
            blockColor = blockColor,
            startDelayMs = startDelayMs,
            durationMs = durationMs
        )
        invalidate()

        if (isAttachedToWindow && isLaidOut && width > 0 && isShown) {
            triggerArmedEntrance()
        } else {
            attachPreDrawListener()
            scheduleEntranceFallback()
        }
    }

    /**
     * Backwards-compatible alias delegating to zero-flash [prepareEntranceReveal].
     */
    fun playEntranceReveal(
        tone: BlockTone = BlockTone.ACCENT,
        @ColorInt blockColor: Int? = null,
        startDelayMs: Long = 80L,
        durationMs: Long = 440L
    ) {
        prepareEntranceReveal(
            targetText = null,
            tone = tone,
            blockColor = blockColor,
            startDelayMs = startDelayMs,
            durationMs = durationMs
        )
    }

    /**
     * Swaps text using the left-to-right color-block expand & wipe reveal animation.
     */
    fun revealText(
        newText: CharSequence,
        tone: BlockTone = BlockTone.ACCENT,
        @ColorInt blockColor: Int? = null,
        startDelayMs: Long = 0L,
        durationMs: Long = 360L,
        forceReplay: Boolean = false
    ) {
        val currentStr = text?.toString().orEmpty()
        val nextStr = newText.toString()
        val wasHiddenPending = revealState == RevealState.PENDING_ENTRANCE_HIDDEN
        if (!forceReplay && !wasHiddenPending && currentStr == nextStr && revealState == RevealState.IDLE) {
            return
        }

        if (wasHiddenPending) {
            prepareEntranceReveal(
                targetText = newText,
                tone = tone,
                blockColor = blockColor,
                startDelayMs = startDelayMs,
                durationMs = durationMs
            )
            return
        }

        if (!isLaidOut || width <= 0 || !CairnMotion.areAnimatorsEnabled(context)) {
            setTextImmediate(newText)
            return
        }

        CairnTypography.applyToTextView(this)
        val oldWidth = measureCurrentRenderedWidth(currentStr)
        val newWidth = measureTargetWidth(nextStr)
        computeVerticalBounds(oldStr = currentStr, newStr = nextStr)
        startAnimation(
            targetText = newText,
            spanWidthPx = max(oldWidth, newWidth),
            hideOld = false,
            tone = tone,
            blockColor = blockColor,
            startDelayMs = startDelayMs,
            durationMs = durationMs
        )
    }

    fun setTextImmediate(newText: CharSequence) {
        cancelRevealInternal(commitPendingText = false)
        text = newText
        revealState = RevealState.IDLE
        invalidate()
    }

    fun cancelReveal() {
        cancelRevealInternal(commitPendingText = true)
        invalidate()
    }

    private fun cancelRevealInternal(commitPendingText: Boolean) {
        clearPendingEntrance()
        revealAnimator?.cancel()
        revealAnimator = null
        if (commitPendingText && revealState == RevealState.ANIMATING && !swappedAtMidpoint && pendingNewText != null) {
            text = pendingNewText
        }
        revealState = RevealState.IDLE
        revealProgress = 1f
        pendingNewText = null
        swappedAtMidpoint = true
        hideOldDuringExpand = false
    }

    private fun attachPreDrawListener() {
        detachPreDrawListener()
        val listener = ViewTreeObserver.OnPreDrawListener {
            if (revealState != RevealState.PENDING_ENTRANCE_HIDDEN || pendingEntrance == null) {
                detachPreDrawListener()
                return@OnPreDrawListener true
            }
            if (isAttachedToWindow && width > 0 && isShown) {
                triggerArmedEntrance()
            }
            true
        }
        preDrawListener = listener
        viewTreeObserver.addOnPreDrawListener(listener)
    }

    private fun detachPreDrawListener() {
        val listener = preDrawListener ?: return
        preDrawListener = null
        if (viewTreeObserver.isAlive) {
            viewTreeObserver.removeOnPreDrawListener(listener)
        }
    }

    private fun clearPendingEntrance() {
        pendingEntrance = null
        detachPreDrawListener()
        removeCallbacks(entranceFallbackRunnable)
    }

    private fun scheduleEntranceFallback() {
        removeCallbacks(entranceFallbackRunnable)
        postDelayed(entranceFallbackRunnable, ENTRANCE_FALLBACK_TIMEOUT_MS)
    }

    private fun triggerArmedEntrance() {
        val config = pendingEntrance ?: return
        clearPendingEntrance()
        val currentText = text
        if (currentText.isNullOrEmpty() || !isAttachedToWindow || width <= 0) {
            revealState = RevealState.IDLE
            invalidate()
            return
        }
        // Ensure typography is already applied before measuring tight glyph ink bounds.
        CairnTypography.applyToTextView(this)
        val currentStr = currentText.toString()
        val spanW = measureCurrentRenderedWidth(currentStr)
        computeVerticalBounds(oldStr = currentStr, newStr = currentStr)
        startAnimation(
            targetText = currentText,
            spanWidthPx = spanW,
            hideOld = true,
            tone = config.tone,
            blockColor = config.blockColor,
            startDelayMs = config.startDelayMs,
            durationMs = config.durationMs
        )
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible && revealState == RevealState.PENDING_ENTRANCE_HIDDEN && pendingEntrance != null) {
            if (isAttachedToWindow && isLaidOut && width > 0) {
                triggerArmedEntrance()
            } else {
                attachPreDrawListener()
                scheduleEntranceFallback()
            }
        }
    }

    private fun startAnimation(
        targetText: CharSequence,
        spanWidthPx: Float,
        hideOld: Boolean,
        tone: BlockTone,
        @ColorInt blockColor: Int?,
        startDelayMs: Long,
        durationMs: Long
    ) {
        revealAnimator?.cancel()
        revealAnimator = null

        blockSpanWidthPx = max(spanWidthPx, 12f * density)
        pendingNewText = targetText
        swappedAtMidpoint = false
        hideOldDuringExpand = hideOld
        activeTone = tone
        customBlockColor = blockColor
        blockPaint.color = blockColor ?: resolveBlockColor(tone)
        revealState = RevealState.ANIMATING
        revealProgress = 0f

        var cancelled = false
        revealAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            this.startDelay = startDelayMs
            this.duration = durationMs
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                val p = anim.animatedValue as Float
                revealProgress = p
                if (p >= EXPAND_END && !swappedAtMidpoint) {
                    swappedAtMidpoint = true
                    pendingNewText?.let { next ->
                        if (text?.toString() != next.toString()) {
                            text = next
                        }
                    }
                }
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (cancelled) return
                    if (!swappedAtMidpoint && pendingNewText != null) {
                        text = pendingNewText
                    }
                    revealState = RevealState.IDLE
                    revealProgress = 1f
                    pendingNewText = null
                    hideOldDuringExpand = false
                    invalidate()
                }
            })
            start()
        }
        invalidate()
    }

    override fun onCairnThemeChanged(from: CairnPalette, to: CairnPalette) {
        if (customBlockColor == null) {
            blockPaint.color = resolveBlockColor(activeTone)
            if (revealState == RevealState.ANIMATING) invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        when (revealState) {
            RevealState.IDLE -> {
                super.onDraw(canvas)
                return
            }

            RevealState.PENDING_ENTRANCE_HIDDEN -> {
                // Intentionally blank prior to first pre-draw sweep to guarantee zero launch flash.
                return
            }

            RevealState.ANIMATING -> Unit
        }

        val contentLeft = paddingLeft.toFloat()
        val contentRight = (width - paddingRight).toFloat()
        val contentW = (contentRight - contentLeft).coerceAtLeast(1f)
        val spanW = min(blockSpanWidthPx, contentW)

        val hGravity = Gravity.getAbsoluteGravity(gravity, layoutDirection) and Gravity.HORIZONTAL_GRAVITY_MASK
        val originX = when (hGravity) {
            Gravity.CENTER_HORIZONTAL -> contentLeft + (contentW - spanW) * 0.5f
            Gravity.RIGHT -> contentRight - spanW
            else -> contentLeft
        }

        val overhangX = 2f * density
        val blockStart = (originX - overhangX).coerceAtLeast(0f)
        val blockEnd = (originX + spanW + overhangX).coerceAtMost(width.toFloat())
        val sweepSpan = (blockEnd - blockStart).coerceAtLeast(1f)
        val cornerPx = if (currentTextSizeSp() >= 18f) 2f * density else 1f * density

        val blockTop = cachedBlockTop
        val blockBottom = cachedBlockBottom

        when {
            revealProgress < EXPAND_END -> {
                val phase = (revealProgress / EXPAND_END).coerceIn(0f, 1f)
                val eased = enterInterpolator.getInterpolation(phase)
                val blockRight = blockStart + sweepSpan * eased

                if (!hideOldDuringExpand) {
                    canvas.save()
                    canvas.clipRect(blockRight, 0f, width.toFloat(), height.toFloat())
                    super.onDraw(canvas)
                    canvas.restore()
                }

                if (blockRight > blockStart + 0.5f) {
                    blockRect.set(blockStart, blockTop, blockRight, blockBottom)
                    canvas.drawRoundRect(blockRect, cornerPx, cornerPx, blockPaint)
                }
            }

            revealProgress < WIPE_START -> {
                // Micro-hold beat: solid ribbon cleanly covers text while new layout settles.
                blockRect.set(blockStart, blockTop, blockEnd, blockBottom)
                canvas.drawRoundRect(blockRect, cornerPx, cornerPx, blockPaint)
            }

            else -> {
                val phase = ((revealProgress - WIPE_START) / (1f - WIPE_START)).coerceIn(0f, 1f)
                val eased = exitInterpolator.getInterpolation(phase)
                val blockLeft = blockStart + sweepSpan * eased

                // Reveal new text strictly behind the retreating left edge of the ribbon.
                canvas.save()
                canvas.clipRect(0f, 0f, blockLeft, height.toFloat())
                super.onDraw(canvas)
                canvas.restore()

                if (blockEnd > blockLeft + 0.5f) {
                    blockRect.set(blockLeft, blockTop, blockEnd, blockBottom)
                    canvas.drawRoundRect(blockRect, cornerPx, cornerPx, blockPaint)
                }
            }
        }
    }

    /**
     * Computes tight optical vertical bounds from the baseline + actual glyph ink union of
     * [oldStr] and [newStr], immune to Android line-box font padding bloat.
     */
    private fun computeVerticalBounds(oldStr: String, newStr: String) {
        val textLayout = layout
        val lineCount = textLayout?.lineCount ?: 0
        if (textLayout == null || lineCount <= 0) {
            cachedBlockTop = paddingTop.toFloat()
            cachedBlockBottom = (height - paddingBottom).toFloat().coerceAtLeast(cachedBlockTop + 2f)
            return
        }

        paint.getFontMetrics(fontMetrics)
        val em = paint.textSize.coerceAtLeast(1f)

        var rawTop = Float.POSITIVE_INFINITY
        var rawBottom = Float.NEGATIVE_INFINITY
        fun accumulate(str: String) {
            if (str.isEmpty()) return
            paint.getTextBounds(str, 0, str.length, inkBounds)
            if (inkBounds.height() > 0) {
                rawTop = min(rawTop, inkBounds.top.toFloat())
                rawBottom = max(rawBottom, inkBounds.bottom.toFloat())
            }
        }
        accumulate(oldStr)
        accumulate(newStr)

        val relTop = if (rawTop.isFinite()) {
            min(rawTop, -0.74f * em).coerceAtLeast(fontMetrics.ascent)
        } else {
            (-0.82f * em).coerceAtLeast(fontMetrics.ascent)
        }
        val relBottom = if (rawBottom.isFinite()) {
            max(rawBottom, 0.08f * em).coerceAtMost(fontMetrics.descent)
        } else {
            (0.14f * em).coerceAtMost(fontMetrics.descent)
        }

        val padV = (0.06f * em).coerceIn(1f * density, 2.5f * density)
        val firstBaseline = (extendedPaddingTop + textLayout.getLineBaseline(0)).toFloat()
        val lastBaseline = (extendedPaddingTop + textLayout.getLineBaseline(lineCount - 1)).toFloat()

        cachedBlockTop = (firstBaseline + relTop - padV).coerceAtLeast(0f)
        cachedBlockBottom = (lastBaseline + relBottom + padV)
            .coerceAtMost(height.toFloat())
            .coerceAtLeast(cachedBlockTop + 2f)
    }

    private fun measureCurrentRenderedWidth(str: String): Float {
        val textLayout = layout
        if (textLayout != null && textLayout.lineCount > 0) {
            var maxLineW = 0f
            for (i in 0 until textLayout.lineCount) {
                maxLineW = max(maxLineW, textLayout.getLineWidth(i))
            }
            if (maxLineW > 0f) return maxLineW
        }
        return measureTargetWidth(str)
    }

    private fun measureTargetWidth(str: String): Float {
        if (str.isEmpty()) return 0f
        return paint.measureText(str)
    }

    @ColorInt
    private fun resolveBlockColor(tone: BlockTone): Int {
        val primary = CairnTheme.color(context, R.color.cairn_primary)
        val bg = CairnTheme.color(context, R.color.cairn_background)
        val surface = CairnTheme.color(context, R.color.cairn_surface)
        val isDark = ColorUtils.calculateLuminance(bg) < 0.5
        return when (tone) {
            BlockTone.ACCENT -> if (isDark) {
                ColorUtils.blendARGB(primary, bg, 0.18f)
            } else {
                primary
            }

            BlockTone.SUBTLE -> if (isDark) {
                ColorUtils.blendARGB(primary, bg, 0.38f)
            } else {
                ColorUtils.blendARGB(primary, surface, 0.22f)
            }
        }
    }

    private fun currentTextSizeSp(): Float {
        val dm = resources.displayMetrics
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            TypedValue.deriveDimension(TypedValue.COMPLEX_UNIT_SP, textSize, dm)
        } else {
            val scale = (dm.density * resources.configuration.fontScale).coerceAtLeast(0.5f)
            textSize / scale
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        cancelRevealInternal(commitPendingText = true)
    }

    companion object {
        private const val EXPAND_END = 0.42f
        private const val WIPE_START = 0.46f
        private const val ENTRANCE_FALLBACK_TIMEOUT_MS = 1200L
        private const val ENTRANCE_HOLD_TIMEOUT_MS = 1500L
    }
}
