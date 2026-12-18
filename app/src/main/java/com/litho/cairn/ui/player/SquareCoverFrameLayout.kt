package com.litho.cairn.ui.player

import android.annotation.SuppressLint
import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.widget.FrameLayout

/**
 * Square cover container that computes its children's final square dimensions synchronously
 * during [onMeasure] so the first frame of [PlayerActivity] has exact layout bounds with no
 * deferred resize pass. Also supports container-level touch interception for the 3-card
 * horizontal cover carousel.
 */
class SquareCoverFrameLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    private val minSidePx = (160f * resources.displayMetrics.density).toInt()

    var onInterceptTouch: ((MotionEvent) -> Boolean)? = null
    var onTouch: ((MotionEvent) -> Boolean)? = null

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (onInterceptTouch?.invoke(ev) == true) return true
        return super.onInterceptTouchEvent(ev)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (onTouch?.invoke(event) == true) return true
        return super.onTouchEvent(event)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val availW = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
        val availH = (MeasureSpec.getSize(heightMeasureSpec) - paddingTop - paddingBottom).coerceAtLeast(0)
        if (availW > 0 && availH > 0) {
            val targetSide = minOf(availW, availH).coerceAtLeast(minSidePx)
            for (i in 0 until childCount) {
                val lp = getChildAt(i).layoutParams
                if (lp.width != targetSide || lp.height != targetSide) {
                    lp.width = targetSide
                    lp.height = targetSide
                }
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
