package com.litho.cairn.ui.common

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.appcompat.widget.ListPopupWindow
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import com.google.android.material.shape.CornerFamily
import com.google.android.material.shape.MaterialShapeDrawable
import com.google.android.material.shape.ShapeAppearanceModel
import com.litho.cairn.R
import com.litho.cairn.theme.CairnTheme

/**
 * Deterministic MD2 overflow menu built on [ListPopupWindow] that ALWAYS covers its
 * anchor (`...`) button—whether anchored at the top toolbar, a middle list row, or
 * a bottom player action bar.
 */
class CairnOverflowMenu(
    private val context: Context,
    private val anchor: View
) {
    private data class MenuEntry(
        val title: CharSequence,
        val enabled: Boolean,
        val onClick: () -> Unit
    )

    private val entries = ArrayList<MenuEntry>()

    fun addItem(
        @StringRes titleRes: Int,
        enabled: Boolean = true,
        onClick: () -> Unit
    ): CairnOverflowMenu = addItem(context.getString(titleRes), enabled, onClick)

    fun addItem(
        title: CharSequence,
        enabled: Boolean = true,
        onClick: () -> Unit
    ): CairnOverflowMenu {
        entries.add(MenuEntry(title = title, enabled = enabled, onClick = onClick))
        return this
    }

    fun show() {
        if (entries.isEmpty() || !anchor.isAttachedToWindow) return

        val density = context.resources.displayMetrics.density
        val minWidthPx = (168f * density).toInt()
        val maxWidthPx = (280f * density).toInt()
        val rowHeightPx = (48f * density).toInt()
        val vPadPx = (8f * density).toInt()
        val hPadPx = (16f * density).toInt()

        val textPrimary = CairnTheme.color(context, R.color.cairn_text_primary)
        val adapter = object : ArrayAdapter<MenuEntry>(context, 0, entries) {
            override fun isEnabled(position: Int): Boolean = entries[position].enabled

            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = (convertView as? TextView) ?: TextView(context).apply {
                    setTextAppearance(com.google.android.material.R.style.TextAppearance_MaterialComponents_Subtitle1)
                    gravity = Gravity.CENTER_VERTICAL or Gravity.START
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }
                val entry = entries[position]
                tv.text = entry.title
                tv.isEnabled = entry.enabled
                tv.setTextColor(textPrimary)
                tv.alpha = if (entry.enabled) 1f else 0.38f

                val topPad = if (position == 0) vPadPx else 0
                val bottomPad = if (position == entries.lastIndex) vPadPx else 0
                tv.setPadding(hPadPx, topPad, hPadPx, bottomPad)
                val targetHeight = rowHeightPx + topPad + bottomPad
                tv.minHeight = targetHeight
                tv.layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    targetHeight
                )
                return tv
            }
        }

        // Measure item widths and total menu height cleanly
        var maxTextWidth = 0
        var totalHeight = 0
        val widthSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        for (i in entries.indices) {
            val itemView = adapter.getView(i, null, anchor.parent as? ViewGroup ?: anchor as? ViewGroup ?: android.widget.FrameLayout(context))
            itemView.measure(widthSpec, heightSpec)
            if (itemView.measuredWidth > maxTextWidth) {
                maxTextWidth = itemView.measuredWidth
            }
            val topPad = if (i == 0) vPadPx else 0
            val bottomPad = if (i == entries.lastIndex) vPadPx else 0
            totalHeight += rowHeightPx + topPad + bottomPad
        }

        val popupWidth = maxTextWidth.coerceIn(minWidthPx, maxWidthPx)

        val shapeModel = ShapeAppearanceModel.builder()
            .setAllCorners(CornerFamily.ROUNDED, 4f * density)
            .build()
        val surfaceBg = MaterialShapeDrawable.createWithElevationOverlay(context, 8f * density).apply {
            shapeAppearanceModel = shapeModel
            if (CairnTheme.palette(context) !== CairnTheme.base(context)) {
                fillColor = ColorStateList.valueOf(CairnTheme.elevatedSurfaceColor(context, 8f * density))
            }
        }

        val popup = ListPopupWindow(
            context,
            null,
            androidx.appcompat.R.attr.listPopupWindowStyle,
            R.style.Widget_Cairn_ListPopupWindow_Overflow
        )
        popup.anchorView = anchor
        popup.isModal = true
        popup.setDropDownGravity(Gravity.END)
        popup.setAdapter(adapter)
        popup.setContentWidth(popupWidth)
        popup.setBackgroundDrawable(surfaceBg)

        val displayFrame = Rect()
        anchor.getWindowVisibleDisplayFrame(displayFrame)
        val anchorLoc = IntArray(2)
        anchor.getLocationOnScreen(anchorLoc)
        val anchorTop = anchorLoc[1]
        val anchorBottom = anchorTop + anchor.height

        val spaceBelow = (displayFrame.bottom - anchorTop).coerceAtLeast(rowHeightPx)
        val spaceAbove = (anchorBottom - displayFrame.top).coerceAtLeast(rowHeightPx)

        if (spaceBelow >= totalHeight || spaceBelow >= spaceAbove) {
            val clampedH = totalHeight.coerceAtMost(spaceBelow)
            popup.height = clampedH
            popup.verticalOffset = -anchor.height
        } else {
            val clampedH = totalHeight.coerceAtMost(spaceAbove)
            popup.height = clampedH
            popup.verticalOffset = -clampedH
        }

        popup.setOnItemClickListener { _, _, position, _ ->
            val entry = entries.getOrNull(position) ?: return@setOnItemClickListener
            if (entry.enabled) {
                popup.dismiss()
                entry.onClick()
            }
        }

        popup.show()
        popup.listView?.let { lv ->
            lv.divider = ColorDrawable(Color.TRANSPARENT)
            lv.dividerHeight = 0
            lv.isVerticalScrollBarEnabled = false
            ViewCompat.setElevation(lv, 8f * density)
        }
    }
}
