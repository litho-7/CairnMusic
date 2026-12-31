package com.litho.cairn.player

enum class SleepTimerMode {
    OFF,
    COUNTDOWN,
    END_OF_TRACK
}

/**
 * Immutable snapshot of the playback sleep timer.
 */
data class SleepTimerState(
    val mode: SleepTimerMode = SleepTimerMode.OFF,
    val remainingMs: Long = 0L,
    val selectedMinutes: Int = 0,
    val finishCurrentTrack: Boolean = false,
    val waitingForTrackEnd: Boolean = false
) {
    val isActive: Boolean
        get() = mode != SleepTimerMode.OFF

    val remainingMinutesRoundedUp: Int
        get() = when {
            mode != SleepTimerMode.COUNTDOWN -> 0
            waitingForTrackEnd || remainingMs <= 0L -> 0
            else -> ((remainingMs + 59_999L) / 60_000L).toInt().coerceAtLeast(1)
        }

    fun formatCountdown(): String {
        val totalSeconds = ((remainingMs.coerceAtLeast(0L) + 999L) / 1_000L)
        val hours = totalSeconds / 3_600L
        val minutes = (totalSeconds % 3_600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) {
            "%d:%02d:%02d".format(hours, minutes, seconds)
        } else {
            "%02d:%02d".format(minutes, seconds)
        }
    }

    fun formatStatusSummary(): String = when (mode) {
        SleepTimerMode.OFF -> ""
        SleepTimerMode.END_OF_TRACK -> "播完当前暂停"
        SleepTimerMode.COUNTDOWN -> when {
            waitingForTrackEnd -> "播完当前暂停"
            finishCurrentTrack -> "剩余 ${formatCountdown()} · 播完本曲"
            else -> "剩余 ${formatCountdown()}"
        }
    }

    fun formatMenuLabel(defaultTitle: String): String = when (mode) {
        SleepTimerMode.OFF -> defaultTitle
        SleepTimerMode.END_OF_TRACK -> "定时关闭 · 播完当前"
        SleepTimerMode.COUNTDOWN -> if (waitingForTrackEnd) {
            "定时关闭 · 播完当前"
        } else {
            "定时关闭 · ${formatCountdown()}"
        }
    }

    companion object {
        const val MAX_HOURS = 23
        const val MAX_MINUTES_PER_HOUR = 59
        const val MAX_TOTAL_MINUTES = MAX_HOURS * 60 + MAX_MINUTES_PER_HOUR

        fun totalMinutes(hours: Int, minutes: Int): Int {
            val clampedHours = hours.coerceIn(0, MAX_HOURS)
            val clampedMinutes = minutes.coerceIn(0, MAX_MINUTES_PER_HOUR)
            return (clampedHours * 60 + clampedMinutes).coerceIn(0, MAX_TOTAL_MINUTES)
        }

        fun splitHoursMinutes(totalMinutes: Int): Pair<Int, Int> {
            val clamped = totalMinutes.coerceIn(0, MAX_TOTAL_MINUTES)
            return (clamped / 60) to (clamped % 60)
        }

        fun formatDurationHuman(totalMinutes: Int): String {
            val (hours, minutes) = splitHoursMinutes(totalMinutes)
            return when {
                hours > 0 && minutes > 0 -> "${hours} 小时 ${minutes} 分钟"
                hours > 0 -> "${hours} 小时"
                minutes > 0 -> "${minutes} 分钟"
                else -> "0 分钟"
            }
        }
    }
}
