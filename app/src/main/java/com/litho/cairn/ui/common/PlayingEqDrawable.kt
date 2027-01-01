package com.litho.cairn.ui.common

import android.animation.ValueAnimator
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.view.animation.LinearInterpolator
import kotlin.math.PI
import kotlin.math.sin

/**
 * Lightweight 5-bar animated equalizer icon matching Material's ic_graphic_eq geometry.
 * Automatically honors MaterialButton iconTint via Drawable tint APIs.
 */
class PlayingEqDrawable : Drawable(), Animatable {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val barRect = RectF()
    private var tintList: ColorStateList? = null
    private var tintColor: Int = Color.WHITE
    private var alphaValue: Int = 255
    private var phase: Float = 0f

    // Normalized bar X centers and min/max heights in a 24x24 viewport.
    private val barCentersX = floatArrayOf(4f, 8f, 12f, 16f, 20f)
    private val barMinH = floatArrayOf(4f, 6f, 8f, 6f, 4f)
    private val barMaxH = floatArrayOf(12f, 18f, 20f, 16f, 12f)
    private val barPhaseOffset = floatArrayOf(0.0f, 1.3f, 2.6f, 0.7f, 2.1f)
    private val barSpeedMult = floatArrayOf(1f, 2f, 1f, 2f, 1f)

    private val animator = ValueAnimator.ofFloat(0f, (2.0 * PI).toFloat()).apply {
        duration = 1200L
        repeatCount = ValueAnimator.INFINITE
        repeatMode = ValueAnimator.RESTART
        interpolator = LinearInterpolator()
        addUpdateListener {
            phase = it.animatedValue as Float
            invalidateSelf()
        }
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return
        val scaleX = b.width() / VIEWPORT
        val scaleY = b.height() / VIEWPORT
        val halfW = (BAR_WIDTH * 0.5f) * scaleX
        val radius = (0.8f * minOf(scaleX, scaleY))
        val centerY = b.top + b.height() * 0.5f

        paint.color = tintColor
        paint.alpha = alphaValue

        for (i in barCentersX.indices) {
            val wave = if (animator.isRunning) {
                0.5f + 0.5f * sin((phase * barSpeedMult[i] + barPhaseOffset[i]).toDouble()).toFloat()
            } else {
                STATIC_FRACTIONS[i]
            }
            val heightUnits = barMinH[i] + (barMaxH[i] - barMinH[i]) * wave
            val halfH = (heightUnits * 0.5f) * scaleY
            val cx = b.left + barCentersX[i] * scaleX
            barRect.set(cx - halfW, centerY - halfH, cx + halfW, centerY + halfH)
            canvas.drawRoundRect(barRect, radius, radius, paint)
        }
    }

    override fun start() {
        if (!animator.isStarted) {
            animator.start()
        } else if (animator.isPaused) {
            animator.resume()
        }
    }

    override fun stop() {
        if (animator.isStarted) {
            animator.cancel()
        }
    }

    override fun isRunning(): Boolean = animator.isRunning

    override fun setVisible(visible: Boolean, restart: Boolean): Boolean {
        val changed = super.setVisible(visible, restart)
        if (!visible) stop()
        return changed
    }

    override fun setAlpha(alpha: Int) {
        if (alphaValue != alpha) {
            alphaValue = alpha
            invalidateSelf()
        }
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
        invalidateSelf()
    }

    override fun setTint(tintColor: Int) {
        tintList = ColorStateList.valueOf(tintColor)
        this.tintColor = tintColor
        invalidateSelf()
    }

    override fun setTintList(tint: ColorStateList?) {
        tintList = tint
        updateTintColor(state)
    }

    override fun setTintMode(tintMode: PorterDuff.Mode?) = Unit

    override fun isStateful(): Boolean = tintList?.isStateful == true

    override fun onStateChange(state: IntArray): Boolean = updateTintColor(state)

    private fun updateTintColor(state: IntArray): Boolean {
        val next = tintList?.getColorForState(state, tintList?.defaultColor ?: Color.WHITE) ?: Color.WHITE
        if (next != tintColor) {
            tintColor = next
            invalidateSelf()
            return true
        }
        return false
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    override fun getIntrinsicWidth(): Int = -1

    override fun getIntrinsicHeight(): Int = -1

    private companion object {
        const val VIEWPORT = 24f
        const val BAR_WIDTH = 2f
        val STATIC_FRACTIONS = floatArrayOf(0.25f, 0.65f, 0.9f, 0.65f, 0.25f)
    }
}
