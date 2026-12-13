package com.litho.cairn.ui.settings

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.content.res.AppCompatResources
import com.google.android.material.slider.Slider
import com.litho.cairn.R
import com.litho.cairn.databinding.ActivitySettingsBinding
import com.litho.cairn.theme.CairnAlertDialogBuilder
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.centerOnScreen

/**
 * Wires the "主题色" settings rows to [CairnTheme]: color source (brand / system / custom),
 * preset + free custom colors, and the cover-color switch. Every change passes the screen position of
 * the control that was tapped so the recolor expands as a circle from exactly that spot.
 */
internal class ThemeSettingsBinder(
    private val activity: Activity,
    private val binding: ActivitySettingsBinding
) {
    private val density = activity.resources.displayMetrics.density
    private val themeListener = CairnTheme.Listener { refresh() }
    private var syncingCoverSwitch = false
    private var customPlusView: TextView? = null

    fun bind() {
        binding.settingThemeColor.setOnClickListener { showSourceDialog() }

        syncingCoverSwitch = true
        binding.switchCoverColor.isChecked = CairnTheme.coverEnabled
        syncingCoverSwitch = false
        binding.switchCoverColor.setOnCheckedChangeListener { buttonView, isChecked ->
            if (syncingCoverSwitch) return@setOnCheckedChangeListener
            val (x, y) = buttonView.centerOnScreen()
            CairnTheme.setCoverEnabled(activity, x, y, isChecked)
        }
        binding.settingCoverColor.setOnClickListener { binding.switchCoverColor.toggle() }

        buildSwatches()
        refresh()
        CairnTheme.addListener(themeListener)
    }

    fun release() {
        CairnTheme.removeListener(themeListener)
    }

    private fun refresh() {
        val source = CairnTheme.source
        binding.textThemeColorSummary.text = when (source) {
            CairnTheme.Source.BRAND -> "默认品牌色"
            CairnTheme.Source.SYSTEM -> "跟随系统取色"
            CairnTheme.Source.CUSTOM -> "自定义颜色"
        }
        binding.scrollThemeSwatches.visibility = if (source == CairnTheme.Source.CUSTOM) View.VISIBLE else View.GONE
        if (binding.switchCoverColor.isChecked != CairnTheme.coverEnabled) {
            syncingCoverSwitch = true
            binding.switchCoverColor.isChecked = CairnTheme.coverEnabled
            syncingCoverSwitch = false
        }

        val dot = binding.dotThemeColor
        dot.setTag(R.id.cairn_theme_skip, true)
        dot.background = circle(CairnTheme.accent(activity), ring = 0)
        markSelectedSwatch()
        refreshCustomPlus()
    }

    private fun showSourceDialog() {
        val sources = ArrayList<CairnTheme.Source>()
        val labels = ArrayList<String>()
        sources += CairnTheme.Source.BRAND
        labels += "默认品牌色"
        if (CairnTheme.isSystemSourceAvailable) {
            sources += CairnTheme.Source.SYSTEM
            labels += "跟随系统取色"
        }
        sources += CairnTheme.Source.CUSTOM
        labels += "自定义颜色"

        val checked = sources.indexOf(CairnTheme.source).coerceAtLeast(0)
        val (x, y) = binding.dotThemeColor.centerOnScreen()
        CairnAlertDialogBuilder(activity)
            .setTitle("主题色")
            .setSingleChoiceItems(labels.toTypedArray(), checked) { dialog, which ->
                dialog.dismiss()
                val chosen = sources[which]
                if (chosen != CairnTheme.source) {
                    CairnTheme.setSource(activity, x, y, chosen)
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    // region swatches

    private val swatchViews = ArrayList<Pair<Int, View>>()

    private fun buildSwatches() {
        val row = binding.rowThemeSwatches
        row.removeAllViews()
        swatchViews.clear()
        for ((color, name) in PRESETS) {
            val cell = swatchCell(name)
            val dot = View(activity).apply {
                setTag(R.id.cairn_theme_skip, true)
                layoutParams = FrameLayout.LayoutParams(dp(32), dp(32), Gravity.CENTER)
                background = circle(color, ring = 0)
            }
            cell.addView(dot)
            cell.setOnClickListener {
                val (x, y) = dot.centerOnScreen()
                if (CairnTheme.source != CairnTheme.Source.CUSTOM || CairnTheme.customSeed != color) {
                    CairnTheme.setCustomSeed(activity, x, y, color)
                }
            }
            swatchViews += color to dot
            row.addView(cell)
        }

        val custom = swatchCell("更多颜色")
        val plus = TextView(activity).apply {
            setTag(R.id.cairn_theme_skip, true)
            layoutParams = FrameLayout.LayoutParams(dp(32), dp(32), Gravity.CENTER)
            gravity = Gravity.CENTER
            text = "+"
            textSize = 20f
            setTextColor(CairnTheme.color(activity, R.color.cairn_text_secondary))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.TRANSPARENT)
                setStroke(dp(1), CairnTheme.color(activity, R.color.cairn_text_secondary))
            }
        }
        custom.addView(plus)
        customPlusView = plus
        custom.setOnClickListener {
            val (x, y) = plus.centerOnScreen()
            showCustomColorDialog(x, y)
        }
        row.addView(custom)
    }

    private fun refreshCustomPlus() {
        val plus = customPlusView ?: return
        val secondary = CairnTheme.color(activity, R.color.cairn_text_secondary)
        plus.setTextColor(secondary)
        plus.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.TRANSPARENT)
            setStroke(dp(1), secondary)
        }
    }

    private fun swatchCell(description: String): FrameLayout = FrameLayout(activity).apply {
        layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        contentDescription = description
        isClickable = true
        isFocusable = true
        background = AppCompatResources.getDrawable(activity, R.drawable.ripple_circle_bounded)
    }

    private fun markSelectedSwatch() {
        val selected = if (CairnTheme.source == CairnTheme.Source.CUSTOM) CairnTheme.customSeed else null
        for ((color, view) in swatchViews) {
            view.background = circle(color, ring = if (color == selected) 2 else 0)
        }
    }

    private fun circle(color: Int, ring: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
        if (ring > 0) setStroke(dp(ring), CairnTheme.color(activity, R.color.cairn_text_primary))
    }

    // endregion

    // region free color picker

    private fun showCustomColorDialog(originX: Float, originY: Float) {
        val hsv = FloatArray(3)
        Color.colorToHSV(CairnTheme.customSeed, hsv)

        val preview = View(activity).apply {
            setTag(R.id.cairn_theme_skip, true)
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(8)
            }
        }

        fun currentColor(): Int = Color.HSVToColor(hsv)

        fun updatePreview() {
            preview.background = circle(currentColor(), ring = 0)
        }

        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(16), dp(24), 0)
            addView(preview)
            addView(slider("色相", 0f, 360f, hsv[0]) { hsv[0] = it; updatePreview() })
            addView(slider("饱和度", 0f, 100f, hsv[1] * 100f) { hsv[1] = it / 100f; updatePreview() })
            addView(slider("明度", 20f, 100f, (hsv[2] * 100f).coerceAtLeast(20f)) { hsv[2] = it / 100f; updatePreview() })
        }
        updatePreview()

        CairnAlertDialogBuilder(activity)
            .setTitle("自定义颜色")
            .setView(content)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_confirm) { _, _ ->
                CairnTheme.setCustomSeed(activity, originX, originY, currentColor())
            }
            .show()
    }

    private fun slider(label: String, from: Float, to: Float, value: Float, onChange: (Float) -> Unit): View {
        val title = TextView(activity).apply {
            text = label
            setTextAppearance(com.google.android.material.R.style.TextAppearance_MaterialComponents_Body2)
            setTextColor(CairnTheme.color(activity, R.color.cairn_text_secondary))
        }
        val slider = Slider(activity).apply {
            valueFrom = from
            valueTo = to
            this.value = value.coerceIn(from, to)
            contentDescription = label
            addOnChangeListener { _, v, fromUser -> if (fromUser) onChange(v) }
        }
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            addView(title)
            addView(slider)
        }
    }

    // endregion

    private fun dp(value: Int): Int = (value * density).toInt()

    private companion object {
        val PRESETS = listOf(
            0xFF2A9D8F.toInt() to "青绿",
            0xFF1E88E5.toInt() to "蓝色",
            0xFF5C6BC0.toInt() to "靛蓝",
            0xFF8E24AA.toInt() to "紫色",
            0xFFD81B60.toInt() to "粉色",
            0xFFE53935.toInt() to "红色",
            0xFFFB8C00.toInt() to "橙色",
            0xFFFFB300.toInt() to "琥珀",
            0xFF43A047.toInt() to "绿色",
            0xFF9E9D24.toInt() to "黄绿",
            0xFF6D4C41.toInt() to "棕色",
            0xFF546E7A.toInt() to "蓝灰"
        )
    }
}
