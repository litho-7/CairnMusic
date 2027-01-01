package com.litho.cairn.ui.common

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.appcompat.widget.ListPopupWindow
import androidx.core.view.ViewCompat
import com.google.android.material.shape.CornerFamily
import com.google.android.material.shape.MaterialShapeDrawable
import com.google.android.material.shape.ShapeAppearanceModel
import com.litho.cairn.R
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnTypography

/**
 * Pure-Kotlin placement and divider normalization helpers for [CairnOverflowMenu].
 */
object CairnMenuLayoutMath {

    enum class AnchorMode {
        /** Covers the anchor button (standard for `⋮` / `...` overflow icons). */
        COVER_ANCHOR,
        /** Opens directly below or above the anchor (ideal for dropdown labels & toolbar triggers). */
        BELOW_OR_ABOVE
    }

    data class PopupPlacement(
        val heightPx: Int,
        val verticalOffsetPx: Int
    )

    fun <T> sanitizeDividers(items: List<T>, isDivider: (T) -> Boolean): List<T> {
        if (items.isEmpty()) return emptyList()
        val out = ArrayList<T>(items.size)
        for (item in items) {
            if (isDivider(item)) {
                if (out.isEmpty() || isDivider(out.last())) continue
                out.add(item)
            } else {
                out.add(item)
            }
        }
        while (out.isNotEmpty() && isDivider(out.last())) {
            out.removeAt(out.lastIndex)
        }
        return out
    }

    fun computePlacement(
        anchorMode: AnchorMode,
        anchorTop: Int,
        anchorBottom: Int,
        displayTop: Int,
        displayBottom: Int,
        totalHeightPx: Int,
        minRowHeightPx: Int,
        gapPx: Int
    ): PopupPlacement {
        val anchorHeight = (anchorBottom - anchorTop).coerceAtLeast(0)
        return when (anchorMode) {
            AnchorMode.COVER_ANCHOR -> {
                val spaceBelow = (displayBottom - anchorTop).coerceAtLeast(minRowHeightPx)
                val spaceAbove = (anchorBottom - displayTop).coerceAtLeast(minRowHeightPx)
                if (spaceBelow >= totalHeightPx || spaceBelow >= spaceAbove) {
                    val clampedH = totalHeightPx.coerceAtMost(spaceBelow)
                    PopupPlacement(heightPx = clampedH, verticalOffsetPx = -anchorHeight)
                } else {
                    val clampedH = totalHeightPx.coerceAtMost(spaceAbove)
                    PopupPlacement(heightPx = clampedH, verticalOffsetPx = -clampedH)
                }
            }
            AnchorMode.BELOW_OR_ABOVE -> {
                val spaceBelow = (displayBottom - anchorBottom - gapPx).coerceAtLeast(minRowHeightPx)
                val spaceAbove = (anchorTop - displayTop - gapPx).coerceAtLeast(minRowHeightPx)
                if (spaceBelow >= totalHeightPx || spaceBelow >= spaceAbove) {
                    val clampedH = totalHeightPx.coerceAtMost(spaceBelow)
                    PopupPlacement(heightPx = clampedH, verticalOffsetPx = gapPx)
                } else {
                    val clampedH = totalHeightPx.coerceAtMost(spaceAbove)
                    PopupPlacement(heightPx = clampedH, verticalOffsetPx = -(anchorHeight + clampedH + gapPx))
                }
            }
        }
    }
}

/**
 * Unified MD2 popup/overflow menu built on [ListPopupWindow] for every in-app menu surface:
 * 8dp elevation with dark-mode elevation overlay, 4dp rounded corners, 48dp touch rows,
 * optional leading 20dp icons, active selection checkmarks, dividers, and destructive `cairn_error` tint.
 */
class CairnOverflowMenu(
    private val context: Context,
    private val anchor: View,
    private val anchorMode: CairnMenuLayoutMath.AnchorMode = CairnMenuLayoutMath.AnchorMode.COVER_ANCHOR,
    private val dropDownGravity: Int = Gravity.END
) {
    private sealed interface MenuEntry {
        data class Action(
            val title: CharSequence,
            val enabled: Boolean,
            @param:DrawableRes val iconRes: Int?,
            val checked: Boolean,
            val destructive: Boolean,
            val onClick: () -> Unit
        ) : MenuEntry

        data object Divider : MenuEntry
    }

    private val rawEntries = ArrayList<MenuEntry>()

    fun addItem(
        @StringRes titleRes: Int,
        enabled: Boolean = true,
        @DrawableRes iconRes: Int? = null,
        checked: Boolean = false,
        destructive: Boolean = false,
        onClick: () -> Unit
    ): CairnOverflowMenu = addItem(
        title = context.getString(titleRes),
        enabled = enabled,
        iconRes = iconRes,
        checked = checked,
        destructive = destructive,
        onClick = onClick
    )

    fun addItem(
        title: CharSequence,
        enabled: Boolean = true,
        @DrawableRes iconRes: Int? = null,
        checked: Boolean = false,
        destructive: Boolean = false,
        onClick: () -> Unit
    ): CairnOverflowMenu {
        rawEntries.add(
            MenuEntry.Action(
                title = title,
                enabled = enabled,
                iconRes = iconRes,
                checked = checked,
                destructive = destructive,
                onClick = onClick
            )
        )
        return this
    }

    fun addDivider(): CairnOverflowMenu {
        rawEntries.add(MenuEntry.Divider)
        return this
    }

    fun show() {
        if (!anchor.isAttachedToWindow) return
        val entries = CairnMenuLayoutMath.sanitizeDividers(rawEntries) { it is MenuEntry.Divider }
        if (entries.isEmpty()) return

        val density = context.resources.displayMetrics.density
        val minWidthPx = (168f * density).toInt()
        val maxWidthPx = (280f * density).toInt()
        val rowHeightPx = (48f * density).toInt()
        val dividerHeightPx = (9f * density).toInt()
        val vPadPx = (8f * density).toInt()
        val hPadPx = (16f * density).toInt()
        val iconSizePx = (20f * density).toInt()
        val iconGapPx = (12f * density).toInt()
        val checkSizePx = (18f * density).toInt()
        val checkGapPx = (12f * density).toInt()

        val hasAnyIcon = entries.any { it is MenuEntry.Action && it.iconRes != null }
        val hasAnyCheck = entries.any { it is MenuEntry.Action && it.checked }

        val textPrimary = CairnTheme.color(context, R.color.cairn_text_primary)
        val iconSecondary = CairnTheme.color(context, R.color.cairn_text_secondary)
        val accentText = CairnTheme.color(context, R.color.cairn_secondary_text)
        val errorColor = CairnTheme.color(context, R.color.cairn_error)
        val dividerColor = CairnTheme.color(context, R.color.cairn_divider)

        val adapter = object : ArrayAdapter<MenuEntry>(context, 0, entries) {
            override fun getViewTypeCount(): Int = 2

            override fun getItemViewType(position: Int): Int =
                if (entries[position] is MenuEntry.Divider) VIEW_TYPE_DIVIDER else VIEW_TYPE_ACTION

            override fun areAllItemsEnabled(): Boolean = false

            override fun isEnabled(position: Int): Boolean {
                val entry = entries.getOrNull(position) as? MenuEntry.Action ?: return false
                return entry.enabled
            }

            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                return when (val entry = entries[position]) {
                    is MenuEntry.Divider -> bindDividerView(convertView, dividerColor, dividerHeightPx, density)
                    is MenuEntry.Action -> bindActionView(
                        convertView = convertView,
                        entry = entry,
                        isFirst = position == 0,
                        isLast = position == entries.lastIndex,
                        rowHeightPx = rowHeightPx,
                        vPadPx = vPadPx,
                        hPadPx = hPadPx,
                        iconSizePx = iconSizePx,
                        iconGapPx = iconGapPx,
                        checkSizePx = checkSizePx,
                        checkGapPx = checkGapPx,
                        hasAnyIcon = hasAnyIcon,
                        hasAnyCheck = hasAnyCheck,
                        textPrimary = textPrimary,
                        iconSecondary = iconSecondary,
                        accentText = accentText,
                        errorColor = errorColor
                    )
                }
            }
        }

        val measureParent = anchor.parent as? ViewGroup ?: anchor as? ViewGroup ?: FrameLayout(context)
        var maxItemWidth = 0
        var totalHeight = 0
        val widthSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        for (i in entries.indices) {
            val itemView = adapter.getView(i, null, measureParent)
            itemView.measure(widthSpec, heightSpec)
            if (entries[i] is MenuEntry.Action && itemView.measuredWidth > maxItemWidth) {
                maxItemWidth = itemView.measuredWidth
            }
            totalHeight += when (entries[i]) {
                is MenuEntry.Divider -> dividerHeightPx
                is MenuEntry.Action -> {
                    val topPad = if (i == 0) vPadPx else 0
                    val bottomPad = if (i == entries.lastIndex) vPadPx else 0
                    rowHeightPx + topPad + bottomPad
                }
            }
        }

        val popupWidth = maxItemWidth.coerceIn(minWidthPx, maxWidthPx)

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
        popup.setDropDownGravity(dropDownGravity)
        popup.setAdapter(adapter)
        popup.setContentWidth(popupWidth)
        popup.setBackgroundDrawable(surfaceBg)

        val displayFrame = Rect()
        anchor.getWindowVisibleDisplayFrame(displayFrame)
        val anchorLoc = IntArray(2)
        anchor.getLocationOnScreen(anchorLoc)
        val anchorTop = anchorLoc[1]
        val anchorBottom = anchorTop + anchor.height

        val placement = CairnMenuLayoutMath.computePlacement(
            anchorMode = anchorMode,
            anchorTop = anchorTop,
            anchorBottom = anchorBottom,
            displayTop = displayFrame.top,
            displayBottom = displayFrame.bottom,
            totalHeightPx = totalHeight,
            minRowHeightPx = rowHeightPx,
            gapPx = (4f * density).toInt()
        )
        popup.height = placement.heightPx
        popup.verticalOffset = placement.verticalOffsetPx

        if (dropDownGravity == Gravity.CENTER_HORIZONTAL) {
            popup.horizontalOffset = (anchor.width - popupWidth) / 2
        }

        popup.setOnItemClickListener { _, _, position, _ ->
            val entry = entries.getOrNull(position) as? MenuEntry.Action ?: return@setOnItemClickListener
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

    private fun bindDividerView(
        convertView: View?,
        dividerColor: Int,
        dividerHeightPx: Int,
        density: Float
    ): View {
        val wrapper = (convertView as? FrameLayout) ?: FrameLayout(context).apply {
            isClickable = false
            isFocusable = false
            val line = View(context).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    (1f * density).toInt().coerceAtLeast(1),
                    Gravity.CENTER_VERTICAL
                )
            }
            addView(line)
        }
        wrapper.layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dividerHeightPx)
        wrapper.getChildAt(0)?.setBackgroundColor(dividerColor)
        return wrapper
    }

    private fun bindActionView(
        convertView: View?,
        entry: MenuEntry.Action,
        isFirst: Boolean,
        isLast: Boolean,
        rowHeightPx: Int,
        vPadPx: Int,
        hPadPx: Int,
        iconSizePx: Int,
        iconGapPx: Int,
        checkSizePx: Int,
        checkGapPx: Int,
        hasAnyIcon: Boolean,
        hasAnyCheck: Boolean,
        textPrimary: Int,
        iconSecondary: Int,
        accentText: Int,
        errorColor: Int
    ): View {
        val row = (convertView as? LinearLayout) ?: createActionRow(
            iconSizePx = iconSizePx,
            iconGapPx = iconGapPx,
            checkSizePx = checkSizePx,
            checkGapPx = checkGapPx
        )
        val holder = row.tag as ActionRowViews

        val resolvedTextColor = when {
            entry.destructive -> errorColor
            entry.checked -> accentText
            else -> textPrimary
        }
        val resolvedIconColor = when {
            entry.destructive -> errorColor
            entry.checked -> accentText
            else -> iconSecondary
        }

        holder.titleView.text = entry.title
        holder.titleView.setTextColor(resolvedTextColor)
        holder.titleView.isEnabled = entry.enabled
        CairnTypography.markRole(
            holder.titleView,
            if (entry.checked) CairnTypography.Role.SANS_MEDIUM else CairnTypography.Role.SANS_REGULAR
        )

        if (hasAnyIcon) {
            if (entry.iconRes != null) {
                holder.leadingIcon.visibility = View.VISIBLE
                holder.leadingIcon.setImageResource(entry.iconRes)
                holder.leadingIcon.imageTintList = ColorStateList.valueOf(resolvedIconColor)
            } else {
                holder.leadingIcon.visibility = View.INVISIBLE
                holder.leadingIcon.setImageDrawable(null)
            }
        } else {
            holder.leadingIcon.visibility = View.GONE
        }

        if (hasAnyCheck) {
            if (entry.checked) {
                holder.checkIcon.visibility = View.VISIBLE
                holder.checkIcon.setImageResource(R.drawable.ic_check)
                holder.checkIcon.imageTintList = ColorStateList.valueOf(accentText)
            } else {
                holder.checkIcon.visibility = View.INVISIBLE
                holder.checkIcon.setImageDrawable(null)
            }
        } else {
            holder.checkIcon.visibility = View.GONE
        }

        row.isEnabled = entry.enabled
        row.alpha = if (entry.enabled) 1f else 0.38f

        val topPad = if (isFirst) vPadPx else 0
        val bottomPad = if (isLast) vPadPx else 0
        row.setPadding(hPadPx, topPad, hPadPx, bottomPad)
        val targetHeight = rowHeightPx + topPad + bottomPad
        row.minimumHeight = targetHeight
        row.layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, targetHeight)
        return row
    }

    private fun createActionRow(
        iconSizePx: Int,
        iconGapPx: Int,
        checkSizePx: Int,
        checkGapPx: Int
    ): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val leadingIcon = ImageView(context).apply {
            layoutParams = LinearLayout.LayoutParams(iconSizePx, iconSizePx).apply {
                marginEnd = iconGapPx
            }
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
        }
        val titleView = TextView(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setTextAppearance(com.google.android.material.R.style.TextAppearance_MaterialComponents_Subtitle1)
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            CairnTypography.applyToTextView(this)
        }
        val checkIcon = ImageView(context).apply {
            layoutParams = LinearLayout.LayoutParams(checkSizePx, checkSizePx).apply {
                marginStart = checkGapPx
            }
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
        }
        row.addView(leadingIcon)
        row.addView(titleView)
        row.addView(checkIcon)
        row.tag = ActionRowViews(leadingIcon, titleView, checkIcon)
        return row
    }

    private class ActionRowViews(
        val leadingIcon: ImageView,
        val titleView: TextView,
        val checkIcon: ImageView
    )

    companion object {
        private const val VIEW_TYPE_ACTION = 0
        private const val VIEW_TYPE_DIVIDER = 1
    }
}
