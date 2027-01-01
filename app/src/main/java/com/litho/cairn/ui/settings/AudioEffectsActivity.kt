package com.litho.cairn.ui.settings

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Rect
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.core.widget.NestedScrollView
import androidx.interpolator.view.animation.FastOutLinearInInterpolator
import androidx.interpolator.view.animation.LinearOutSlowInInterpolator
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipDrawable
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.litho.cairn.R
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.databinding.ActivityAudioEffectsBinding
import com.litho.cairn.player.AudioEffectsConfig
import com.litho.cairn.player.CustomEqPreset
import com.litho.cairn.player.EqPreset
import com.litho.cairn.player.LoudnessTarget
import com.litho.cairn.theme.CairnAlertDialogBuilder
import com.litho.cairn.theme.CairnBottomSheetDialog
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnTypography
import com.litho.cairn.theme.cairnThemed
import com.litho.cairn.ui.common.CairnBlockRevealTextView
import com.litho.cairn.ui.common.CairnFeedback
import com.litho.cairn.ui.common.CairnMotion
import com.litho.cairn.ui.common.CairnThemeControls
import com.litho.cairn.ui.common.TrackActionsHelper
import com.litho.cairn.ui.common.enableSeamlessEdgeToEdge
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/**
 * Dedicated flat MD2 audio effects screen ordered from top to bottom:
 * 1. Anchored 0..150% music volume slider
 * 2. Loudness normalization toggle
 * 3. Collapsible 10-band continuous graphic equalizer with unified scheme management
 */
class AudioEffectsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityAudioEffectsBinding
    private lateinit var locator: CairnServiceLocator

    private val presetChips = LinkedHashMap<String, Chip>()
    private val presetChipStates = HashMap<Chip, Boolean>()
    private var renderedCustomSignature: String? = null

    private var syncingUi = false
    private var isDraggingBand = false
    private var lastNonZeroVolumePercent = AudioEffectsConfig.DEFAULT_VOLUME_PERCENT
    private var eqExpandedTarget: Boolean? = null
    private var eqExpandProgress: Float = 0f
    private var eqExpandAnimator: ValueAnimator? = null
    private val eqClipRect = Rect()
    private val eqEnterInterpolator = LinearOutSlowInInterpolator()
    private val eqExitInterpolator = FastOutLinearInInterpolator()

    // Inline curve-editing session for any scheme (built-in or user-created).
    private var editingSchemeId: String? = null
    private var editingSchemeOrigBands: List<Float>? = null

    private var activeManageSheet: CairnBottomSheetDialog? = null
    private var refreshManageSheetContent: (() -> Unit)? = null

    private val themeListener = CairnTheme.Listener {
        val cfg = locator.audioEffectsPreferences.config.value
        applyThemeColors(cfg)
        syncPresetChips(cfg, animate = false)
        refreshManageSheetContent?.invoke()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableSeamlessEdgeToEdge()
        CairnMotion.configureSlidePageTarget(this)
        binding = ActivityAudioEffectsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        CairnTheme.markAmbientHost(binding.rootAudioEffects)
        CairnTheme.addListener(themeListener)

        locator = CairnServiceLocator.get(this)

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootAudioEffects) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.appBarLayout.updatePadding(top = bars.top)
            binding.scrollAudioEffects.updatePadding(bottom = bars.bottom)
            insets
        }

        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.toolbar.setOnMenuItemClickListener { item ->
            if (item.itemId == R.id.action_audio_more) {
                val anchor = binding.toolbar.findViewById<View>(R.id.action_audio_more) ?: binding.toolbar
                val menu = TrackActionsHelper.createOverflowMenu(this, anchor)
                if (locator.audioEffectsPreferences.config.value.equalizerEnabled) {
                    menu.addItem(
                        titleRes = R.string.audio_effects_eq_save_current,
                        iconRes = R.drawable.ic_add
                    ) {
                        showSavePresetDialog()
                    }
                }
                menu.addItem(
                    titleRes = R.string.audio_effects_eq_manage_title,
                    iconRes = R.drawable.ic_equalizer
                ) {
                    showCustomPresetsSheet()
                }
                menu.addDivider()
                menu.addItem(
                    titleRes = R.string.audio_effects_reset_action,
                    iconRes = R.drawable.ic_refresh,
                    destructive = true
                ) {
                    confirmResetAll()
                }
                menu.show()
                true
            } else {
                false
            }
        }

        setupVolumeControls()
        setupLoudnessControls()
        setupEqualizerControls()

        val initial = locator.audioEffectsPreferences.config.value
        val initialSchemes = locator.audioEffectsPreferences.customPresets.value
        if (initial.musicVolumePercent > 0) {
            lastNonZeroVolumePercent = initial.musicVolumePercent
        }
        rebuildPresetChipsIfNeeded(initialSchemes, initial, animateChips = false)
        applyThemeColors(initial)
        renderConfig(initial, animateBands = false, animateUi = false)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    locator.audioEffectsPreferences.config.collect { cfg ->
                        renderConfig(cfg, animateBands = false, animateUi = true)
                        refreshManageSheetContent?.invoke()
                    }
                }
                launch {
                    locator.audioEffectsPreferences.customPresets.collect { schemeList ->
                        val cfg = locator.audioEffectsPreferences.config.value
                        if (editingSchemeId != null && schemeList.none { it.id == editingSchemeId }) {
                            clearCurveEditMode(revertBands = false)
                        }
                        rebuildPresetChipsIfNeeded(schemeList, cfg, animateChips = false)
                        if (!isDraggingBand) {
                            updateEqSubtitle(cfg, animateReveal = true)
                        }
                        refreshManageSheetContent?.invoke()
                    }
                }
            }
        }
    }

    private fun confirmResetAll() {
        CairnAlertDialogBuilder(this)
            .setTitle(R.string.audio_effects_reset_confirm_title)
            .setMessage(R.string.audio_effects_reset_confirm_message)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.audio_effects_reset) { _, _ ->
                clearCurveEditMode(revertBands = false)
                locator.audioEffectsPreferences.resetAll()
                binding.equalizerBandView.setBands(EqPreset.FLAT.bandsDb, animate = true)
                binding.sliderMusicVolume.setVolumePercent(AudioEffectsConfig.DEFAULT_VOLUME_PERCENT, animate = true)
                CairnFeedback.show(this, "已重置音效")
            }
            .show()
    }

    private fun applyThemeColors(cfg: AudioEffectsConfig) {
        updateVolumeReadoutColor(cfg.musicVolumePercent)
        binding.tvEqActiveBand.setTextColor(
            CairnTheme.color(
                this,
                if (cfg.equalizerEnabled) R.color.cairn_secondary_text else R.color.cairn_text_secondary
            )
        )
        binding.btnManageEqPresets.setTextColor(CairnTheme.color(this, R.color.cairn_secondary_text))
        binding.tvEqEditStatus.setTextColor(CairnTheme.color(this, R.color.cairn_secondary_text))
        binding.btnEqEditCancel.setTextColor(CairnTheme.color(this, R.color.cairn_text_secondary))
        binding.btnEqEditSave.setTextColor(CairnTheme.color(this, R.color.cairn_primary))
    }

    private fun setupVolumeControls() {
        binding.sliderMusicVolume.onVolumeChanged = { percent, fromUser ->
            if (fromUser && !syncingUi) {
                if (percent > 0) {
                    lastNonZeroVolumePercent = percent
                }
                locator.audioEffectsPreferences.setMusicVolumePercent(percent)
            }
        }
        binding.btnVolumeMute.setOnClickListener {
            val current = locator.audioEffectsPreferences.config.value.musicVolumePercent
            val target = if (current > 0) {
                lastNonZeroVolumePercent = current
                0
            } else {
                lastNonZeroVolumePercent.coerceIn(10, AudioEffectsConfig.MAX_VOLUME_PERCENT)
            }
            binding.sliderMusicVolume.setVolumePercent(target, animate = true)
            locator.audioEffectsPreferences.setMusicVolumePercent(target)
        }
    }

    private fun setupLoudnessControls() {
        binding.switchLoudness.setOnCheckedChangeListener { _, isChecked ->
            if (syncingUi) return@setOnCheckedChangeListener
            if (isChecked) {
                locator.audioEffectsPreferences.setLoudnessTarget(LoudnessTarget.NORMAL)
            }
            locator.audioEffectsPreferences.setLoudnessEnabled(isChecked)
        }
        binding.rowLoudnessSwitch.setOnClickListener {
            binding.switchLoudness.toggle()
        }
    }

    private fun setupEqualizerControls() {
        binding.btnManageEqPresets.setOnClickListener {
            showCustomPresetsSheet()
        }
        binding.btnEqEditCancel.setOnClickListener {
            clearCurveEditMode(revertBands = true)
        }
        binding.btnEqEditSave.setOnClickListener {
            val targetId = editingSchemeId ?: return@setOnClickListener
            val updated = locator.audioEffectsPreferences.overwriteCustomPresetWithCurrent(targetId)
            clearCurveEditMode(revertBands = false)
            if (updated != null) {
                CairnFeedback.show(this, "已保存「${updated.name}」曲线")
            }
        }

        binding.switchEqualizer.setOnCheckedChangeListener { _, isChecked ->
            if (syncingUi) return@setOnCheckedChangeListener
            if (!isChecked) {
                clearCurveEditMode(revertBands = true)
            }
            locator.audioEffectsPreferences.setEqualizerEnabled(isChecked)
        }
        binding.rowEqSwitch.setOnClickListener {
            binding.switchEqualizer.toggle()
        }

        binding.equalizerBandView.onBandChanged = { index, gainDb ->
            locator.audioEffectsPreferences.setBandGain(index, gainDb, keepPresetId = editingSchemeId)
        }
        binding.equalizerBandView.onActiveBandChanged = { index, gainDb ->
            isDraggingBand = index != null
            if (index != null && gainDb != null) {
                val freqLabel = formatFreqLabel(AudioEffectsConfig.BAND_FREQUENCIES_HZ[index])
                val sign = if (gainDb > 0f) "+" else ""
                binding.tvEqActiveBand.setTextImmediate(
                    String.format(Locale.US, "%s · %s%.1f dB", freqLabel, sign, gainDb)
                )
            } else {
                updateEqSubtitle(locator.audioEffectsPreferences.config.value, animateReveal = false)
            }
        }
    }

    private fun startCurveEditMode(scheme: CustomEqPreset) {
        editingSchemeId = scheme.id
        editingSchemeOrigBands = scheme.normalizedBands
        locator.audioEffectsPreferences.applyCustomPreset(scheme.id)
        binding.equalizerBandView.setBands(scheme.normalizedBands, animate = true)
        binding.tvEqEditStatus.text = "正在编辑「${scheme.name}」"
        binding.eqEditBanner.visibility = View.VISIBLE
    }

    private fun clearCurveEditMode(revertBands: Boolean) {
        val prevId = editingSchemeId
        val prevBands = editingSchemeOrigBands
        editingSchemeId = null
        editingSchemeOrigBands = null
        binding.eqEditBanner.visibility = View.GONE
        if (revertBands && prevId != null && prevBands != null) {
            locator.audioEffectsPreferences.setAllBands(
                gainsDb = prevBands,
                presetId = prevId,
                enabled = locator.audioEffectsPreferences.config.value.equalizerEnabled
            )
            binding.equalizerBandView.setBands(prevBands, animate = true)
        }
    }

    private fun rebuildPresetChipsIfNeeded(
        schemes: List<CustomEqPreset>,
        cfg: AudioEffectsConfig,
        animateChips: Boolean
    ) {
        val signature = schemes.joinToString("|") { "${it.id}:${it.name}" }
        if (signature == renderedCustomSignature && presetChips.isNotEmpty()) return
        renderedCustomSignature = signature

        presetChips.clear()
        presetChipStates.clear()
        binding.chipGroupEqPresets.removeAllViews()

        // Order: All managed schemes (editable built-ins + custom schemes), with "自定义" at the very end.
        for (scheme in schemes) {
            addSchemePresetChip(scheme)
        }
        addCustomScratchChip()

        syncPresetChips(cfg, animate = animateChips)
    }

    private fun addSchemePresetChip(scheme: CustomEqPreset) {
        val chip = createBasePresetChip(scheme.name).apply {
            setOnClickListener {
                if (editingSchemeId != null && editingSchemeId != scheme.id) {
                    clearCurveEditMode(revertBands = true)
                }
                locator.audioEffectsPreferences.applyCustomPreset(scheme.id)?.let { applied ->
                    binding.equalizerBandView.setBands(applied.normalizedBands, animate = true)
                }
            }
            setOnLongClickListener { view ->
                showSchemeItemMenu(anchor = view, scheme = scheme, sheetToDismissOnEdit = null, feedbackHost = null)
                true
            }
        }
        presetChips[scheme.id] = chip
        binding.chipGroupEqPresets.addView(chip)
    }

    private fun addCustomScratchChip() {
        val chip = createBasePresetChip(EqPreset.CUSTOM.label).apply {
            setOnClickListener {
                if (editingSchemeId != null) {
                    clearCurveEditMode(revertBands = true)
                }
                locator.audioEffectsPreferences.applyPreset(EqPreset.CUSTOM)
                val targetBands = locator.audioEffectsPreferences.config.value.normalizedBands
                binding.equalizerBandView.setBands(targetBands, animate = true)
            }
        }
        presetChips[EqPreset.CUSTOM.id] = chip
        binding.chipGroupEqPresets.addView(chip)
    }

    private fun createBasePresetChip(label: String): Chip {
        val density = resources.displayMetrics.density
        return Chip(this).apply {
            setChipDrawable(
                ChipDrawable.createFromAttributes(
                    this@AudioEffectsActivity,
                    null,
                    0,
                    com.google.android.material.R.style.Widget_MaterialComponents_Chip_Action
                )
            )
            text = label
            isCheckable = false
            isCheckedIconVisible = false
            chipMinHeight = 34f * density
            setEnsureMinTouchTargetSize(false)
        }
    }

    private fun showCustomPresetsSheet() {
        activeManageSheet?.dismissSilently()
        val sheet = CairnBottomSheetDialog(this).cairnThemed()
        val root = LayoutInflater.from(this).inflate(R.layout.sheet_eq_custom_presets, null)
        sheet.setContentView(root)

        val titleView = root.findViewById<TextView>(R.id.tvEqSheetTitle)
        val btnRestoreDefaults = root.findViewById<MaterialButton>(R.id.btnSheetRestoreDefaults)
        val emptyView = root.findViewById<TextView>(R.id.tvEqSheetEmpty)
        val scrollList = root.findViewById<NestedScrollView>(R.id.scrollEqSheetList)
        val listContainer = root.findViewById<LinearLayout>(R.id.containerEqCustomList)
        val btnSaveNew = root.findViewById<MaterialButton>(R.id.btnSheetSaveNewPrimary)

        CairnTypography.markRole(titleView, CairnTypography.Role.SERIF_DISPLAY)

        val renderSheet = {
            val cfg = locator.audioEffectsPreferences.config.value
            val schemeList = locator.audioEffectsPreferences.customPresets.value
            val density = resources.displayMetrics.density
            val primaryText = CairnTheme.color(this, R.color.cairn_text_primary)
            val secondaryText = CairnTheme.color(this, R.color.cairn_text_secondary)
            val accentText = CairnTheme.color(this, R.color.cairn_secondary_text)

            titleView.setTextColor(primaryText)
            btnRestoreDefaults.setTextColor(accentText)
            emptyView.setTextColor(secondaryText)
            CairnThemeControls.applyContainedButtonStyle(btnSaveNew, this)

            listContainer.removeAllViews()
            if (schemeList.isEmpty()) {
                emptyView.visibility = View.VISIBLE
                scrollList.visibility = View.GONE
            } else {
                emptyView.visibility = View.GONE
                scrollList.visibility = View.VISIBLE
                val targetListHeight = if (schemeList.size > 5) {
                    (312f * density).roundToInt()
                } else {
                    ViewGroup.LayoutParams.WRAP_CONTENT
                }
                if (scrollList.layoutParams.height != targetListHeight) {
                    scrollList.layoutParams = scrollList.layoutParams.apply { height = targetListHeight }
                }

                val inflater = LayoutInflater.from(this)
                for (scheme in schemeList) {
                    val row = inflater.inflate(R.layout.item_eq_custom_preset_row, listContainer, false)
                    val tvName = row.findViewById<TextView>(R.id.tvPresetName)
                    val tvSummary = row.findViewById<TextView>(R.id.tvPresetCurveSummary)
                    val ivCheck = row.findViewById<ImageView>(R.id.ivPresetActiveCheck)
                    val btnMore = row.findViewById<ImageButton>(R.id.btnPresetMore)

                    val isActive = cfg.equalizerEnabled && cfg.eqPresetId == scheme.id
                    tvName.text = scheme.name
                    tvName.setTextColor(if (isActive) accentText else primaryText)
                    CairnTypography.markRole(
                        tvName,
                        if (isActive) CairnTypography.Role.SANS_MEDIUM else CairnTypography.Role.SANS_REGULAR
                    )
                    tvSummary.text = scheme.formatCurveSummary()
                    tvSummary.setTextColor(secondaryText)
                    ivCheck.visibility = if (isActive) View.VISIBLE else View.GONE
                    ivCheck.imageTintList = ColorStateList.valueOf(accentText)
                    btnMore.imageTintList = ColorStateList.valueOf(secondaryText)

                    row.setOnClickListener {
                        if (editingSchemeId != null && editingSchemeId != scheme.id) {
                            clearCurveEditMode(revertBands = true)
                        }
                        locator.audioEffectsPreferences.applyCustomPreset(scheme.id)?.let { applied ->
                            binding.equalizerBandView.setBands(applied.normalizedBands, animate = true)
                        }
                        sheet.dismiss()
                    }
                    btnMore.setOnClickListener { anchor ->
                        showSchemeItemMenu(
                            anchor = anchor,
                            scheme = scheme,
                            sheetToDismissOnEdit = sheet,
                            feedbackHost = root
                        )
                    }
                    CairnTypography.applyToHierarchy(row)
                    listContainer.addView(row)
                }
            }
            CairnTypography.applyToHierarchy(root)
        }

        btnRestoreDefaults.setOnClickListener {
            CairnAlertDialogBuilder(this)
                .setTitle(R.string.audio_effects_eq_restore_defaults)
                .setMessage(R.string.audio_effects_eq_restore_defaults_confirm)
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.action_confirm) { _, _ ->
                    clearCurveEditMode(revertBands = false)
                    locator.audioEffectsPreferences.restoreDefaultBuiltInPresets()
                    val activeBands = locator.audioEffectsPreferences.config.value.normalizedBands
                    binding.equalizerBandView.setBands(activeBands, animate = true)
                    showFeedback("已恢复默认方案", root)
                }
                .show()
        }

        btnSaveNew.setOnClickListener {
            showSavePresetDialog(feedbackHost = root)
        }

        activeManageSheet = sheet
        refreshManageSheetContent = renderSheet
        sheet.setOnDismissListener {
            if (activeManageSheet === sheet) {
                activeManageSheet = null
                refreshManageSheetContent = null
            }
        }
        renderSheet()
        sheet.show()
    }

    private fun showSchemeItemMenu(
        anchor: View,
        scheme: CustomEqPreset,
        sheetToDismissOnEdit: CairnBottomSheetDialog?,
        feedbackHost: View?
    ) {
        TrackActionsHelper.createOverflowMenu(this, anchor)
            .addItem(
                titleRes = R.string.audio_effects_eq_edit_curve,
                iconRes = R.drawable.ic_equalizer
            ) {
                sheetToDismissOnEdit?.dismiss()
                startCurveEditMode(scheme)
            }
            .addItem(
                titleRes = R.string.audio_effects_eq_overwrite,
                iconRes = R.drawable.ic_refresh
            ) {
                val updated = locator.audioEffectsPreferences.overwriteCustomPresetWithCurrent(scheme.id)
                if (updated != null) {
                    showFeedback("已更新「${updated.name}」", feedbackHost)
                }
            }
            .addItem(
                titleRes = R.string.audio_effects_eq_rename,
                iconRes = R.drawable.ic_edit
            ) {
                showRenamePresetDialog(scheme, feedbackHost)
            }
            .addDivider()
            .addItem(
                titleRes = R.string.action_delete,
                iconRes = R.drawable.ic_delete,
                destructive = true
            ) {
                val wasActive = locator.audioEffectsPreferences.config.value.eqPresetId == scheme.id
                if (editingSchemeId == scheme.id) {
                    clearCurveEditMode(revertBands = false)
                }
                val deleted = locator.audioEffectsPreferences.deleteCustomPreset(scheme.id) ?: return@addItem
                val (removed, oldIndex) = deleted
                showFeedback(
                    message = "已删除「${removed.name}」",
                    feedbackHost = feedbackHost,
                    actionLabel = getString(R.string.action_undo)
                ) {
                    locator.audioEffectsPreferences.restoreCustomPreset(removed, oldIndex, activate = wasActive)
                    if (wasActive) {
                        binding.equalizerBandView.setBands(removed.normalizedBands, animate = true)
                    }
                }
            }
            .show()
    }

    private fun showSavePresetDialog(feedbackHost: View? = null) {
        if (locator.audioEffectsPreferences.customPresets.value.size >= CustomEqPreset.MAX_PRESET_COUNT) {
            showFeedback(getString(R.string.audio_effects_eq_limit_reached), feedbackHost)
            return
        }
        val suggested = locator.audioEffectsPreferences.suggestNewPresetName()
        showPresetNameDialog(
            titleRes = R.string.audio_effects_eq_save_dialog_title,
            initialName = suggested,
            selectAll = true
        ) { name ->
            clearCurveEditMode(revertBands = false)
            val created = locator.audioEffectsPreferences.saveCurrentAsCustomPreset(name)
            if (created != null) {
                binding.equalizerBandView.setBands(created.normalizedBands, animate = false)
                showFeedback("已保存「${created.name}」", feedbackHost)
                true
            } else {
                showFeedback(getString(R.string.audio_effects_eq_limit_reached), feedbackHost)
                true
            }
        }
    }

    private fun showRenamePresetDialog(preset: CustomEqPreset, feedbackHost: View? = null) {
        showPresetNameDialog(
            titleRes = R.string.audio_effects_eq_rename_dialog_title,
            initialName = preset.name,
            selectAll = true
        ) { newName ->
            val renamed = locator.audioEffectsPreferences.renameCustomPreset(preset.id, newName)
            if (renamed != null) {
                if (editingSchemeId == renamed.id) {
                    binding.tvEqEditStatus.text = "正在编辑「${renamed.name}」"
                }
                showFeedback("已重命名为「${renamed.name}」", feedbackHost)
            }
            true
        }
    }

    private fun showPresetNameDialog(
        titleRes: Int,
        initialName: String,
        selectAll: Boolean,
        onConfirm: (String) -> Boolean
    ) {
        val density = resources.displayMetrics.density
        val wrapper = FrameLayout(this).apply {
            setPadding(
                (24f * density).roundToInt(),
                (12f * density).roundToInt(),
                (24f * density).roundToInt(),
                (4f * density).roundToInt()
            )
        }
        val inputLayout = TextInputLayout(
            this,
            null,
            com.google.android.material.R.attr.textInputOutlinedStyle
        ).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            hint = getString(R.string.audio_effects_eq_name_hint)
            isCounterEnabled = true
            counterMaxLength = CustomEqPreset.MAX_NAME_LENGTH
        }
        val editText = TextInputEditText(inputLayout.context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            maxLines = 1
            filters = arrayOf(InputFilter.LengthFilter(CustomEqPreset.MAX_NAME_LENGTH))
            setText(initialName)
            if (selectAll) {
                selectAll()
            } else {
                setSelection(initialName.length)
            }
        }
        inputLayout.addView(editText)
        CairnThemeControls.applyTextInputStyle(inputLayout, editText, this)
        wrapper.addView(inputLayout)
        CairnTypography.applyToHierarchy(wrapper)

        val dialog = CairnAlertDialogBuilder(this)
            .setTitle(titleRes)
            .setView(wrapper)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_confirm, null)
            .create()

        dialog.setOnShowListener {
            CairnThemeControls.applyTextInputStyle(inputLayout, editText, this)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                val cleaned = CustomEqPreset.sanitizeName(editText.text?.toString().orEmpty())
                if (cleaned.isEmpty()) {
                    inputLayout.error = "请输入方案名称"
                    return@setOnClickListener
                }
                inputLayout.error = null
                if (onConfirm(cleaned)) {
                    dialog.dismiss()
                }
            }
        }
        dialog.show()
    }

    private fun showFeedback(
        message: CharSequence,
        feedbackHost: View?,
        actionLabel: CharSequence? = null,
        onAction: (() -> Unit)? = null
    ) {
        if (feedbackHost != null && feedbackHost.isAttachedToWindow) {
            CairnFeedback.showOnView(
                hostView = feedbackHost,
                message = message,
                actionLabel = actionLabel,
                onAction = onAction
            )
        } else {
            CairnFeedback.show(
                context = this,
                message = message,
                actionLabel = actionLabel,
                onAction = onAction
            )
        }
    }

    private fun renderConfig(
        cfg: AudioEffectsConfig,
        animateBands: Boolean,
        animateUi: Boolean
    ) {
        val wasEqExpanded = eqExpandedTarget == true
        val eqExpandChanging = eqExpandedTarget != null && eqExpandedTarget != cfg.equalizerEnabled
        syncingUi = true
        try {
            if (cfg.musicVolumePercent > 0) {
                lastNonZeroVolumePercent = cfg.musicVolumePercent
            }
            binding.tvVolumeValue.text = cfg.formatVolumeLabel()
            updateVolumeReadoutColor(cfg.musicVolumePercent)
            binding.btnVolumeMute.setImageResource(
                if (cfg.musicVolumePercent == 0) R.drawable.ic_volume_off else R.drawable.ic_volume_up
            )
            if (binding.sliderMusicVolume.volumePercent != cfg.musicVolumePercent) {
                binding.sliderMusicVolume.setVolumePercent(cfg.musicVolumePercent, animate = false)
            }

            if (binding.switchLoudness.isChecked != cfg.loudnessEnabled) {
                binding.switchLoudness.isChecked = cfg.loudnessEnabled
            }

            if (binding.switchEqualizer.isChecked != cfg.equalizerEnabled) {
                binding.switchEqualizer.isChecked = cfg.equalizerEnabled
            }
            binding.equalizerBandView.eqEnabledStyle = cfg.equalizerEnabled

            if (!isDraggingBand) {
                binding.equalizerBandView.setBands(cfg.normalizedBands, animate = animateBands)
                updateEqSubtitle(cfg, animateReveal = animateUi)
            }
        } finally {
            syncingUi = false
        }
        // Keep chip colors static during expand/collapse slides so inner's GPU hardware layer stays cached.
        syncPresetChips(cfg, animate = animateUi && wasEqExpanded && !eqExpandChanging)
        updateEqExpandedState(expanded = cfg.equalizerEnabled, animate = animateUi)
    }

    private fun updateVolumeReadoutColor(volumePercent: Int) {
        val isBoost = volumePercent > AudioEffectsConfig.DEFAULT_VOLUME_PERCENT
        val textColor = CairnTheme.color(
            this,
            when {
                isBoost -> R.color.cairn_error
                volumePercent == 0 -> R.color.cairn_text_secondary
                else -> R.color.cairn_secondary_text
            }
        )
        binding.tvVolumeValue.setTextColor(textColor)
        val iconColor = CairnTheme.color(
            this,
            when {
                isBoost -> R.color.cairn_error
                volumePercent == 0 -> R.color.cairn_text_secondary
                else -> R.color.cairn_primary
            }
        )
        binding.btnVolumeMute.imageTintList = ColorStateList.valueOf(iconColor)
    }

    private fun syncPresetChips(cfg: AudioEffectsConfig, animate: Boolean) {
        val activePresetId = if (cfg.equalizerEnabled) cfg.eqPresetId else null
        for ((presetId, chip) in presetChips) {
            val selected = presetId == activePresetId
            val prev = presetChipStates[chip]
            if (animate && prev == selected) continue
            presetChipStates[chip] = selected
            if (animate) {
                CairnThemeControls.animateTagChipStyle(chip, this, highlighted = selected, animateDeselect = true)
            } else {
                CairnThemeControls.applyTagChipStyle(chip, this, highlighted = selected)
            }
        }
    }

    private fun updateEqSubtitle(cfg: AudioEffectsConfig, animateReveal: Boolean) {
        val nextLabel = if (cfg.equalizerEnabled) {
            cfg.resolvePresetLabel(locator.audioEffectsPreferences.customPresets.value)
        } else {
            "已关闭"
        }
        binding.tvEqActiveBand.setTextColor(
            CairnTheme.color(
                this,
                if (cfg.equalizerEnabled) R.color.cairn_secondary_text else R.color.cairn_text_secondary
            )
        )
        if (animateReveal) {
            binding.tvEqActiveBand.revealText(
                newText = nextLabel,
                tone = CairnBlockRevealTextView.BlockTone.SUBTLE,
                durationMs = 260L
            )
        } else {
            binding.tvEqActiveBand.setTextImmediate(nextLabel)
        }
    }

    private fun formatFreqLabel(hz: Int): String =
        if (hz >= 1000) "${hz / 1000} kHz" else "$hz Hz"

    private fun updateEqExpandedState(expanded: Boolean, animate: Boolean) {
        if (eqExpandedTarget == expanded) return
        eqExpandedTarget = expanded

        val container = binding.eqContentContainer
        val inner = binding.eqContentInner
        eqExpandAnimator?.cancel()
        eqExpandAnimator = null

        val containerW = binding.audioEffectsContainer.width
        val canAnimate = animate &&
            binding.audioEffectsContainer.isLaidOut &&
            containerW > 0 &&
            CairnMotion.areAnimatorsEnabled(this)

        if (!canAnimate) {
            eqExpandProgress = if (expanded) 1f else 0f
            container.clipBounds = null
            inner.translationY = 0f
            inner.setLayerType(View.LAYER_TYPE_NONE, null)
            container.visibility = if (expanded) View.VISIBLE else View.GONE
            return
        }

        val fullHeight = inner.height.takeIf { it > 0 } ?: run {
            val widthSpec = View.MeasureSpec.makeMeasureSpec(containerW, View.MeasureSpec.EXACTLY)
            val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            inner.measure(widthSpec, heightSpec)
            inner.measuredHeight.coerceAtLeast(1)
        }

        val startProgress = eqExpandProgress.coerceIn(0f, 1f)
        val targetProgress = if (expanded) 1f else 0f
        if (startProgress == targetProgress) {
            container.clipBounds = null
            inner.translationY = 0f
            inner.setLayerType(View.LAYER_TYPE_NONE, null)
            container.visibility = if (expanded) View.VISIBLE else View.GONE
            return
        }

        // Pure GPU-only RenderNode clipBounds + translationY + hardware layer (zero per-frame relayout).
        container.visibility = View.VISIBLE
        inner.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        applyEqClipAndSlide(container, inner, containerW, fullHeight, startProgress)

        val baseDuration = if (expanded) 260L else 190L
        val scaledDuration = (baseDuration * abs(targetProgress - startProgress)).toLong().coerceAtLeast(90L)
        var cancelled = false
        val animator = ValueAnimator.ofFloat(startProgress, targetProgress).apply {
            duration = scaledDuration
            interpolator = if (expanded) eqEnterInterpolator else eqExitInterpolator
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                eqExpandProgress = f
                applyEqClipAndSlide(container, inner, containerW, fullHeight, f)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (cancelled) return
                    eqExpandProgress = targetProgress
                    container.clipBounds = null
                    inner.translationY = 0f
                    inner.setLayerType(View.LAYER_TYPE_NONE, null)
                    if (!expanded) {
                        container.visibility = View.GONE
                    }
                }
            })
        }
        eqExpandAnimator = animator
        animator.start()
    }

    private fun applyEqClipAndSlide(
        container: View,
        inner: View,
        widthPx: Int,
        fullHeightPx: Int,
        progress: Float
    ) {
        val visibleH = (fullHeightPx * progress).roundToInt().coerceIn(0, fullHeightPx)
        eqClipRect.set(0, 0, widthPx, visibleH)
        container.clipBounds = eqClipRect
        inner.translationY = -fullHeightPx * (1f - progress)
    }

    override fun onDestroy() {
        activeManageSheet?.dismissSilently()
        activeManageSheet = null
        refreshManageSheetContent = null
        eqExpandAnimator?.cancel()
        eqExpandAnimator = null
        binding.eqContentInner.setLayerType(View.LAYER_TYPE_NONE, null)
        CairnTheme.removeListener(themeListener)
        super.onDestroy()
    }

    override fun finish() {
        super.finish()
        CairnMotion.finishSlidePage(this)
    }

    companion object {
        fun createIntent(context: Context): Intent =
            Intent(context, AudioEffectsActivity::class.java)
    }
}
