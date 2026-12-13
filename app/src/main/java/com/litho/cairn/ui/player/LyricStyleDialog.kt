package com.litho.cairn.ui.player

import com.litho.cairn.theme.CairnAlertDialogBuilder

import android.content.Context
import android.view.LayoutInflater
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.litho.cairn.R
import com.litho.cairn.databinding.DialogLyricStyleBinding
import com.litho.cairn.player.LyricAlignment
import com.litho.cairn.player.LyricFontSize
import com.litho.cairn.player.PlayerPreferences

/**
 * Shared MD2 dialog for adjusting lyric font size and alignment.
 */
object LyricStyleDialog {

    fun show(context: Context, prefs: PlayerPreferences, onUpdated: (() -> Unit)? = null) {
        val binding = DialogLyricStyleBinding.inflate(LayoutInflater.from(context))

        binding.chipGroupFontSize.check(
            when (prefs.lyricFontSize.value) {
                LyricFontSize.SMALL -> R.id.chipFontSmall
                LyricFontSize.MEDIUM -> R.id.chipFontMedium
                LyricFontSize.LARGE -> R.id.chipFontLarge
            }
        )
        binding.chipGroupAlignment.check(
            when (prefs.lyricAlignment.value) {
                LyricAlignment.LEFT -> R.id.chipAlignLeft
                LyricAlignment.CENTER -> R.id.chipAlignCenter
            }
        )

        binding.chipGroupFontSize.setOnCheckedStateChangeListener { _, checkedIds ->
            val selected = when (checkedIds.firstOrNull()) {
                R.id.chipFontSmall -> LyricFontSize.SMALL
                R.id.chipFontLarge -> LyricFontSize.LARGE
                else -> LyricFontSize.MEDIUM
            }
            prefs.setLyricFontSize(selected)
            onUpdated?.invoke()
        }

        binding.chipGroupAlignment.setOnCheckedStateChangeListener { _, checkedIds ->
            val selected = when (checkedIds.firstOrNull()) {
                R.id.chipAlignCenter -> LyricAlignment.CENTER
                else -> LyricAlignment.LEFT
            }
            prefs.setLyricAlignment(selected)
            onUpdated?.invoke()
        }

        CairnAlertDialogBuilder(context)
            .setTitle(R.string.player_lyric_style_title)
            .setView(binding.root)
            .setPositiveButton(R.string.action_confirm, null)
            .show()
    }
}
