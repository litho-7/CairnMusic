package com.litho.cairn.data.settings

import com.litho.cairn.data.local.LocalOnlineLink
import com.litho.cairn.data.model.AppUsageStats
import com.litho.cairn.data.model.Track
import com.litho.cairn.data.model.TrackSourceType
import com.litho.cairn.flavor.PluginBackupEntry
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
            fontMode = 1,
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
        assertEquals(original.fontMode, decoded.fontMode)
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

    @Test
    fun zipBundleRoundTripPreservesUserDataStatsAndPlaylists() {
        val sampleTrack = Track(
            id = "plugin:demo:1001",
            sourceType = TrackSourceType.PLUGIN,
            pluginId = "demo",
            sourceTrackId = "1001",
            title = "Night \"Rain\"",
            artist = "Cairn",
            album = "Demo",
            durationMs = 215000L
        )
        val userData = UserDataBackup(
            playStats = listOf(
                PlayStatsBackupEntry(
                    trackId = sampleTrack.id,
                    completeCount = 7,
                    skipCount = 1,
                    lastPlayedAt = 1700000000000L
                )
            ),
            playlists = listOf(
                PlaylistBackupItem(
                    name = "我喜欢的音乐",
                    createdAt = 1700000000000L,
                    isSystemFavorites = true,
                    entries = listOf(
                        PlaylistTrackBackupEntry(
                            trackId = sampleTrack.id,
                            position = 0,
                            addedAt = 1700000001000L
                        )
                    )
                ),
                PlaylistBackupItem(
                    name = "夜晚歌单",
                    createdAt = 1700000002000L,
                    isSystemFavorites = false,
                    entries = listOf(
                        PlaylistTrackBackupEntry(
                            trackId = sampleTrack.id,
                            position = 0,
                            addedAt = 1700000003000L
                        )
                    )
                )
            ),
            tracks = listOf(sampleTrack)
        )
        val bundle = ConfigBackupBundle(
            snapshot = CairnConfigSnapshot(edition = "full"),
            userData = userData
        )

        val zipBytes = CairnConfigBackupManager.encodeZipBundle(bundle)
        val decoded = CairnConfigBackupManager.decodeBackupBytes(zipBytes).getOrNull()
        assertNotNull(decoded)
        val restored = decoded!!.userData
        assertNotNull(restored)
        assertEquals(1, restored!!.playStats.size)
        assertEquals(7, restored.playStats.first().completeCount)
        assertEquals(2, restored.playlists.size)
        assertTrue(restored.playlists.first().isSystemFavorites)
        assertEquals("夜晚歌单", restored.playlists[1].name)
        assertEquals(1, restored.tracks.size)
        assertEquals("Night \"Rain\"", restored.tracks.first().title)
    }

    @Test
    fun inspectAndFilterBundleSupportSelectiveExportAndImport() {
        val sampleTrack = Track(
            id = "plugin:wy:42",
            sourceType = TrackSourceType.PLUGIN,
            pluginId = "wy",
            sourceTrackId = "42",
            title = "Echo",
            artist = "Band",
            album = "LP",
            durationMs = 180_000L
        )
        val link = LocalOnlineLink(
            localTrackId = "local:99",
            filePath = "/Music/echo.flac",
            onlineTrackId = "plugin:wy:42",
            platform = "wy",
            sourceTrackId = "42",
            quality = "super",
            title = "Echo",
            artist = "Band",
            album = "LP",
            artworkUri = "https://example.com/echo.jpg",
            linkedAt = 1700000005000L
        )
        val fullBundle = ConfigBackupBundle(
            snapshot = CairnConfigSnapshot(
                edition = "full",
                exportedAt = "2027-01-01T02:45:10+0800",
                nightMode = 2,
                themeSource = 1,
                dynamicBackground = true,
                scanMinDurationSec = 30,
                scanExcludedFolders = listOf("/sdcard/Recordings"),
                scanExcludedKeywords = listOf("录音"),
                onlinePreferredQuality = "super",
                onlineSourceHubJson = """{"repos":[{"id":"r1","name":"Hub","url":"https://a.test/hub.json"}]}""",
                onlineMetadataServicesJson = """[{"id":"m1","name":"LrcApi"}]"""
            ),
            plugins = listOf(
                PluginBackupEntry(
                    id = "demo",
                    fileName = "demo.js",
                    scriptBytes = "// js".toByteArray(Charsets.UTF_8),
                    enabled = true,
                    priority = 0
                )
            ),
            userData = UserDataBackup(
                playStats = listOf(
                    PlayStatsBackupEntry("plugin:wy:42", completeCount = 5, skipCount = 0, lastPlayedAt = 100L)
                ),
                playlists = listOf(
                    PlaylistBackupItem(
                        name = "我喜欢的音乐",
                        createdAt = 1L,
                        isSystemFavorites = true,
                        entries = listOf(PlaylistTrackBackupEntry("plugin:wy:42", 0, 2L))
                    )
                ),
                tracks = listOf(sampleTrack),
                localOnlineLinks = listOf(link)
            )
        )

        val fullPreviews = CairnConfigBackupManager.inspectBundle(fullBundle, onlineEnabled = true)
        assertTrue(fullPreviews.all { it.hasData && it.availableInCurrentEdition })
        val favPreview = fullPreviews.first { it.section == BackupSection.FAVORITES_AND_PLAYLISTS }
        assertTrue(favPreview.summary.contains("收藏 1 首"))
        assertTrue(favPreview.summary.contains("1 条挂接"))

        val storePreviews = CairnConfigBackupManager.inspectBundle(fullBundle, onlineEnabled = false)
        assertFalse(storePreviews.first { it.section == BackupSection.ONLINE_SOURCES }.availableInCurrentEdition)
        assertFalse(storePreviews.first { it.section == BackupSection.SOURCE_HUB }.availableInCurrentEdition)
        assertFalse(storePreviews.first { it.section == BackupSection.METADATA_SERVICES }.availableInCurrentEdition)
        assertTrue(storePreviews.first { it.section == BackupSection.APPEARANCE }.availableInCurrentEdition)

        // Filter to keep only appearance + play stats (excluding playlists, links, scan, player, online).
        val filtered = CairnConfigBackupManager.filterBundle(
            fullBundle,
            setOf(BackupSection.APPEARANCE, BackupSection.PLAY_STATS)
        )
        val roundTripped = CairnConfigBackupManager.decodeBackupBytes(
            CairnConfigBackupManager.encodeZipBundle(filtered)
        ).getOrThrow()

        assertEquals(2, roundTripped.snapshot.nightMode)
        assertNull(roundTripped.snapshot.dynamicBackground)
        assertNull(roundTripped.snapshot.scanMinDurationSec)
        assertNull(roundTripped.snapshot.onlinePreferredQuality)
        assertNull(roundTripped.snapshot.onlineSourceHubJson)
        assertNull(roundTripped.snapshot.onlineMetadataServicesJson)
        assertTrue(roundTripped.plugins.isEmpty())
        assertNotNull(roundTripped.userData)
        assertEquals(1, roundTripped.userData!!.playStats.size)
        assertTrue(roundTripped.userData!!.playlists.isEmpty())
        assertTrue(roundTripped.userData!!.tracks.isEmpty())
        assertTrue(roundTripped.userData!!.localOnlineLinks.isEmpty())

        // Filter to keep playlists + local-online links and verify round-trip of localOnlineLinks.
        val playlistsOnly = CairnConfigBackupManager.filterBundle(
            fullBundle,
            setOf(BackupSection.FAVORITES_AND_PLAYLISTS)
        )
        val playlistsDecoded = CairnConfigBackupManager.decodeBackupBytes(
            CairnConfigBackupManager.encodeZipBundle(playlistsOnly)
        ).getOrThrow()
        assertEquals(1, playlistsDecoded.userData!!.localOnlineLinks.size)
        assertEquals("local:99", playlistsDecoded.userData!!.localOnlineLinks.first().localTrackId)
        assertEquals("https://example.com/echo.jpg", playlistsDecoded.userData!!.localOnlineLinks.first().artworkUri)
        assertEquals(1, playlistsDecoded.userData!!.tracks.size)
        assertTrue(playlistsDecoded.userData!!.playStats.isEmpty())

        assertEquals("2027-01-01 02:45", CairnConfigBackupManager.formatExportedAtDisplay("2027-01-01T02:45:10+0800"))
    }

    @Test
    fun roundTripPreservesAudioEffectsAndAppUsageStats() {
        val bands = listOf(4f, 3f, 1.5f, -1f, -1.5f, 0.5f, 2.5f, 3.5f, 4f, 3.5f)
        val customPresetsJson = """[{"id":"user:desk","name":"书桌听感","bands":[2,1.5,0,0,1,2,1.5,1,0.5,0],"updatedAt":1700000000000}]"""
        val bundle = ConfigBackupBundle(
            snapshot = CairnConfigSnapshot(
                edition = "full",
                audioVolumePercent = 120,
                audioLoudnessEnabled = true,
                audioLoudnessTargetLufs = -14.0f,
                audioEqEnabled = true,
                audioEqPresetId = "user:desk",
                audioEqBands = bands,
                audioEqCustomPresetsJson = customPresetsJson
            ),
            userData = UserDataBackup(
                playStats = listOf(
                    PlayStatsBackupEntry(
                        trackId = "local:1",
                        completeCount = 5,
                        skipCount = 1,
                        lastPlayedAt = 1_700_000_000_000L,
                        playCount = 7,
                        totalListenMs = 950_000L,
                        firstListenAt = 1_695_000_000_000L
                    )
                ),
                appUsage = AppUsageStats(
                    appOpenCount = 14,
                    totalListenMs = 4_200_000L,
                    firstOpenAtMs = 1_690_000_000_000L,
                    lastOpenAtMs = 1_700_000_000_000L
                )
            )
        )

        val decoded = CairnConfigBackupManager.decodeBackupBytes(
            CairnConfigBackupManager.encodeZipBundle(bundle)
        ).getOrThrow()

        assertEquals(120, decoded.snapshot.audioVolumePercent)
        assertEquals(true, decoded.snapshot.audioLoudnessEnabled)
        assertEquals(-14.0f, decoded.snapshot.audioLoudnessTargetLufs!!, 0.01f)
        assertEquals(true, decoded.snapshot.audioEqEnabled)
        assertEquals("user:desk", decoded.snapshot.audioEqPresetId)
        assertEquals(bands, decoded.snapshot.audioEqBands)
        assertEquals(customPresetsJson, decoded.snapshot.audioEqCustomPresetsJson)

        val restoredUser = decoded.userData!!
        assertEquals(7, restoredUser.playStats.first().playCount)
        assertEquals(950_000L, restoredUser.playStats.first().totalListenMs)
        assertEquals(1_695_000_000_000L, restoredUser.playStats.first().firstListenAt)
        assertEquals(14, restoredUser.appUsage!!.appOpenCount)
        assertEquals(4_200_000L, restoredUser.appUsage!!.totalListenMs)
    }
}
