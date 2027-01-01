package com.litho.cairn.ui.settings

import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatDelegate
import androidx.fragment.app.Fragment
import com.litho.cairn.R
import com.litho.cairn.theme.CairnAlertDialogBuilder
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnTypography
import com.litho.cairn.theme.centerOnScreen
import com.litho.cairn.ui.me.MeFragment

/**
 * Appearance & Theme tab using standard MD2 list rows and dialogs.
 * Both night-mode switches and theme-color changes use circular reveal transitions
 * while keeping the phone preview at full overview.
 */
class ThemeSettingsTabFragment : Fragment() {

    private enum class ColorMode { BRAND, SYSTEM, COVER, CUSTOM, NEW_YEAR, MID_AUTUMN }

    private val host: PersonalizeSettingsActivity
        get() = requireActivity() as PersonalizeSettingsActivity

    private lateinit var modeHandle: SettingsRowHandle
    private lateinit var colorHandle: SettingsRowHandle
    private lateinit var fontHandle: SettingsRowHandle

    private val themeListener = CairnTheme.Listener {
        if (view != null) refreshState()
    }
    private val typographyListener = CairnTypography.Listener {
        if (view != null) refreshState()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_settings_list, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val list = view.findViewById<LinearLayout>(R.id.tabOptionsContainer)

        SettingsUi.addHeader(list, R.string.settings_theme_group_mode)
        modeHandle = SettingsUi.addRow(
            container = list,
            iconRes = R.drawable.ic_brightness_medium,
            title = getString(R.string.settings_theme_mode_title),
            showChevron = true
        ) {
            showThemeModeDialog()
        }

        SettingsUi.addDivider(list)
        SettingsUi.addHeader(list, R.string.settings_theme_group_color)

        colorHandle = SettingsUi.addRow(
            container = list,
            iconRes = R.drawable.ic_palette,
            title = getString(R.string.settings_theme_color_title),
            showChevron = true
        ) {
            showThemeColorDialog()
        }

        SettingsUi.addDivider(list)
        SettingsUi.addHeader(list, R.string.settings_theme_group_typography)

        fontHandle = SettingsUi.addRow(
            container = list,
            iconRes = R.drawable.ic_text_fields,
            title = getString(R.string.settings_theme_font_title),
            showChevron = true
        ) {
            showFontModeDialog()
        }

        CairnTheme.addListener(themeListener)
        CairnTypography.addListener(typographyListener)
        refreshState()
    }

    override fun onDestroyView() {
        CairnTheme.removeListener(themeListener)
        CairnTypography.removeListener(typographyListener)
        super.onDestroyView()
    }

    private fun currentColorMode(): ColorMode = when {
        CairnTheme.coverEnabled -> ColorMode.COVER
        CairnTheme.source == CairnTheme.Source.SYSTEM -> ColorMode.SYSTEM
        CairnTheme.source == CairnTheme.Source.NEW_YEAR -> ColorMode.NEW_YEAR
        CairnTheme.source == CairnTheme.Source.MID_AUTUMN -> ColorMode.MID_AUTUMN
        CairnTheme.source == CairnTheme.Source.CUSTOM -> ColorMode.CUSTOM
        else -> ColorMode.BRAND
    }

    private fun showThemeModeDialog() {
        val ctx = requireContext()
        val prefs = ctx.getSharedPreferences(MeFragment.PREFS_NAME, Context.MODE_PRIVATE)
        val current = prefs.getInt(MeFragment.KEY_THEME_MODE, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        val modes = intArrayOf(
            AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM,
            AppCompatDelegate.MODE_NIGHT_NO,
            AppCompatDelegate.MODE_NIGHT_YES
        )
        val labels = arrayOf(
            getString(R.string.settings_theme_mode_system),
            getString(R.string.settings_theme_mode_light),
            getString(R.string.settings_theme_mode_dark)
        )
        val checked = modes.indexOf(current).coerceAtLeast(0)
        val (originX, originY) = modeHandle.root.centerOnScreen()

        CairnAlertDialogBuilder(ctx)
            .setTitle(R.string.settings_theme_mode_title)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                val selected = modes[which]
                dialog.dismiss()
                if (selected == current) return@setSingleChoiceItems
                host.previewController.resetToOverview()
                // Wait briefly so the dismissing dialog is not baked into the reveal snapshot.
                view?.postDelayed({
                    val act = activity?.takeIf { !it.isFinishing && !it.isDestroyed } ?: return@postDelayed
                    CairnTheme.applyNightModeWithReveal(act, originX, originY, selected) {
                        prefs.edit().putInt(MeFragment.KEY_THEME_MODE, selected).apply()
                        AppCompatDelegate.setDefaultNightMode(selected)
                    }
                }, 80L)
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showThemeColorDialog() {
        val ctx = requireContext()
        val modes = buildList {
            add(ColorMode.BRAND)
            if (CairnTheme.isSystemSourceAvailable) add(ColorMode.SYSTEM)
            add(ColorMode.COVER)
            add(ColorMode.CUSTOM)
            add(ColorMode.NEW_YEAR)
            add(ColorMode.MID_AUTUMN)
        }
        val labels = modes.map { modeLabel(it) }.toTypedArray()
        val checked = modes.indexOf(currentColorMode()).coerceAtLeast(0)
        val (x, y) = (colorHandle.swatchView ?: colorHandle.root).centerOnScreen()

        CairnAlertDialogBuilder(ctx)
            .setTitle(R.string.settings_theme_color_title)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                dialog.dismiss()
                val chosen = modes[which]
                host.previewController.resetToOverview()
                when (chosen) {
                    ColorMode.BRAND ->
                        CairnTheme.setThemeColorMode(requireActivity(), x, y, CairnTheme.Source.BRAND, false)
                    ColorMode.SYSTEM ->
                        CairnTheme.setThemeColorMode(requireActivity(), x, y, CairnTheme.Source.SYSTEM, false)
                    ColorMode.COVER ->
                        CairnTheme.setThemeColorMode(requireActivity(), x, y, CairnTheme.source, true)
                    ColorMode.NEW_YEAR ->
                        CairnTheme.setThemeColorMode(requireActivity(), x, y, CairnTheme.Source.NEW_YEAR, false)
                    ColorMode.MID_AUTUMN ->
                        CairnTheme.setThemeColorMode(requireActivity(), x, y, CairnTheme.Source.MID_AUTUMN, false)
                    ColorMode.CUSTOM -> {
                        CairnColorPickerDialog.show(
                            context = ctx,
                            initialColor = CairnTheme.customSeed
                        ) { pickedColor ->
                            val act = activity?.takeIf { !it.isFinishing && !it.isDestroyed } ?: return@show
                            CairnTheme.setCustomSeed(act, x, y, pickedColor)
                            refreshState()
                        }
                    }
                }
                refreshState()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showFontModeDialog() {
        val ctx = requireContext()
        val modes = listOf(CairnTypography.FontMode.EDITORIAL, CairnTypography.FontMode.SYSTEM)
        val labels = arrayOf(
            getString(R.string.settings_theme_font_editorial),
            getString(R.string.settings_theme_font_system)
        )
        val checked = modes.indexOf(CairnTypography.mode).coerceAtLeast(0)

        CairnAlertDialogBuilder(ctx)
            .setTitle(R.string.settings_theme_font_title)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                dialog.dismiss()
                val chosen = modes[which]
                host.previewController.resetToOverview()
                CairnTypography.setMode(ctx, chosen)
                refreshState()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun fontModeLabel(mode: CairnTypography.FontMode): String = when (mode) {
        CairnTypography.FontMode.EDITORIAL -> getString(R.string.settings_theme_font_editorial)
        CairnTypography.FontMode.SYSTEM -> getString(R.string.settings_theme_font_system)
    }

    private fun modeLabel(mode: ColorMode): String = when (mode) {
        ColorMode.BRAND -> getString(R.string.settings_theme_source_brand)
        ColorMode.SYSTEM -> getString(R.string.settings_theme_source_system)
        ColorMode.COVER -> getString(R.string.settings_theme_mode_cover)
        ColorMode.NEW_YEAR -> getString(R.string.theme_new_year)
        ColorMode.MID_AUTUMN -> getString(R.string.theme_mid_autumn)
        ColorMode.CUSTOM -> getString(R.string.settings_theme_source_custom)
    }

    private fun refreshState() {
        val ctx = context ?: return
        val prefs = ctx.getSharedPreferences(MeFragment.PREFS_NAME, Context.MODE_PRIVATE)
        val mode = prefs.getInt(MeFragment.KEY_THEME_MODE, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        modeHandle.setSummary(
            when (mode) {
                AppCompatDelegate.MODE_NIGHT_NO -> getString(R.string.settings_theme_mode_light)
                AppCompatDelegate.MODE_NIGHT_YES -> getString(R.string.settings_theme_mode_dark)
                else -> getString(R.string.settings_theme_mode_system)
            }
        )

        val colorMode = currentColorMode()
        colorHandle.setSummary(modeLabel(colorMode))
        colorHandle.setSwatchColor(CairnTheme.accent(ctx))

        fontHandle.setSummary(fontModeLabel(CairnTypography.mode))
    }
}
