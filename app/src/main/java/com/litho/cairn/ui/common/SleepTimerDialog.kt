package com.litho.cairn.ui.common

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.chip.Chip
import com.litho.cairn.R
import com.litho.cairn.databinding.SheetSleepTimerBinding
import com.litho.cairn.player.PlaybackController
import com.litho.cairn.player.SleepTimerMode
import com.litho.cairn.player.SleepTimerState
import com.litho.cairn.theme.CairnBottomSheetDialog
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.cairnThemed
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Shared MD2 bottom sheet for configuring the playback sleep timer with a vertical wheel picker,
 * animated preset chips, and end-of-current-track pause support.
 */
object SleepTimerDialog {

    private const val DEFAULT_MINUTES = 30

    fun show(context: Context, controller: PlaybackController) {
        val sheet = CairnBottomSheetDialog(context).cairnThemed()
        val binding = SheetSleepTimerBinding.inflate(LayoutInflater.from(context))
        sheet.setContentView(binding.root)

        val sheetScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        sheet.setOnDismissListener { sheetScope.cancel() }

        val presetChipMinutes: List<Pair<Chip, Int>> = listOf(
            binding.chipPreset15 to 15,
            binding.chipPreset30 to 30,
            binding.chipPreset45 to 45,
            binding.chipPreset60 to 60,
            binding.chipPreset90 to 90
        )
        val allChips: List<Chip> = buildList(presetChipMinutes.size + 1) {
            add(binding.chipEndOfTrack)
            presetChipMinutes.forEach { add(it.first) }
        }
        val chipHighlightState = HashMap<Chip, Boolean>(allChips.size)

        CairnThemeControls.applyContainedButtonStyle(binding.btnTimerConfirm, context)

        binding.wheelHours.setRange(0, SleepTimerState.MAX_HOURS)
        binding.wheelHours.wrapAround = true
        binding.wheelHours.formatter = { "%02d".format(it) }

        binding.wheelMinutes.setRange(0, SleepTimerState.MAX_MINUTES_PER_HOUR)
        binding.wheelMinutes.wrapAround = true
        binding.wheelMinutes.formatter = { "%02d".format(it) }

        val initialState = controller.sleepTimerState.value
        val startEndOfTrack = initialState.mode == SleepTimerMode.END_OF_TRACK
        var finishCurrentTrack = when (initialState.mode) {
            SleepTimerMode.END_OF_TRACK -> true
            SleepTimerMode.COUNTDOWN -> initialState.finishCurrentTrack
            SleepTimerMode.OFF -> controller.sleepTimerLastFinishCurrentTrack
        }
        var savedCountdownFinishTrack = when (initialState.mode) {
            SleepTimerMode.COUNTDOWN -> initialState.finishCurrentTrack
            else -> controller.sleepTimerLastFinishCurrentTrack
        }
        var selectedViaEndOfTrackPreset = startEndOfTrack
        var syncingSwitch = false

        val initialMinutes = when {
            startEndOfTrack -> 0
            initialState.mode == SleepTimerMode.COUNTDOWN && initialState.selectedMinutes > 0 ->
                initialState.selectedMinutes
            else -> DEFAULT_MINUTES
        }
        val (initialHours, initialMins) = SleepTimerState.splitHoursMinutes(initialMinutes)
        binding.wheelHours.setValue(initialHours, animate = false, notify = false)
        binding.wheelMinutes.setValue(initialMins, animate = false, notify = false)
        binding.switchFinishCurrentTrack.isChecked = finishCurrentTrack

        fun currentTotalMinutes(): Int {
            return SleepTimerState.totalMinutes(binding.wheelHours.value, binding.wheelMinutes.value)
        }

        fun isEndOfTrackSelection(): Boolean {
            return currentTotalMinutes() == 0 && finishCurrentTrack
        }

        fun setSwitchCheckedSilently(checked: Boolean) {
            finishCurrentTrack = checked
            if (binding.switchFinishCurrentTrack.isChecked == checked) return
            syncingSwitch = true
            try {
                binding.switchFinishCurrentTrack.isChecked = checked
            } finally {
                syncingSwitch = false
            }
        }

        fun syncPresetChips(animate: Boolean) {
            val total = currentTotalMinutes()
            val endOfTrackSelected = total == 0 && finishCurrentTrack
            val activeChip: Chip? = when {
                endOfTrackSelected -> binding.chipEndOfTrack
                else -> presetChipMinutes.firstOrNull { it.second == total }?.first
            }
            for (chip in allChips) {
                val shouldHighlight = chip === activeChip
                val prev = chipHighlightState[chip]
                if (animate && prev == shouldHighlight) continue
                chipHighlightState[chip] = shouldHighlight
                if (animate) {
                    CairnThemeControls.animateTagChipStyle(
                        chip = chip,
                        context = context,
                        highlighted = shouldHighlight,
                        animateDeselect = true
                    )
                } else {
                    CairnThemeControls.applyTagChipStyle(chip, context, highlighted = shouldHighlight)
                }
            }
        }

        fun updateConfirmButton() {
            val total = currentTotalMinutes()
            when {
                total == 0 && finishCurrentTrack -> {
                    binding.btnTimerConfirm.isEnabled = true
                    binding.btnTimerConfirm.alpha = 1f
                    binding.btnTimerConfirm.setText(R.string.sleep_timer_confirm_end_of_track)
                }
                total > 0 -> {
                    binding.btnTimerConfirm.isEnabled = true
                    binding.btnTimerConfirm.alpha = 1f
                    binding.btnTimerConfirm.text =
                        "${context.getString(R.string.sleep_timer_start)}（${SleepTimerState.formatDurationHuman(total)}）"
                }
                else -> {
                    binding.btnTimerConfirm.isEnabled = false
                    binding.btnTimerConfirm.alpha = 0.45f
                    binding.btnTimerConfirm.setText(R.string.sleep_timer_start)
                }
            }
        }

        fun renderLiveStatus(state: SleepTimerState) {
            if (state.isActive) {
                binding.tvTimerStatus.visibility = View.VISIBLE
                binding.tvTimerStatus.text = state.formatStatusSummary()
                binding.tvTimerStatus.setTextColor(CairnTheme.color(context, R.color.cairn_secondary_text))
                binding.btnTurnOffTimer.visibility = View.VISIBLE
            } else {
                binding.tvTimerStatus.visibility = View.GONE
                binding.btnTurnOffTimer.visibility = View.GONE
            }
        }

        val onWheelValueChanged: (Int) -> Unit = {
            if (currentTotalMinutes() > 0) {
                selectedViaEndOfTrackPreset = false
            }
            syncPresetChips(animate = true)
            updateConfirmButton()
        }
        binding.wheelHours.onValueChangedListener = onWheelValueChanged
        binding.wheelMinutes.onValueChangedListener = onWheelValueChanged

        binding.chipEndOfTrack.setOnClickListener {
            selectedViaEndOfTrackPreset = true
            binding.wheelHours.setValue(0, animate = true, notify = false)
            binding.wheelMinutes.setValue(0, animate = true, notify = false)
            setSwitchCheckedSilently(true)
            syncPresetChips(animate = true)
            updateConfirmButton()
        }

        for ((chip, minutes) in presetChipMinutes) {
            chip.setOnClickListener {
                if (selectedViaEndOfTrackPreset) {
                    selectedViaEndOfTrackPreset = false
                    setSwitchCheckedSilently(savedCountdownFinishTrack)
                }
                val (h, m) = SleepTimerState.splitHoursMinutes(minutes)
                binding.wheelHours.setValue(h, animate = true, notify = false)
                binding.wheelMinutes.setValue(m, animate = true, notify = false)
                syncPresetChips(animate = true)
                updateConfirmButton()
            }
        }

        binding.switchFinishCurrentTrack.setOnCheckedChangeListener { _, isChecked ->
            if (syncingSwitch) return@setOnCheckedChangeListener
            finishCurrentTrack = isChecked
            selectedViaEndOfTrackPreset = false
            if (currentTotalMinutes() > 0 || !isChecked) {
                savedCountdownFinishTrack = isChecked
            }
            syncPresetChips(animate = true)
            updateConfirmButton()
        }

        binding.rowFinishCurrentTrack.setOnClickListener {
            binding.switchFinishCurrentTrack.toggle()
        }

        binding.btnTurnOffTimer.setOnClickListener {
            controller.cancelSleepTimer()
            CairnFeedback.show(context, "已关闭定时")
            sheet.dismiss()
        }

        binding.btnTimerCancel.setOnClickListener {
            sheet.dismiss()
        }

        binding.btnTimerConfirm.setOnClickListener {
            if (isEndOfTrackSelection()) {
                controller.setSleepTimerEndOfTrack()
                CairnFeedback.show(context, "播完当前歌曲后暂停")
                sheet.dismiss()
                return@setOnClickListener
            }
            val total = currentTotalMinutes()
            if (total <= 0) return@setOnClickListener
            controller.setSleepTimer(total, finishCurrentTrack = finishCurrentTrack)
            val durationLabel = SleepTimerState.formatDurationHuman(total)
            val message = if (finishCurrentTrack) {
                "$durationLabel 后播完当前歌曲暂停"
            } else {
                "$durationLabel 后暂停"
            }
            CairnFeedback.show(context, message)
            sheet.dismiss()
        }

        syncPresetChips(animate = false)
        updateConfirmButton()
        renderLiveStatus(initialState)

        sheetScope.launch {
            controller.sleepTimerState.collect(::renderLiveStatus)
        }

        sheet.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        sheet.behavior.skipCollapsed = true
        sheet.show()
    }
}
