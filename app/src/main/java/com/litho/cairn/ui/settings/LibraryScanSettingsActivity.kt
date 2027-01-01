package com.litho.cairn.ui.settings

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipDrawable
import com.google.android.material.slider.Slider
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.litho.cairn.R
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.data.local.ScanConfig
import com.litho.cairn.data.local.ScanPreferences
import com.litho.cairn.databinding.ActivityLibraryScanSettingsBinding
import com.litho.cairn.theme.CairnAlertDialogBuilder
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.ui.common.CairnFeedback
import com.litho.cairn.ui.common.CairnMotion
import com.litho.cairn.ui.common.CairnThemeControls
import com.litho.cairn.ui.common.TrackActionsHelper
import com.litho.cairn.ui.common.enableSeamlessEdgeToEdge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Dedicated MD2 settings screen for configuring local library scan duration thresholds,
 * excluded folders, and excluded keywords.
 */
class LibraryScanSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLibraryScanSettingsBinding
    private lateinit var locator: CairnServiceLocator
    private var rulesDirty = false
    private var suppressSliderCallback = false
    private var suppressKeywordsWatcher = false
    private val chipHighlightedStates = HashMap<String, Boolean>()

    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val granted = results[requiredAudioPermission()] == true || hasAudioPermission()
        if (granted) {
            triggerRescan(showMessage = true)
        } else {
            CairnFeedback.show(this, "未授予音频读取权限，无法扫描本地音乐")
        }
    }

    private val themeListener = CairnTheme.Listener {
        applyThemeColors()
        renderFolders(locator.scanPreferences.config.value)
        refreshPresetChipHighlights(animate = false)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableSeamlessEdgeToEdge()
        CairnMotion.configureSlidePageTarget(this)
        binding = ActivityLibraryScanSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        CairnTheme.markAmbientHost(binding.rootScanSettings)
        CairnTheme.addListener(themeListener)

        locator = CairnServiceLocator.get(this)

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootScanSettings) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.appBarLayout.updatePadding(top = bars.top)
            binding.scrollScanSettings.updatePadding(bottom = bars.bottom)
            insets
        }

        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.toolbar.setOnMenuItemClickListener { item ->
            if (item.itemId == R.id.action_scan_more) {
                val anchor = binding.toolbar.findViewById<View>(R.id.action_scan_more) ?: binding.toolbar
                TrackActionsHelper.createOverflowMenu(this, anchor)
                    .addItem(R.string.settings_scan_reset_rules, iconRes = R.drawable.ic_refresh, destructive = true) {
                        confirmResetRules()
                    }
                    .show()
                true
            } else {
                false
            }
        }

        setupDurationControls()
        setupFolderControls()
        setupKeywordControls()
        binding.btnRescanNow.setOnClickListener {
            saveKeywordsFromInput()
            if (hasAudioPermission()) {
                triggerRescan(showMessage = true)
            } else {
                audioPermissionLauncher.launch(arrayOf(requiredAudioPermission()))
            }
        }

        applyThemeColors()
        renderAll(locator.scanPreferences.config.value)
    }

    private fun applyThemeColors() {
        val primary = CairnTheme.color(this, R.color.cairn_primary)
        val divider = CairnTheme.color(this, R.color.cairn_divider)
        binding.headerDuration.setTextColor(primary)
        binding.headerFolders.setTextColor(primary)
        binding.headerKeywords.setTextColor(primary)
        binding.dividerDuration.setBackgroundColor(divider)
        binding.dividerFolders.setBackgroundColor(divider)
        binding.dividerKeywords.setBackgroundColor(divider)

        CairnThemeControls.applySliderStyle(binding.sliderMinDuration, this)
        CairnThemeControls.applyTextInputStyle(binding.inputLayoutKeywords, binding.editKeywords, this)
        CairnThemeControls.applyOutlinedButtonStyle(binding.btnPickFolders, this)
        CairnThemeControls.applyOutlinedButtonStyle(binding.btnAddFolderManual, this)
        CairnThemeControls.applyContainedButtonStyle(binding.btnRescanNow, this)
    }

    private fun setupDurationControls() {
        binding.sliderMinDuration.addOnChangeListener { _, value, fromUser ->
            if (suppressSliderCallback || !fromUser) return@addOnChangeListener
            updateDurationSummaryText(value.toInt().coerceIn(0, SLIDER_MAX_SEC))
        }
        binding.sliderMinDuration.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) = Unit
            override fun onStopTrackingTouch(slider: Slider) {
                val sec = slider.value.toInt().coerceIn(0, SLIDER_MAX_SEC)
                locator.scanPreferences.setMinDurationSec(sec)
                markDirty()
                updateDurationSummaryText(sec)
            }
        })
    }

    private fun setupFolderControls() {
        binding.btnPickFolders.setOnClickListener {
            showPickFoldersDialog()
        }
        binding.btnAddFolderManual.setOnClickListener {
            showAddFolderManualDialog()
        }
    }

    private fun setupKeywordControls() {
        binding.chipGroupKeywordPresets.removeAllViews()
        for (preset in ScanPreferences.RECORDING_KEYWORD_PRESETS) {
            val chip = Chip(this).apply {
                setChipDrawable(
                    ChipDrawable.createFromAttributes(
                        this@LibraryScanSettingsActivity,
                        null,
                        0,
                        com.google.android.material.R.style.Widget_MaterialComponents_Chip_Action
                    )
                )
                text = preset
                isCheckable = false
                isCheckedIconVisible = false
                minimumHeight = (48 * resources.displayMetrics.density).toInt()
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
                    refreshPresetChipHighlights(animate = true)
                }
            }
        })
    }

    private fun togglePresetInInput(preset: String) {
        val current = parseKeywords(binding.editKeywords.text?.toString().orEmpty()).toMutableList()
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
        refreshPresetChipHighlights(animate = true)
    }

    private fun saveKeywordsFromInput() {
        val parsed = parseKeywords(binding.editKeywords.text?.toString().orEmpty()).toSet()
        if (parsed != locator.scanPreferences.config.value.excludedKeywords) {
            locator.scanPreferences.setExcludedKeywords(parsed)
            markDirty()
        }
    }

    private fun refreshPresetChipHighlights(animate: Boolean) {
        val activeLower = parseKeywords(binding.editKeywords.text?.toString().orEmpty())
            .map { it.lowercase() }
            .toSet()
        for (i in 0 until binding.chipGroupKeywordPresets.childCount) {
            val chip = binding.chipGroupKeywordPresets.getChildAt(i) as? Chip ?: continue
            val label = chip.text?.toString().orEmpty()
            val key = label.lowercase()
            val included = key in activeLower
            val previous = chipHighlightedStates[key]
            if (animate && previous == included) {
                continue
            }
            chipHighlightedStates[key] = included
            if (animate) {
                CairnThemeControls.animateTagChipStyle(chip, this, highlighted = included)
            } else {
                CairnThemeControls.applyTagChipStyle(chip, this, highlighted = included)
            }
        }
    }

    private fun renderAll(config: ScanConfig) {
        renderDuration(config)
        renderFolders(config)
        renderKeywords(config)
    }

    private fun renderDuration(config: ScanConfig) {
        val sec = config.minDurationSec
        updateDurationSummaryText(sec)
        suppressSliderCallback = true
        binding.sliderMinDuration.value = sec.coerceIn(0, SLIDER_MAX_SEC).toFloat()
        suppressSliderCallback = false
    }

    private fun updateDurationSummaryText(sec: Int) {
        binding.textDurationSummary.text = if (sec <= 0) {
            "当前：不限制时长（扫描全部音频文件）"
        } else {
            "当前：自动过滤短于 $sec 秒的音频文件"
        }
    }

    private fun renderFolders(config: ScanConfig) {
        val container = binding.excludedFoldersContainer
        container.removeAllViews()
        val folders = config.excludedFolders.sortedWith { a, b -> a.compareTo(b, ignoreCase = true) }
        binding.textExcludedFoldersEmpty.visibility = if (folders.isEmpty()) View.VISIBLE else View.GONE
        val inflater = LayoutInflater.from(this)
        val primaryCsl = CairnTheme.colorStateList(this, R.color.cairn_primary)
        val secondaryCsl = CairnTheme.colorStateList(this, R.color.cairn_text_secondary)
        val textPrimary = CairnTheme.color(this, R.color.cairn_text_primary)
        val textSecondary = CairnTheme.color(this, R.color.cairn_text_secondary)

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
                    locator.scanPreferences.removeExcludedFolder(folder)
                    markDirty()
                    renderFolders(locator.scanPreferences.config.value)
                }
            }
            container.addView(row)
        }
    }

    private fun renderKeywords(config: ScanConfig) {
        val sorted = config.excludedKeywords.sortedWith { a, b -> a.compareTo(b, ignoreCase = true) }
        val formatted = sorted.joinToString(", ")
        suppressKeywordsWatcher = true
        binding.editKeywords.setText(formatted)
        binding.editKeywords.setSelection(formatted.length)
        suppressKeywordsWatcher = false
        refreshPresetChipHighlights(animate = false)
    }

    private fun showPickFoldersDialog() {
        lifecycleScope.launch {
            val discovered = if (hasAudioPermission()) {
                withContext(Dispatchers.IO) {
                    locator.localScanner.discoverAllFolders()
                }
            } else {
                emptyList()
            }
            val currentExcluded = locator.scanPreferences.config.value.excludedFolders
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

            CairnAlertDialogBuilder(this@LibraryScanSettingsActivity)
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
                    locator.scanPreferences.setExcludedFolders(next)
                    markDirty()
                    renderFolders(locator.scanPreferences.config.value)
                }
                .show()
        }
    }

    private fun showAddFolderManualDialog() {
        val density = resources.displayMetrics.density
        val padH = (24 * density).toInt()
        val padTop = (8 * density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padTop, padH, 0)
        }
        val inputLayout = TextInputLayout(
            this,
            null,
            com.google.android.material.R.attr.textInputOutlinedStyle
        ).apply {
            hint = getString(R.string.settings_scan_add_folder_hint)
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
        }
        val editText = TextInputEditText(inputLayout.context).apply {
            isSingleLine = true
        }
        inputLayout.addView(editText)
        CairnThemeControls.applyTextInputStyle(inputLayout, editText, this)
        container.addView(inputLayout)

        val dialog = CairnAlertDialogBuilder(this)
            .setTitle("添加排除文件夹")
            .setView(container)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_confirm) { _, _ ->
                val raw = editText.text?.toString().orEmpty()
                if (locator.scanPreferences.addExcludedFolder(raw)) {
                    markDirty()
                    renderFolders(locator.scanPreferences.config.value)
                } else {
                    CairnFeedback.show(this, "路径为空或已存在于排除列表")
                }
            }
            .create()
        dialog.setOnShowListener {
            CairnThemeControls.applyTextInputStyle(inputLayout, editText, this)
        }
        dialog.show()
    }

    private fun confirmResetRules() {
        CairnAlertDialogBuilder(this)
            .setTitle(R.string.settings_scan_reset_rules)
            .setMessage("将最短时长恢复为默认 10 秒，并清空所有排除文件夹和关键词。")
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_confirm) { _, _ ->
                locator.scanPreferences.setMinDurationSec(ScanPreferences.DEFAULT_MIN_DURATION_SEC)
                locator.scanPreferences.setExcludedFolders(emptySet())
                locator.scanPreferences.setExcludedKeywords(emptySet())
                markDirty()
                renderAll(locator.scanPreferences.config.value)
                CairnFeedback.show(this, "已恢复默认扫描规则")
            }
            .show()
    }

    private fun markDirty() {
        rulesDirty = true
    }

    private fun triggerRescan(showMessage: Boolean) {
        rulesDirty = false
        lifecycleScope.launch {
            val count = locator.repository.scanLocalLibrary()
            if (showMessage && !isDestroyed && !isFinishing) {
                CairnFeedback.show(this@LibraryScanSettingsActivity, "扫描完成，共发现 $count 首本地歌曲")
            }
        }
    }

    private fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, requiredAudioPermission()) == PackageManager.PERMISSION_GRANTED

    private fun requiredAudioPermission(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }

    override fun finish() {
        if (rulesDirty && hasAudioPermission()) {
            rulesDirty = false
            val repo = locator.repository
            CoroutineScope(Dispatchers.IO).launch {
                runCatching { repo.scanLocalLibrary() }
            }
        }
        super.finish()
        CairnMotion.finishSlidePage(this)
    }

    override fun onDestroy() {
        CairnTheme.removeListener(themeListener)
        super.onDestroy()
    }

    companion object {
        private const val SLIDER_MAX_SEC = 180
        private val KEYWORD_SPLIT_REGEX = Regex("[,，;；\\n\\r]+")

        internal fun parseKeywords(raw: String): List<String> {
            val result = LinkedHashSet<String>()
            val seenLower = HashSet<String>()
            for (part in raw.split(KEYWORD_SPLIT_REGEX)) {
                val clean = part.trim()
                if (clean.isEmpty()) continue
                val key = clean.lowercase()
                if (seenLower.add(key)) {
                    result.add(clean)
                }
            }
            return result.toList()
        }

        fun createIntent(context: Context): Intent =
            Intent(context, LibraryScanSettingsActivity::class.java)
    }
}
