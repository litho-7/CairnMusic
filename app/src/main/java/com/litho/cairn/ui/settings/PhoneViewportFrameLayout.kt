package com.litho.cairn.ui.settings

import android.content.Context
import android.graphics.Outline
import android.util.AttributeSet
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import androidx.interpolator.view.animation.FastOutSlowInInterpolator

/**
 * Rounded clipping viewport that measures its single camera container at a fixed logical phone
 * resolution (360dp x 640dp) and smoothly scales/pans ONLY that container so child screen
 * crossfades never collide with camera animations.
 */
class PhoneViewportFrameLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    private val virtualWidthPx = (VIRTUAL_WIDTH_DP * resources.displayMetrics.density).toInt()
    private val virtualHeightPx = (VIRTUAL_HEIGHT_DP * resources.displayMetrics.density).toInt()
    private val zoomInterpolator = FastOutSlowInInterpolator()

    private var currentZoom = 1f
    private var currentFocusXdp = VIRTUAL_WIDTH_DP / 2f
    private var currentFocusYdp = VIRTUAL_HEIGHT_DP / 2f
    private var lastWidth = 0
    private var lastHeight = 0
    private val screenCornerRadiusPx = 10f * resources.displayMetrics.density

    init {
        clipChildren = true
        clipToPadding = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, screenCornerRadiusPx)
            }
        }
        clipToOutline = true
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val childWidthSpec = MeasureSpec.makeMeasureSpec(virtualWidthPx, MeasureSpec.EXACTLY)
        val childHeightSpec = MeasureSpec.makeMeasureSpec(virtualHeightPx, MeasureSpec.EXACTLY)
        for (i in 0 until childCount) {
            getChildAt(i).measure(childWidthSpec, childHeightSpec)
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        for (i in 0 until childCount) {
            getChildAt(i).layout(0, 0, virtualWidthPx, virtualHeightPx)
        }
        val w = right - left
        val h = bottom - top
        if (w != lastWidth || h != lastHeight) {
            lastWidth = w
            lastHeight = h
            applyCamera(currentFocusXdp, currentFocusYdp, currentZoom, animate = false)
        }
    }

    fun applyCamera(focusXdp: Float, focusYdp: Float, zoom: Float, animate: Boolean) {
        currentFocusXdp = focusXdp
        currentFocusYdp = focusYdp
        currentZoom = zoom.coerceIn(1f, 3f)

        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 0f || vh <= 0f || childCount == 0) return

        val baseScale = minOf(vw / virtualWidthPx.toFloat(), vh / virtualHeightPx.toFloat())
        val totalScale = baseScale * currentZoom
        val scaledW = virtualWidthPx * totalScale
        val scaledH = virtualHeightPx * totalScale

        val rawTx = vw / 2f - (focusXdp * resources.displayMetrics.density) * totalScale
        val rawTy = vh / 2f - (focusYdp * resources.displayMetrics.density) * totalScale

        val clampedTx = if (scaledW <= vw) (vw - scaledW) / 2f else rawTx.coerceIn(vw - scaledW, 0f)
        val clampedTy = if (scaledH <= vh) (vh - scaledH) / 2f else rawTy.coerceIn(vh - scaledH, 0f)

        val cameraTarget = getChildAt(0)
        cameraTarget.pivotX = 0f
        cameraTarget.pivotY = 0f
        cameraTarget.animate().cancel()
        if (animate) {
            cameraTarget.animate()
                .scaleX(totalScale)
                .scaleY(totalScale)
                .translationX(clampedTx)
                .translationY(clampedTy)
                .setDuration(280L)
                .setInterpolator(zoomInterpolator)
                .start()
        } else {
            cameraTarget.scaleX = totalScale
            cameraTarget.scaleY = totalScale
            cameraTarget.translationX = clampedTx
            cameraTarget.translationY = clampedTy
        }
    }

    companion object {
        const val VIRTUAL_WIDTH_DP = 360f
        const val VIRTUAL_HEIGHT_DP = 640f
    }
}
