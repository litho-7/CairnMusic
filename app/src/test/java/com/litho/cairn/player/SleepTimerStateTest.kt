package com.litho.cairn.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SleepTimerStateTest {

    @Test
    fun `off state reports inactive and default labels`() {
        val state = SleepTimerState()
        assertFalse(state.isActive)
        assertEquals(0, state.remainingMinutesRoundedUp)
        assertEquals("", state.formatStatusSummary())
        assertEquals("定时关闭", state.formatMenuLabel("定时关闭"))
    }

    @Test
    fun `countdown rounds remaining minutes up and formats mmss and hmmss`() {
        val subHour = SleepTimerState(
            mode = SleepTimerMode.COUNTDOWN,
            remainingMs = 14 * 60_000L + 5_200L,
            selectedMinutes = 15,
            finishCurrentTrack = false
        )
        assertTrue(subHour.isActive)
        assertEquals(15, subHour.remainingMinutesRoundedUp)
        assertEquals("14:06", subHour.formatCountdown())
        assertEquals("剩余 14:06", subHour.formatStatusSummary())
        assertEquals("定时关闭 · 14:06", subHour.formatMenuLabel("定时关闭"))

        val multiHour = SleepTimerState(
            mode = SleepTimerMode.COUNTDOWN,
            remainingMs = 3_661_000L,
            selectedMinutes = 62,
            finishCurrentTrack = true
        )
        assertEquals("1:01:01", multiHour.formatCountdown())
        assertEquals("剩余 1:01:01 · 播完本曲", multiHour.formatStatusSummary())
    }

    @Test
    fun `countdown waiting for track end reports zero minutes and waiting label`() {
        val waiting = SleepTimerState(
            mode = SleepTimerMode.COUNTDOWN,
            remainingMs = 0L,
            selectedMinutes = 30,
            finishCurrentTrack = true,
            waitingForTrackEnd = true
        )
        assertTrue(waiting.isActive)
        assertEquals(0, waiting.remainingMinutesRoundedUp)
        assertEquals("播完当前暂停", waiting.formatStatusSummary())
        assertEquals("定时关闭 · 播完当前", waiting.formatMenuLabel("定时关闭"))
    }

    @Test
    fun `end of track mode reports active without remaining minutes`() {
        val state = SleepTimerState(
            mode = SleepTimerMode.END_OF_TRACK,
            finishCurrentTrack = true,
            waitingForTrackEnd = true
        )
        assertTrue(state.isActive)
        assertEquals(0, state.remainingMinutesRoundedUp)
        assertEquals("播完当前暂停", state.formatStatusSummary())
        assertEquals("定时关闭 · 播完当前", state.formatMenuLabel("定时关闭"))
    }

    @Test
    fun `hours minutes splitting and clamping obey wheel bounds`() {
        assertEquals(90, SleepTimerState.totalMinutes(1, 30))
        assertEquals(1 to 30, SleepTimerState.splitHoursMinutes(90))
        assertEquals(0 to 0, SleepTimerState.splitHoursMinutes(-10))
        assertEquals(
            SleepTimerState.MAX_HOURS to SleepTimerState.MAX_MINUTES_PER_HOUR,
            SleepTimerState.splitHoursMinutes(99_999)
        )
        assertEquals("30 分钟", SleepTimerState.formatDurationHuman(30))
        assertEquals("2 小时", SleepTimerState.formatDurationHuman(120))
        assertEquals("1 小时 15 分钟", SleepTimerState.formatDurationHuman(75))
    }
}
