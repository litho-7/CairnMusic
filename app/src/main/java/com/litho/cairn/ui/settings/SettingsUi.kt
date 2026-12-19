package com.litho.cairn.ui.settings

import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import com.google.android.material.switchmaterial.SwitchMaterial
import com.litho.cairn.R
import com.litho.cairn.theme.CairnTheme

/**
 * Declarative row handle returned by [SettingsUi] builders so callers can update summaries,
 * checked states, or trailing dots without re-inflating the section list.
 */
class SettingsRowHandle internal constructor(
    val root: View,
    val summaryView: TextView? = null,
    val switchView: SwitchMaterial? = null,
    val swatchView: View? = null
) {
    fun setSummary(text: CharSequence?) {
        val view = summaryView ?: return
        if (text.isNullOrBlank()) {
            view.visibility = View.GONE
        } else {
            view.text = text
            view.visibility = View.VISIBLE
        }
    }

    fun setChecked(checked: Boolean) {
        val view = switchView ?: return
        if (view.isChecked != checked) {
            view.isChecked = checked
        }
    }

    fun setSwatchColor(color: Int) {
        val view = swatchView ?: return
        view.setTag(R.id.cairn_theme_skip, true)
        view.visibility = View.VISIBLE
        view.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }
    }
}

/**
 * Lightweight MD2 settings row builder helpers using shared XML layouts.
 * Ensures consistent 16dp/72dp keylines, 48dp+ touch targets, bounded ripples,
 * single-layer accessibility on switch rows, and CairnTheme compatibility.
 */
object SettingsUi {

    fun addHeader(container: ViewGroup, title: CharSequence): TextView {
        val view = LayoutInflater.from(container.context)
            .inflate(R.layout.item_settings_header, container, false) as TextView
        view.text = title
        view.setTextColor(CairnTheme.color(container.context, R.color.cairn_primary))
        container.addView(view)
        return view
    }

    fun addHeader(container: ViewGroup, @StringRes titleRes: Int): TextView =
        addHeader(container, container.context.getString(titleRes))

    fun addDivider(container: ViewGroup): View {
        val view = LayoutInflater.from(container.context)
            .inflate(R.layout.item_settings_divider, container, false)
        view.setBackgroundColor(CairnTheme.color(container.context, R.color.cairn_divider))
        container.addView(view)
        return view
    }

    fun addRow(
        container: ViewGroup,
        @DrawableRes iconRes: Int,
        title: CharSequence,
        summary: CharSequence? = null,
        showChevron: Boolean = true,
        onClick: (View) -> Unit
    ): SettingsRowHandle {
        val ctx = container.context
        val root = LayoutInflater.from(ctx).inflate(R.layout.item_settings_row, container, false)
        val icon = root.findViewById<ImageView>(R.id.settingsRowIcon)
        val titleView = root.findViewById<TextView>(R.id.settingsRowTitle)
        val summaryView = root.findViewById<TextView>(R.id.settingsRowSummary)
        val chevron = root.findViewById<ImageView>(R.id.settingsRowChevron)
        val swatch = root.findViewById<View>(R.id.settingsRowSwatch)

        icon.setImageResource(iconRes)
        icon.imageTintList = CairnTheme.colorStateList(ctx, R.color.cairn_primary)
        titleView.text = title
        titleView.setTextColor(CairnTheme.color(ctx, R.color.cairn_text_primary))
        summaryView.setTextColor(CairnTheme.color(ctx, R.color.cairn_text_secondary))
        chevron.imageTintList = CairnTheme.colorStateList(ctx, R.color.cairn_text_secondary)
        chevron.visibility = if (showChevron) View.VISIBLE else View.GONE

        val handle = SettingsRowHandle(root = root, summaryView = summaryView, swatchView = swatch)
        handle.setSummary(summary)
        root.setOnClickListener { onClick(it) }
        container.addView(root)
        return handle
    }

    fun addSwitchRow(
        container: ViewGroup,
        @DrawableRes iconRes: Int,
        title: CharSequence,
        summary: CharSequence? = null,
        initialChecked: Boolean,
        onToggleRequested: (anchor: View, nextChecked: Boolean, handle: SettingsRowHandle) -> Unit
    ): SettingsRowHandle {
        val ctx = container.context
        val root = LayoutInflater.from(ctx).inflate(R.layout.item_settings_switch, container, false)
        val icon = root.findViewById<ImageView>(R.id.settingsSwitchIcon)
        val titleView = root.findViewById<TextView>(R.id.settingsSwitchTitle)
        val summaryView = root.findViewById<TextView>(R.id.settingsSwitchSummary)
        val switchView = root.findViewById<SwitchMaterial>(R.id.settingsSwitchControl)

        icon.setImageResource(iconRes)
        icon.imageTintList = CairnTheme.colorStateList(ctx, R.color.cairn_primary)
        titleView.text = title
        titleView.setTextColor(CairnTheme.color(ctx, R.color.cairn_text_primary))
        summaryView.setTextColor(CairnTheme.color(ctx, R.color.cairn_text_secondary))
        switchView.isChecked = initialChecked

        val handle = SettingsRowHandle(root = root, summaryView = summaryView, switchView = switchView)
        handle.setSummary(summary)
        root.setOnClickListener {
            onToggleRequested(switchView, !switchView.isChecked, handle)
        }
        container.addView(root)
        return handle
    }
}
