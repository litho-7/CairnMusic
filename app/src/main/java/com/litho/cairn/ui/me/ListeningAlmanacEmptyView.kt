package com.litho.cairn.ui.me

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils
import com.litho.cairn.theme.CairnPalette
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnThemeAware
import com.litho.cairn.theme.Role
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Quiet geometric frontispiece mark for the empty listening chronicle state.
 *
 * Echoes Cairn's concentric acoustic groove & stylus arc visual language at miniature scale.
 */
class ListeningAlmanacEmptyView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr), CairnThemeAware {

    private val density = resources.displayMetrics.density
    private val arcRect = RectF()

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val datumPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 0.75f * density
    }
    private val spindlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.25f * density
    }
    private val accentArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    @ColorInt private var primaryColor = 0
    @ColorInt private var secondaryColor = 0
    @ColorInt private var dividerColor = 0
    private var isDark = false

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        applyPalette(CairnTheme.palette(context))
    }

    override fun onCairnThemeChanged(from: CairnPalette, to: CairnPalette) {
        applyPalette(to)
        invalidate()
    }

    private fun applyPalette(palette: CairnPalette) {
        primaryColor = palette[Role.PRIMARY]
        secondaryColor = palette[Role.SECONDARY]
        dividerColor = palette[Role.DIVIDER]
        isDark = ColorUtils.calculateLuminance(palette[Role.BACKGROUND]) < 0.5
    }

    override fun onDraw(canvas: Canvas) {
        val availW = (width - paddingLeft - paddingRight).toFloat()
        val availH = (height - paddingTop - paddingBottom).toFloat()
        val size = min(availW, availH)
        if (size <= 0f) return

        val cx = paddingLeft + availW * 0.5f
        val cy = paddingTop + availH * 0.5f
        val outerR = size * 0.44f
        val midR = size * 0.30f
        val innerR = size * 0.14f

        val ringTint = ColorUtils.blendARGB(dividerColor, primaryColor, if (isDark) 0.28f else 0.22f)
        ringPaint.color = ColorUtils.setAlphaComponent(ringTint, if (isDark) 0x70 else 0x85)
        canvas.drawCircle(cx, cy, outerR, ringPaint)

        ringPaint.color = ColorUtils.setAlphaComponent(ringTint, if (isDark) 0x99 else 0xB0)
        canvas.drawCircle(cx, cy, midR, ringPaint)

        // Subtle horizontal registration ticks outside the outer ring.
        val tickAlpha = ((Color.alpha(dividerColor) * (if (isDark) 0xB0 else 0xCC)) / 255)
        datumPaint.color = ColorUtils.setAlphaComponent(dividerColor, tickAlpha)
        val tickSpan = 4f * density
        canvas.drawLine(cx - outerR - tickSpan, cy, cx - outerR + 1f * density, cy, datumPaint)
        canvas.drawLine(cx + outerR - 1f * density, cy, cx + outerR + tickSpan, cy, datumPaint)

        // Center spindle ring.
        spindlePaint.color = ColorUtils.setAlphaComponent(primaryColor, if (isDark) 0xC8 else 0xB8)
        canvas.drawCircle(cx, cy, innerR, spindlePaint)

        // Quiet secondary stylus arc and leading dot on the middle ring.
        arcRect.set(cx - midR, cy - midR, cx + midR, cy + midR)
        accentArcPaint.color = ColorUtils.setAlphaComponent(secondaryColor, if (isDark) 0xCC else 0xB8)
        canvas.drawArc(arcRect, ARC_START_DEG, ARC_SWEEP_DEG, false, accentArcPaint)

        val tipRad = Math.toRadians((ARC_START_DEG + ARC_SWEEP_DEG).toDouble())
        val tipX = cx + (midR * cos(tipRad)).toFloat()
        val tipY = cy + (midR * sin(tipRad)).toFloat()
        dotPaint.color = secondaryColor
        canvas.drawCircle(tipX, tipY, 2f * density, dotPaint)
    }

    companion object {
        private const val ARC_START_DEG = 212f
        private const val ARC_SWEEP_DEG = 56f
    }
}
