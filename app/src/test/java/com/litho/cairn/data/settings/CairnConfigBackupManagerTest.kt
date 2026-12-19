package com.litho.cairn.data.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CairnConfigBackupManagerTest {

    @Test
    fun encodeAndDecodeRoundTripPreservesAllFields() {
        val original = CairnConfigSnapshot(
            formatVersion = 1,
            edition = "full",
            exportedAt = "2026-12-19T22:45:00+0800",
            nightMode = 2,
            themeSource = 2,
            customSeed = -13984369,
            coverThemeEnabled = true,
            dynamicBackground = true,
            waveformDisplayMode = "BOTH",
            showTranslation = false,
            lyricFontSize = "LARGE",
            lyricAlignment = "CENTER",
            pullToDismissEnabled = true,
            tapLyricToSeek = true,
            lyricsCompactControls = true,
            lyricOffsetMs = -500L,
            playMode = "SHUFFLE",
            shuffleFamiliarity = -0.35f,
            shuffleSimilarity = 0.72f,
            statusBarLyricEnabled = true,
            scanMinDurationSec = 45,
            scanExcludedFolders = listOf("/storage/emulated/0/Recordings", "/sdcard/录音"),
            scanExcludedKeywords = listOf("录音", "CallRecord"),
            onlinePreferredQuality = "super",
            onlineMetadataServicesJson = "[{\"id\":\"s1\",\"name\":\"Demo \\\"A\\\"\",\"enabled\":true}]"
        )

        val json = CairnConfigBackupManager.encodeSnapshot(original)
        val decoded = CairnConfigBackupManager.decodeSnapshot(json).getOrNull()
        assertNotNull(decoded)
        assertEquals(original.formatVersion, decoded!!.formatVersion)
        assertEquals(original.edition, decoded.edition)
        assertEquals(original.nightMode, decoded.nightMode)
        assertEquals(original.themeSource, decoded.themeSource)
        assertEquals(original.customSeed, decoded.customSeed)
        assertEquals(original.coverThemeEnabled, decoded.coverThemeEnabled)
        assertEquals(original.dynamicBackground, decoded.dynamicBackground)
        assertEquals(original.waveformDisplayMode, decoded.waveformDisplayMode)
        assertEquals(original.showTranslation, decoded.showTranslation)
        assertEquals(original.lyricFontSize, decoded.lyricFontSize)
        assertEquals(original.lyricAlignment, decoded.lyricAlignment)
        assertEquals(original.pullToDismissEnabled, decoded.pullToDismissEnabled)
        assertEquals(original.tapLyricToSeek, decoded.tapLyricToSeek)
        assertEquals(original.lyricsCompactControls, decoded.lyricsCompactControls)
        assertEquals(original.lyricOffsetMs, decoded.lyricOffsetMs)
        assertEquals(original.playMode, decoded.playMode)
        assertEquals(original.shuffleFamiliarity!!, decoded.shuffleFamiliarity!!, 0.0001f)
        assertEquals(original.shuffleSimilarity!!, decoded.shuffleSimilarity!!, 0.0001f)
        assertEquals(original.statusBarLyricEnabled, decoded.statusBarLyricEnabled)
        assertEquals(original.scanMinDurationSec, decoded.scanMinDurationSec)
        assertEquals(original.scanExcludedFolders, decoded.scanExcludedFolders)
        assertEquals(original.scanExcludedKeywords, decoded.scanExcludedKeywords)
        assertEquals(original.onlinePreferredQuality, decoded.onlinePreferredQuality)
        assertEquals(original.onlineMetadataServicesJson, decoded.onlineMetadataServicesJson)
    }

    @Test
    fun decodeRejectsForeignAppAndMalformedJson() {
        assertTrue(CairnConfigBackupManager.decodeSnapshot("{invalid").isFailure)
        assertTrue(CairnConfigBackupManager.decodeSnapshot("{\"app\":\"OtherApp\"}").isFailure)
    }

    @Test
    fun decodeAllowsPartialBackupForForwardCompatibility() {
        val partial = """{"app":"Cairn","libraryScan":{"minDurationSec":30,"excludedKeywords":["录音"]}}"""
        val decoded = CairnConfigBackupManager.decodeSnapshot(partial).getOrNull()
        assertNotNull(decoded)
        assertEquals(30, decoded!!.scanMinDurationSec)
        assertEquals(listOf("录音"), decoded.scanExcludedKeywords)
        assertNull(decoded.nightMode)
        assertNull(decoded.onlinePreferredQuality)
    }
}
