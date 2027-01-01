package com.litho.cairn.ui.player

import android.content.Context
import android.view.LayoutInflater
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.litho.cairn.databinding.DialogShufflePreferenceBinding
import com.litho.cairn.player.PersonalizedShuffleEngine
import com.litho.cairn.player.PlaybackController
import com.litho.cairn.player.PlayerPreferences
import com.litho.cairn.player.ShufflePreference
import com.litho.cairn.theme.CairnBottomSheetDialog
import com.litho.cairn.theme.cairnThemed

/**
 * Bottom sheet presenting a square 5x5 dot-matrix control pad for personalized shuffle.
 */
object ShufflePreferenceDialog {

    fun show(
        context: Context,
        prefs: PlayerPreferences,
        playbackController: PlaybackController
    ) {
        val sheet = CairnBottomSheetDialog(context).cairnThemed()
        val binding = DialogShufflePreferenceBinding.inflate(LayoutInflater.from(context))
        sheet.setContentView(binding.root)

        val initial = prefs.shufflePreference.value

        fun renderSummary(pref: ShufflePreference) {
            binding.tvShuffleSummary.text = PersonalizedShuffleEngine.describePreference(pref)
            val centered = binding.shufflePadView.isCentered()
            binding.btnShuffleReset.isEnabled = !centered
            binding.btnShuffleReset.alpha = if (centered) 0.38f else 1f
        }

        binding.shufflePadView.setPreference(initial, notify = false, animate = false)
        renderSummary(initial)

        binding.shufflePadView.onPreferenceChanged = { pref, _ ->
            renderSummary(pref)
        }

        binding.btnShuffleReset.setOnClickListener {
            binding.shufflePadView.setPreference(ShufflePreference(0f, 0f), notify = true, animate = true)
        }

        binding.btnShuffleApply.setOnClickListener {
            playbackController.updateShufflePreference(
                preference = binding.shufflePadView.getPreference(),
                reshuffle = true
            )
            sheet.dismiss()
        }

        sheet.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        sheet.behavior.skipCollapsed = true
        sheet.show()
    }
}
