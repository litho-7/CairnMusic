package com.litho.cairn.ui.welcome

import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.view.ViewCompat
import androidx.fragment.app.Fragment
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipDrawable
import com.litho.cairn.R
import com.litho.cairn.databinding.FragmentWelcomePreferencesBinding
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnTypography
import com.litho.cairn.theme.centerOnScreen
import com.litho.cairn.ui.common.CairnThemeControls
import com.litho.cairn.ui.me.MeFragment
import com.litho.cairn.ui.settings.SettingsRowHandle
import com.litho.cairn.ui.settings.SettingsUi

/**
 * Step 5: Quick UX preferences screen presenting instant-decision appearance choices
 * and an extensible registry of experience toggles from [OnboardingQuickPreferences].
 */
class WelcomePreferencesFragment : Fragment() {

    private enum class QuickColorChoice {
        BRAND,
        SYSTEM,
        COVER
    }

    private var _binding: FragmentWelcomePreferencesBinding? = null
    private val binding get() = _binding!!

    private val host: OnboardingHost?
        get() = activity as? OnboardingHost

    private val nightModeChips = LinkedHashMap<Int, Chip>()
    private val themeColorChips = LinkedHashMap<QuickColorChoice, Chip>()
    private val toggleHandles = LinkedHashMap<String, Pair<QuickToggleOption, SettingsRowHandle>>()

    private val themeListener = CairnTheme.Listener {
        if (_binding != null) {
            applyThemeColors(restyleChips = true)
            syncSelections()
        }
    }

    private val typographyListener = CairnTypography.Listener {
        if (_binding != null) {
            syncToggleStates()
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentWelcomePreferencesBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        CairnTypography.markRole(binding.tvPrefsTitle, CairnTypography.Role.SERIF_DISPLAY)
        ViewCompat.setAccessibilityHeading(binding.tvPrefsTitle, true)

        setupNightModeChips()
        setupThemeColorChips()
        populateRegistryToggles()

        CairnTheme.addListener(themeListener)
        CairnTypography.addListener(typographyListener)
        applyThemeColors(restyleChips = false)
        syncSelections()
        CairnTypography.applyToHierarchy(binding.root)
    }

    override fun onResume() {
        super.onResume()
        if (_binding != null) {
            syncSelections()
        }
    }

    private fun setupNightModeChips() {
        val ctx = requireContext()
        val density = resources.displayMetrics.density
        binding.chipGroupNightMode.removeAllViews()
        nightModeChips.clear()

        val choices = listOf(
            AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM to R.string.settings_theme_mode_system,
            AppCompatDelegate.MODE_NIGHT_NO to R.string.settings_theme_mode_light,
            AppCompatDelegate.MODE_NIGHT_YES to R.string.settings_theme_mode_dark
        )

        for ((mode, labelRes) in choices) {
            val chip = createChoiceChip(ctx, getString(labelRes), density)
            chip.setOnClickListener {
                val prefs = ctx.getSharedPreferences(MeFragment.PREFS_NAME, Context.MODE_PRIVATE)
                val current = prefs.getInt(MeFragment.KEY_THEME_MODE, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
                if (current == mode) {
                    syncNightModeSelection()
                    return@setOnClickListener
                }
                val act = activity?.takeIf { !it.isFinishing && !it.isDestroyed } ?: return@setOnClickListener
                val (originX, originY) = chip.centerOnScreen()
                CairnTheme.applyNightModeWithReveal(act, originX, originY, mode) {
                    prefs.edit().putInt(MeFragment.KEY_THEME_MODE, mode).apply()
                    AppCompatDelegate.setDefaultNightMode(mode)
                }
            }
            nightModeChips[mode] = chip
            binding.chipGroupNightMode.addView(chip)
        }
    }

    private fun setupThemeColorChips() {
        val ctx = requireContext()
        val density = resources.displayMetrics.density
        binding.chipGroupThemeColor.removeAllViews()
        themeColorChips.clear()

        val choices = buildList {
            add(QuickColorChoice.BRAND to R.string.settings_theme_source_brand)
            if (CairnTheme.isSystemSourceAvailable) {
                add(QuickColorChoice.SYSTEM to R.string.settings_theme_source_system)
            }
            add(QuickColorChoice.COVER to R.string.settings_theme_mode_cover)
        }

        for ((choice, labelRes) in choices) {
            val chip = createChoiceChip(ctx, getString(labelRes), density)
            chip.setOnClickListener {
                val act = activity?.takeIf { !it.isFinishing && !it.isDestroyed } ?: return@setOnClickListener
                val (x, y) = chip.centerOnScreen()
                when (choice) {
                    QuickColorChoice.BRAND ->
                        CairnTheme.setThemeColorMode(act, x, y, CairnTheme.Source.BRAND, false)

                    QuickColorChoice.SYSTEM ->
                        CairnTheme.setThemeColorMode(act, x, y, CairnTheme.Source.SYSTEM, false)

                    QuickColorChoice.COVER ->
                        CairnTheme.setThemeColorMode(act, x, y, CairnTheme.source, true)
                }
                syncThemeColorSelection()
            }
            themeColorChips[choice] = chip
            binding.chipGroupThemeColor.addView(chip)
        }
    }

    private fun createChoiceChip(ctx: Context, label: String, density: Float): Chip = Chip(ctx).apply {
        id = View.generateViewId()
        setChipDrawable(
            ChipDrawable.createFromAttributes(
                ctx,
                null,
                0,
                com.google.android.material.R.style.Widget_MaterialComponents_Chip_Choice
            )
        )
        text = label
        isCheckable = true
        isCheckedIconVisible = false
        minimumHeight = (48 * density).toInt()
        CairnThemeControls.applyChoiceChipStyle(this, ctx)
    }

    private fun populateRegistryToggles() {
        val ctx = context ?: return
        val onboardingHost = host ?: return
        toggleHandles.clear()
        binding.appearanceTogglesContainer.removeAllViews()
        binding.experienceTogglesContainer.removeAllViews()

        populateToggleGroup(
            ctx = ctx,
            onboardingHost = onboardingHost,
            group = QuickPreferenceGroup.APPEARANCE,
            container = binding.appearanceTogglesContainer
        )
        populateToggleGroup(
            ctx = ctx,
            onboardingHost = onboardingHost,
            group = QuickPreferenceGroup.EXPERIENCE,
            container = binding.experienceTogglesContainer
        )
    }

    private fun populateToggleGroup(
        ctx: Context,
        onboardingHost: OnboardingHost,
        group: QuickPreferenceGroup,
        container: ViewGroup
    ) {
        for (option in OnboardingQuickPreferences.optionsFor(group)) {
            if (!option.isVisible(ctx, onboardingHost.locator)) continue
            val handle = SettingsUi.addSwitchRow(
                container = container,
                iconRes = option.iconRes,
                title = getString(option.titleRes),
                summary = getString(option.summaryRes),
                initialChecked = option.isChecked(ctx, onboardingHost.locator)
            ) { _, nextChecked, rowHandle ->
                option.onToggle(ctx, onboardingHost.locator, nextChecked)
                rowHandle.setChecked(option.isChecked(ctx, onboardingHost.locator))
            }
            toggleHandles[option.id] = option to handle
        }
    }

    private fun applyThemeColors(restyleChips: Boolean) {
        val ctx = context ?: return
        val primary = CairnTheme.color(ctx, R.color.cairn_primary)
        val divider = CairnTheme.color(ctx, R.color.cairn_divider)
        val textPrimary = CairnTheme.color(ctx, R.color.cairn_text_primary)

        binding.tvPrefsTitle.setTextColor(textPrimary)
        binding.headerAppearance.setTextColor(primary)
        binding.headerExperience.setTextColor(primary)
        binding.dividerPrefsExperience.setBackgroundColor(divider)

        if (restyleChips) {
            nightModeChips.values.forEach { CairnThemeControls.applyChoiceChipStyle(it, ctx) }
            themeColorChips.values.forEach { CairnThemeControls.applyChoiceChipStyle(it, ctx) }
        }
    }

    private fun syncSelections() {
        syncNightModeSelection()
        syncThemeColorSelection()
        syncToggleStates()
    }

    private fun syncNightModeSelection() {
        val ctx = context ?: return
        val prefs = ctx.getSharedPreferences(MeFragment.PREFS_NAME, Context.MODE_PRIVATE)
        val mode = prefs.getInt(MeFragment.KEY_THEME_MODE, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        for ((key, chip) in nightModeChips) {
            val selected = key == mode
            if (chip.isChecked != selected) chip.isChecked = selected
        }
    }

    private fun syncThemeColorSelection() {
        val activeChoice: QuickColorChoice? = when {
            CairnTheme.coverEnabled -> QuickColorChoice.COVER
            CairnTheme.source == CairnTheme.Source.SYSTEM -> QuickColorChoice.SYSTEM
            CairnTheme.source == CairnTheme.Source.BRAND -> QuickColorChoice.BRAND
            else -> null
        }
        for ((choice, chip) in themeColorChips) {
            val selected = choice == activeChoice
            if (chip.isChecked != selected) chip.isChecked = selected
        }
    }

    private fun syncToggleStates() {
        val ctx = context ?: return
        val onboardingHost = host ?: return
        for ((_, pair) in toggleHandles) {
            val (option, handle) = pair
            handle.setChecked(option.isChecked(ctx, onboardingHost.locator))
        }
    }

    override fun onDestroyView() {
        CairnTheme.removeListener(themeListener)
        CairnTypography.removeListener(typographyListener)
        _binding = null
        super.onDestroyView()
    }
}
