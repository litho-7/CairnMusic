package com.litho.cairn.ui.home

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/** Pair a flexible label with a trailing action or credit. Keep both readable at large font sizes. */
class HomeActionsLayout(context: Context, attrs: AttributeSet) : LinearLayout(context, attrs) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val label = getChildAt(0) as TextView
        val end = getChildAt(1)
        val gap = (8 * resources.displayMetrics.density).roundToInt()
        val available = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        val natural = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        val stack = if (end.visibility == View.GONE) false else {
            label.measure(natural, natural)
            end.measure(natural, natural)
            // Reserve at least five full-width characters before ellipsizing a long artist.
            val minimum = minOf(label.measuredWidth, (label.textSize * 5).roundToInt())
            minimum + gap + end.measuredWidth > available
        }
        orientation = if (stack) VERTICAL else HORIZONTAL
        with(label.layoutParams as LayoutParams) {
            width = if (stack) LayoutParams.MATCH_PARENT else 0
            weight = if (stack) 0f else 1f
        }
        with(end.layoutParams as LayoutParams) {
            marginStart = if (stack) 0 else gap
            resolveLayoutDirection(layoutDirection)
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
