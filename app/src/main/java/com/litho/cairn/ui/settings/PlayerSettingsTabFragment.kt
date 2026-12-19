package com.litho.cairn.ui.settings

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.litho.cairn.R
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.player.WaveformDisplayMode
import com.litho.cairn.theme.CairnAlertDialogBuilder
import kotlinx.coroutines.launch

/**
 * Player settings tab using standard MD2 list rows and single-choice radio dialogs.
 */
class PlayerSettingsTabFragment : Fragment() {

    private val host: PersonalizeSettingsActivity
        get() = requireActivity() as PersonalizeSettingsActivity

    private lateinit var waveformHandle: SettingsRowHandle

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_settings_list, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val list = view.findViewById<LinearLayout>(R.id.tabOptionsContainer)
        val locator = CairnServiceLocator.get(requireContext())
        val prefs = locator.playerPreferences

        SettingsUi.addHeader(list, R.string.settings_player_group_visual)

        val bgHandle = SettingsUi.addSwitchRow(
            container = list,
            iconRes = R.drawable.ic_palette,
            title = getString(R.string.settings_player_cover_bg_title),
            summary = getString(R.string.settings_player_cover_bg_summary),
            initialChecked = prefs.dynamicBackground.value
        ) { _, nextChecked, handle ->
            prefs.setDynamicBackground(nextChecked)
            handle.setChecked(nextChecked)
            host.previewController.onPlayerOrLyricChanged()
            host.previewController.resetToOverview()
        }

        waveformHandle = SettingsUi.addRow(
            container = list,
            iconRes = R.drawable.ic_graphic_eq,
            title = getString(R.string.player_waveform_title),
            summary = prefs.waveformDisplayMode.value.label,
            showChevron = true
        ) {
            showWaveformDialog()
        }

        SettingsUi.addDivider(list)
        SettingsUi.addHeader(list, R.string.settings_player_group_interaction)

        val pullHandle = SettingsUi.addSwitchRow(
            container = list,
            iconRes = R.drawable.ic_keyboard_arrow_down,
            title = getString(R.string.player_pull_dismiss_title),
            summary = getString(R.string.player_pull_dismiss_summary),
            initialChecked = prefs.pullToDismissEnabled.value
        ) { _, nextChecked, handle ->
            prefs.setPullToDismissEnabled(nextChecked)
            handle.setChecked(nextChecked)
            host.previewController.onPlayerOrLyricChanged()
            host.previewController.focusTemporarily(PhonePreviewController.FocusTarget.PLAYER_PULL)
        }

        val compactHandle = SettingsUi.addSwitchRow(
            container = list,
            iconRes = R.drawable.ic_unfold_less,
            title = getString(R.string.settings_player_compact_title),
            summary = getString(R.string.settings_player_compact_summary),
            initialChecked = prefs.lyricsCompactControls.value
        ) { _, nextChecked, handle ->
            prefs.setLyricsCompactControls(nextChecked)
            handle.setChecked(nextChecked)
            host.previewController.onPlayerOrLyricChanged()
            host.previewController.focusTemporarily(
                PhonePreviewController.FocusTarget.PLAYER_COMPACT,
                modeOverride = PhonePreviewController.Mode.PLAYER_LYRICS
            )
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    prefs.dynamicBackground.collect {
                        bgHandle.setChecked(it)
                        host.previewController.onPlayerOrLyricChanged()
                    }
                }
                launch {
                    prefs.waveformDisplayMode.collect {
                        waveformHandle.setSummary(it.label)
                        host.previewController.onPlayerOrLyricChanged()
                    }
                }
                launch {
                    prefs.pullToDismissEnabled.collect {
                        pullHandle.setChecked(it)
                        host.previewController.onPlayerOrLyricChanged()
                    }
                }
                launch {
                    prefs.lyricsCompactControls.collect {
                        compactHandle.setChecked(it)
                        host.previewController.onPlayerOrLyricChanged()
                    }
                }
            }
        }
    }

    private fun showWaveformDialog() {
        val ctx = requireContext()
        val prefs = CairnServiceLocator.get(ctx).playerPreferences
        val modes = WaveformDisplayMode.entries
        val labels = modes.map { it.label }.toTypedArray()
        val checked = modes.indexOf(prefs.waveformDisplayMode.value).coerceAtLeast(0)

        CairnAlertDialogBuilder(ctx)
            .setTitle(R.string.player_waveform_title)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                val mode = modes[which]
                prefs.setWaveformDisplayMode(mode)
                waveformHandle.setSummary(mode.label)
                host.previewController.onPlayerOrLyricChanged()
                val (targetFocus, modeOverride) = if (mode == WaveformDisplayMode.LYRICS_ONLY) {
                    PhonePreviewController.FocusTarget.PLAYER_WAVEFORM to PhonePreviewController.Mode.PLAYER_LYRICS
                } else {
                    PhonePreviewController.FocusTarget.PLAYER_WAVEFORM to PhonePreviewController.Mode.PLAYER_COVER
                }
                host.previewController.focusTemporarily(targetFocus, modeOverride = modeOverride)
                dialog.dismiss()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }
}
