package com.litho.cairn.ui.common

import android.content.Context
import android.view.LayoutInflater
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.litho.cairn.R
import com.litho.cairn.player.PlaybackController
import com.litho.cairn.theme.CairnAlertDialogBuilder

/**
 * Shared MD2 single-choice dialog for configuring the playback sleep timer,
 * including a custom duration input dialog.
 */
object SleepTimerDialog {

    private const val MIN_CUSTOM_MINUTES = 1
    private const val MAX_CUSTOM_MINUTES = 1440

    fun show(context: Context, controller: PlaybackController) {
        val presetMinutes = intArrayOf(0, 15, 30, 45, 60)
        val remaining = controller.sleepTimerMinutesRemaining.value
        val selectedMinutes = controller.sleepTimerSelectedMinutes
        val isCustomActive = remaining > 0 && presetMinutes.indexOf(selectedMinutes) < 0

        val options = arrayOf(
            "关闭定时",
            "15 分钟后",
            "30 分钟后",
            "45 分钟后",
            "60 分钟后",
            if (isCustomActive) "自定义时间（当前 $selectedMinutes 分钟）" else "自定义时间…"
        )
        val checkedIndex = when {
            remaining <= 0 -> 0
            isCustomActive -> options.lastIndex
            else -> presetMinutes.indexOf(selectedMinutes).coerceAtLeast(0)
        }

        CairnAlertDialogBuilder(context)
            .setTitle(R.string.action_timer)
            .setSingleChoiceItems(options, checkedIndex) { dialog, which ->
                if (which == options.lastIndex) {
                    dialog.dismiss()
                    showCustomInputDialog(
                        context = context,
                        controller = controller,
                        initialMinutes = if (selectedMinutes > 0) selectedMinutes else 20
                    )
                } else {
                    val selected = presetMinutes[which]
                    controller.setSleepTimer(selected)
                    CairnFeedback.show(
                        context,
                        if (selected <= 0) "已关闭定时停止" else "将于 $selected 分钟后暂停播放"
                    )
                    dialog.dismiss()
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showCustomInputDialog(
        context: Context,
        controller: PlaybackController,
        initialMinutes: Int
    ) {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_custom_sleep_timer, null)
        val inputLayout = view.findViewById<TextInputLayout>(R.id.inputLayoutMinutes)
        val editText = view.findViewById<TextInputEditText>(R.id.editMinutes)
        editText.setText(initialMinutes.coerceIn(MIN_CUSTOM_MINUTES, MAX_CUSTOM_MINUTES).toString())
        editText.setSelection(editText.text?.length ?: 0)
        CairnThemeControls.applyTextInputStyle(inputLayout, editText, context)

        val dialog = CairnAlertDialogBuilder(context)
            .setTitle("自定义定时关闭")
            .setView(view)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_confirm, null)
            .create()

        dialog.setOnShowListener {
            CairnThemeControls.applyTextInputStyle(inputLayout, editText, dialog.context)
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val raw = editText.text?.toString()?.trim().orEmpty()
                val minutes = raw.toIntOrNull()
                if (minutes == null || minutes !in MIN_CUSTOM_MINUTES..MAX_CUSTOM_MINUTES) {
                    inputLayout.error = "请输入 $MIN_CUSTOM_MINUTES 到 $MAX_CUSTOM_MINUTES 之间的整数"
                    return@setOnClickListener
                }
                inputLayout.error = null
                controller.setSleepTimer(minutes)
                CairnFeedback.show(context, "将于 $minutes 分钟后暂停播放")
                dialog.dismiss()
            }
        }
        dialog.show()
    }
}
