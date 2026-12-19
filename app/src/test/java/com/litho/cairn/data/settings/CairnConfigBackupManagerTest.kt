package com.litho.cairn.data.settings

import com.litho.cairn.flavor.PluginBackupEntry
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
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

    @Test
    fun zipBundleRoundTripPreservesSourceHubAndPlugins() {
        val snapshot = CairnConfigSnapshot(
            formatVersion = CairnConfigSnapshot.CURRENT_FORMAT_VERSION,
            edition = "full",
            exportedAt = "2026-12-20T02:40:00+0800",
            onlinePreferredQuality = "super",
            onlineSourceHubJson = """{"selectedRepoId":"repo_1","repos":[{"id":"repo_1","name":"Demo","url":"https://example.com/hub.json","updatedAt":123}]}"""
        )
        val pluginScript = "// test plugin\nconsole.log('hi');\n".toByteArray(Charsets.UTF_8)
        val bundle = ConfigBackupBundle(
            snapshot = snapshot,
            plugins = listOf(
                PluginBackupEntry(
                    id = "demo_source",
                    fileName = "demo_source.js",
                    scriptBytes = pluginScript,
                    enabled = false,
                    priority = 2,
                    sourceUrl = "https://example.com/demo_source.js"
                )
            )
        )

        val zipBytes = CairnConfigBackupManager.encodeZipBundle(bundle)
        val decoded = CairnConfigBackupManager.decodeBackupBytes(zipBytes).getOrNull()
        assertNotNull(decoded)
        assertEquals(snapshot.onlineSourceHubJson, decoded!!.snapshot.onlineSourceHubJson)
        assertEquals(1, decoded.plugins.size)
        val plugin = decoded.plugins.first()
        assertEquals("demo_source", plugin.id)
        assertEquals("demo_source.js", plugin.fileName)
        assertEquals(false, plugin.enabled)
        assertEquals(2, plugin.priority)
        assertEquals("https://example.com/demo_source.js", plugin.sourceUrl)
        assertEquals(String(pluginScript, Charsets.UTF_8), String(plugin.scriptBytes, Charsets.UTF_8))
    }

    @Test
    fun decodeBackupBytesSupportsLegacyJsonAndRejectsZipSlip() {
        val legacyJson = """{"app":"Cairn","online":{"preferredQuality":"high"}}""".toByteArray(Charsets.UTF_8)
        val legacyBundle = CairnConfigBackupManager.decodeBackupBytes(legacyJson).getOrNull()
        assertNotNull(legacyBundle)
        assertEquals("high", legacyBundle!!.snapshot.onlinePreferredQuality)
        assertTrue(legacyBundle.plugins.isEmpty())

        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            zos.putNextEntry(ZipEntry("../evil.js"))
            zos.write("alert(1)".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        assertTrue(CairnConfigBackupManager.decodeBackupBytes(out.toByteArray()).isFailure)
    }
}
