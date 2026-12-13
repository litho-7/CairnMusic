package com.litho.cairn.ui.common

import com.litho.cairn.theme.CairnAlertDialogBuilder

import android.content.Context
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.litho.cairn.R
import com.litho.cairn.player.PlaybackController

/**
 * Shared MD2 single-choice dialog for configuring the playback sleep timer.
 */
object SleepTimerDialog {

    fun show(context: Context, controller: PlaybackController) {
        val options = arrayOf("关闭定时", "15 分钟后", "30 分钟后", "45 分钟后", "60 分钟后")
        val minutes = intArrayOf(0, 15, 30, 45, 60)
        val remaining = controller.sleepTimerMinutesRemaining.value
        val checkedIndex = if (remaining <= 0) {
            0
        } else {
            minutes.indexOf(controller.sleepTimerSelectedMinutes).coerceAtLeast(0)
        }

        CairnAlertDialogBuilder(context)
            .setTitle(R.string.action_timer)
            .setSingleChoiceItems(options, checkedIndex) { dialog, which ->
                val selected = minutes[which]
                controller.setSleepTimer(selected)
                CairnFeedback.show(
                    context,
                    if (selected <= 0) "已关闭定时停止" else "将于 $selected 分钟后暂停播放"
                )
                dialog.dismiss()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }
}
