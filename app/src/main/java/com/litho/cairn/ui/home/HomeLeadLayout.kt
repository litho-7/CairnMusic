package com.litho.cairn.ui.home

import android.content.Context
import android.util.AttributeSet
import android.widget.LinearLayout
import kotlin.math.roundToInt

/** Keep the jacket square. Move the headline below it when there is no room for type. */
class HomeLeadLayout(context: Context, attrs: AttributeSet) : LinearLayout(context, attrs) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val density = resources.displayMetrics.density
        val available = (MeasureSpec.getSize(widthMeasureSpec) - paddingStart - paddingEnd).coerceAtLeast(0)
        val gap = (16 * density).roundToInt()
        val side = minOf((available * 0.44f).roundToInt(), (224 * density).roundToInt())
        val stack = available - side - gap < 144 * density * resources.configuration.fontScale.coerceAtLeast(1f)
        orientation = if (stack) VERTICAL else HORIZONTAL
        with(getChildAt(0).layoutParams as LayoutParams) {
            width = if (stack) minOf(available, (224 * density).roundToInt()) else side
            height = width
            marginEnd = if (stack) 0 else gap
            bottomMargin = if (stack) gap else 0
            resolveLayoutDirection(layoutDirection)
        }
        with(getChildAt(1).layoutParams as LayoutParams) {
            width = if (stack) LayoutParams.MATCH_PARENT else 0
            weight = if (stack) 0f else 1f
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
