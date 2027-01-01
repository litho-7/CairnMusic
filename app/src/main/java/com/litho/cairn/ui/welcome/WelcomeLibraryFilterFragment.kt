package com.litho.cairn.ui.welcome

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipDrawable
import com.google.android.material.slider.Slider
import com.litho.cairn.R
import com.litho.cairn.data.local.ScanConfig
import com.litho.cairn.data.local.ScanPreferences
import com.litho.cairn.databinding.FragmentWelcomeLibraryFilterBinding
import com.litho.cairn.theme.CairnAlertDialogBuilder
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnTypography
import com.litho.cairn.ui.common.CairnThemeControls
import com.litho.cairn.ui.common.TrackActionsHelper
import com.litho.cairn.ui.settings.LibraryScanSettingsActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Step 4: Library scan filter setup allowing users to configure minimum audio duration,
 * excluded recording keywords, and excluded folders before the initial library scan runs.
 */
class WelcomeLibraryFilterFragment : Fragment() {

    private var _binding: FragmentWelcomeLibraryFilterBinding? = null
    private val binding get() = _binding!!

    private val host: OnboardingHost?
        get() = activity as? OnboardingHost

    private var suppressSliderCallback = false
    private var suppressDurationChipCallback = false
    private var suppressKeywordsWatcher = false
    private var lastRenderedConfig: ScanConfig? = null
    private val durationChips = LinkedHashMap<Int, Chip>()
    private val keywordChipStates = HashMap<String, Boolean>()

    private val themeListener = CairnTheme.Listener {
        if (_binding == null) return@Listener
        applyThemeColors(restyleDurationChips = true)
        val config = host?.locator?.scanPreferences?.config?.value ?: return@Listener
        renderFolders(config)
        refreshKeywordChipHighlights(animate = false)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentWelcomeLibraryFilterBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val ctx = requireContext()
        CairnTypography.markRole(binding.tvFilterTitle, CairnTypography.Role.SERIF_DISPLAY)
        ViewCompat.setAccessibilityHeading(binding.tvFilterTitle, true)

        setupDurationControls(ctx)
        setupKeywordControls(ctx)
        setupFolderControls()

        // Apply TextInputLayout styling once; its attach listener handles subsequent palette switches.
        CairnThemeControls.applyTextInputStyle(binding.inputLayoutKeywords, binding.editKeywords, ctx)
        applyThemeColors(restyleDurationChips = false)
        CairnTheme.addListener(themeListener)

        host?.locator?.scanPreferences?.config?.value?.let { config ->
            renderAll(config, animateHint = false)
            lastRenderedConfig = config
        }
        CairnTypography.applyToHierarchy(binding.root)
    }

    override fun onResume() {
        super.onResume()
        if (_binding == null) return
        updateFolderHintForPermission()
        val current = host?.locator?.scanPreferences?.config?.value ?: return
        if (current != lastRenderedConfig) {
            renderAll(current, animateHint = false)
            lastRenderedConfig = current
        }
    }

    private fun applyThemeColors(restyleDurationChips: Boolean) {
        val ctx = context ?: return
        val primary = CairnTheme.color(ctx, R.color.cairn_primary)
        val divider = CairnTheme.color(ctx, R.color.cairn_divider)
        val textPrimary = CairnTheme.color(ctx, R.color.cairn_text_primary)
        val textSecondary = CairnTheme.color(ctx, R.color.cairn_text_secondary)

        binding.tvFilterTitle.setTextColor(textPrimary)
        binding.headerDuration.setTextColor(primary)
        binding.headerKeywords.setTextColor(primary)
        binding.headerFolders.setTextColor(primary)
        binding.textFoldersNoPerm.setTextColor(textSecondary)
        binding.dividerFilterDuration.setBackgroundColor(divider)
        binding.dividerFilterKeywords.setBackgroundColor(divider)

        if (restyleDurationChips) {
            durationChips.values.forEach { chip ->
                CairnThemeControls.applyChoiceChipStyle(chip, ctx)
            }
        }
        CairnThemeControls.applySliderStyle(binding.sliderMinDuration, ctx)
        CairnThemeControls.applyOutlinedButtonStyle(binding.btnPickFolders, ctx)
        CairnThemeControls.applyOutlinedButtonStyle(binding.btnAddFolderManual, ctx)
    }

    private fun setupDurationControls(ctx: android.content.Context) {
        val density = resources.displayMetrics.density
        binding.chipGroupDurationPresets.removeAllViews()
        durationChips.clear()

        for (preset in OnboardingFilterPresets.DURATION_PRESETS) {
            val chip = Chip(ctx).apply {
                id = View.generateViewId()
                setChipDrawable(
                    ChipDrawable.createFromAttributes(
                        ctx,
                        null,
                        0,
                        com.google.android.material.R.style.Widget_MaterialComponents_Chip_Choice
                    )
                )
                text = preset.label
                isCheckable = true
                isCheckedIconVisible = false
                minimumHeight = (48 * density).toInt()
                setOnClickListener {
                    if (suppressDurationChipCallback) return@setOnClickListener
                    applyDurationSeconds(preset.seconds, fromSlider = false)
                }
            }
            CairnThemeControls.applyChoiceChipStyle(chip, ctx)
            durationChips[preset.seconds] = chip
            binding.chipGroupDurationPresets.addView(chip)
        }

        binding.sliderMinDuration.addOnChangeListener { _, value, fromUser ->
            if (suppressSliderCallback || !fromUser) return@addOnChangeListener
            val sec = value.toInt().coerceIn(0, SLIDER_MAX_SEC)
            updateDurationSummaryText(sec)
            syncDurationChipSelection(sec)
        }
        binding.sliderMinDuration.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) = Unit
            override fun onStopTrackingTouch(slider: Slider) {
                val sec = slider.value.toInt().coerceIn(0, SLIDER_MAX_SEC)
                applyDurationSeconds(sec, fromSlider = true)
            }
        })
    }

    private fun applyDurationSeconds(seconds: Int, fromSlider: Boolean) {
        val clamped = seconds.coerceIn(0, SLIDER_MAX_SEC)
        val scanPrefs = host?.locator?.scanPreferences
        scanPrefs?.setMinDurationSec(clamped)
        lastRenderedConfig = scanPrefs?.config?.value
        host?.markScanRulesModified()
        updateDurationSummaryText(clamped)
        syncDurationChipSelection(clamped)
        if (!fromSlider) {
            suppressSliderCallback = true
            binding.sliderMinDuration.value = clamped.toFloat()
            suppressSliderCallback = false
        }
    }

    private fun syncDurationChipSelection(seconds: Int) {
        suppressDurationChipCallback = true
        for ((presetSec, chip) in durationChips) {
            val shouldCheck = presetSec == seconds
            if (chip.isChecked != shouldCheck) {
                chip.isChecked = shouldCheck
            }
        }
        suppressDurationChipCallback = false
    }

    private fun setupKeywordControls(ctx: android.content.Context) {
        val density = resources.displayMetrics.density
        binding.chipGroupKeywordPresets.removeAllViews()
        keywordChipStates.clear()

        for (preset in ScanPreferences.RECORDING_KEYWORD_PRESETS) {
            val chip = Chip(ctx).apply {
                setChipDrawable(
                    ChipDrawable.createFromAttributes(
                        ctx,
                        null,
                        0,
                        com.google.android.material.R.style.Widget_MaterialComponents_Chip_Action
                    )
                )
                text = preset
                isCheckable = false
                isCheckedIconVisible = false
                minimumHeight = (48 * density).toInt()
                setOnClickListener {
                    togglePresetInInput(preset)
                }
            }
            binding.chipGroupKeywordPresets.addView(chip)
        }

        binding.editKeywords.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (!suppressKeywordsWatcher) {
                    saveKeywordsFromInput()
                    refreshKeywordChipHighlights(animate = true)
                }
            }
        })
    }

    private fun setupFolderControls() {
        updateFolderHintForPermission()
        binding.btnPickFolders.setOnClickListener { showPickFoldersDialog() }
        binding.btnAddFolderManual.setOnClickListener { showAddFolderManualDialog() }
    }

    private fun updateFolderHintForPermission() {
        val hasAudio = host?.hasAudioPermission() == true
        binding.textFoldersNoPerm.isVisible = !hasAudio
    }

    private fun togglePresetInInput(preset: String) {
        val current = LibraryScanSettingsActivity
            .parseKeywords(binding.editKeywords.text?.toString().orEmpty())
            .toMutableList()
        val existingIdx = current.indexOfFirst { it.equals(preset, ignoreCase = true) }
        if (existingIdx >= 0) {
            current.removeAt(existingIdx)
        } else {
            current.add(preset)
        }
        val formatted = current.joinToString(", ")
        suppressKeywordsWatcher = true
        binding.editKeywords.setText(formatted)
        binding.editKeywords.setSelection(formatted.length)
        suppressKeywordsWatcher = false
        saveKeywordsFromInput()
        refreshKeywordChipHighlights(animate = true)
    }

    private fun saveKeywordsFromInput() {
        val scanPrefs = host?.locator?.scanPreferences ?: return
        val parsed = LibraryScanSettingsActivity
            .parseKeywords(binding.editKeywords.text?.toString().orEmpty())
            .toSet()
        if (parsed != scanPrefs.config.value.excludedKeywords) {
            scanPrefs.setExcludedKeywords(parsed)
            lastRenderedConfig = scanPrefs.config.value
            host?.markScanRulesModified()
        }
    }

    private fun refreshKeywordChipHighlights(animate: Boolean) {
        val ctx = context ?: return
        val activeLower = LibraryScanSettingsActivity
            .parseKeywords(binding.editKeywords.text?.toString().orEmpty())
            .map { it.lowercase() }
            .toSet()
        for (i in 0 until binding.chipGroupKeywordPresets.childCount) {
            val chip = binding.chipGroupKeywordPresets.getChildAt(i) as? Chip ?: continue
            val key = chip.text?.toString().orEmpty().lowercase()
            val included = key in activeLower
            val previous = keywordChipStates[key]
            if (animate && previous == included) continue
            keywordChipStates[key] = included
            if (animate) {
                CairnThemeControls.animateTagChipStyle(chip, ctx, highlighted = included)
            } else {
                CairnThemeControls.applyTagChipStyle(chip, ctx, highlighted = included)
            }
        }
    }

    private fun renderAll(config: ScanConfig, animateHint: Boolean) {
        renderDuration(config)
        renderKeywords(config, animateHint = animateHint)
        renderFolders(config)
    }

    private fun renderDuration(config: ScanConfig) {
        val sec = config.minDurationSec.coerceIn(0, SLIDER_MAX_SEC)
        updateDurationSummaryText(sec)
        syncDurationChipSelection(sec)
        suppressSliderCallback = true
        binding.sliderMinDuration.value = sec.toFloat()
        suppressSliderCallback = false
    }

    private fun updateDurationSummaryText(sec: Int) {
        binding.textDurationSummary.text = if (sec <= 0) {
            "不限制时长"
        } else {
            "过滤短于 $sec 秒的音频"
        }
    }

    private fun renderKeywords(config: ScanConfig, animateHint: Boolean) {
        val sorted = config.excludedKeywords.sortedWith { a, b -> a.compareTo(b, ignoreCase = true) }
        val formatted = sorted.joinToString(", ")
        val currentText = binding.editKeywords.text?.toString().orEmpty()
        if (currentText != formatted) {
            val prevHintAnim = binding.inputLayoutKeywords.isHintAnimationEnabled
            if (!animateHint) {
                binding.inputLayoutKeywords.isHintAnimationEnabled = false
            }
            suppressKeywordsWatcher = true
            binding.editKeywords.setText(formatted)
            binding.editKeywords.setSelection(formatted.length)
            suppressKeywordsWatcher = false
            if (!animateHint) {
                binding.inputLayoutKeywords.isHintAnimationEnabled = prevHintAnim
            }
        }
        refreshKeywordChipHighlights(animate = false)
    }

    private fun renderFolders(config: ScanConfig) {
        val ctx = context ?: return
        val container = binding.excludedFoldersContainer
        container.removeAllViews()
        val folders = config.excludedFolders.sortedWith { a, b -> a.compareTo(b, ignoreCase = true) }
        binding.textExcludedFoldersEmpty.visibility = if (folders.isEmpty()) View.VISIBLE else View.GONE

        val inflater = LayoutInflater.from(ctx)
        val primaryCsl = CairnTheme.colorStateList(ctx, R.color.cairn_primary)
        val secondaryCsl = CairnTheme.colorStateList(ctx, R.color.cairn_text_secondary)
        val textPrimary = CairnTheme.color(ctx, R.color.cairn_text_primary)
        val textSecondary = CairnTheme.color(ctx, R.color.cairn_text_secondary)

        for (folder in folders) {
            val row = inflater.inflate(R.layout.item_excluded_folder, container, false)
            val norm = ScanPreferences.normalizeFolderPath(folder)
            val leaf = norm.substringAfterLast('/', norm)
            row.findViewById<ImageView>(R.id.folderIcon).imageTintList = primaryCsl
            row.findViewById<TextView>(R.id.folderName).apply {
                text = leaf
                setTextColor(textPrimary)
            }
            row.findViewById<TextView>(R.id.folderPath).apply {
                text = norm
                visibility = if (leaf == norm) View.GONE else View.VISIBLE
                setTextColor(textSecondary)
            }
            row.findViewById<ImageButton>(R.id.btnRemoveFolder).apply {
                imageTintList = secondaryCsl
                setOnClickListener {
                    val scanPrefs = host?.locator?.scanPreferences ?: return@setOnClickListener
                    scanPrefs.removeExcludedFolder(folder)
                    lastRenderedConfig = scanPrefs.config.value
                    host?.markScanRulesModified()
                    renderFolders(scanPrefs.config.value)
                }
            }
            CairnTypography.applyToHierarchy(row)
            container.addView(row)
        }
    }

    private fun showPickFoldersDialog() {
        val ctx = context ?: return
        val onboardingHost = host ?: return
        if (!onboardingHost.hasAudioPermission()) {
            onboardingHost.showOnboardingFeedback("尚未授予音频权限，可先手动添加排除目录")
            showAddFolderManualDialog()
            return
        }
        viewLifecycleOwner.lifecycleScope.launch {
            val discovered = withContext(Dispatchers.IO) {
                onboardingHost.locator.localScanner.discoverAllFolders()
            }
            if (_binding == null || !isAdded) return@launch
            val currentExcluded = onboardingHost.locator.scanPreferences.config.value.excludedFolders
            val merged = LinkedHashSet<String>().apply {
                addAll(currentExcluded.sortedWith { a, b -> a.compareTo(b, ignoreCase = true) })
                addAll(discovered)
            }.toList()

            if (merged.isEmpty()) {
                showAddFolderManualDialog()
                return@launch
            }

            val lowerExcluded = currentExcluded.map { it.lowercase() }.toSet()
            val labels = merged.map { path ->
                val norm = ScanPreferences.normalizeFolderPath(path)
                val leaf = norm.substringAfterLast('/', norm)
                if (leaf == norm) norm else "$leaf\n$norm"
            }.toTypedArray()
            val checked = BooleanArray(merged.size) { idx ->
                merged[idx].lowercase() in lowerExcluded
            }

            CairnAlertDialogBuilder(ctx)
                .setTitle(R.string.settings_scan_pick_folders)
                .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                    checked[which] = isChecked
                }
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.action_confirm) { _, _ ->
                    val next = LinkedHashSet<String>()
                    for (i in merged.indices) {
                        if (checked[i]) next.add(merged[i])
                    }
                    val scanPrefs = onboardingHost.locator.scanPreferences
                    scanPrefs.setExcludedFolders(next)
                    lastRenderedConfig = scanPrefs.config.value
                    onboardingHost.markScanRulesModified()
                    renderFolders(scanPrefs.config.value)
                }
                .show()
        }
    }

    private fun showAddFolderManualDialog() {
        val ctx = context ?: return
        val onboardingHost = host ?: return
        val (container, editText, inputLayout) = TrackActionsHelper.createOutlinedInputView(
            context = ctx,
            hint = getString(R.string.settings_scan_add_folder_hint),
            singleLine = true
        )
        val dialog = CairnAlertDialogBuilder(ctx)
            .setTitle("添加排除文件夹")
            .setView(container)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_confirm, null)
            .create()
        dialog.setOnShowListener {
            CairnThemeControls.applyTextInputStyle(inputLayout, editText, ctx)
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val raw = editText.text?.toString().orEmpty()
                if (raw.trim().isEmpty()) {
                    inputLayout.error = "请输入文件夹名称或路径"
                    return@setOnClickListener
                }
                inputLayout.error = null
                val scanPrefs = onboardingHost.locator.scanPreferences
                if (scanPrefs.addExcludedFolder(raw)) {
                    lastRenderedConfig = scanPrefs.config.value
                    onboardingHost.markScanRulesModified()
                    renderFolders(scanPrefs.config.value)
                    dialog.dismiss()
                } else {
                    inputLayout.error = "该目录已存在于排除列表"
                }
            }
        }
        dialog.show()
    }

    override fun onDestroyView() {
        saveKeywordsFromInput()
        CairnTheme.removeListener(themeListener)
        lastRenderedConfig = null
        _binding = null
        super.onDestroyView()
    }

    companion object {
        private const val SLIDER_MAX_SEC = 180
    }
}
