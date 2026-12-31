package com.litho.cairn.data.local

import com.litho.cairn.data.model.Track
import com.litho.cairn.data.model.TrackSourceType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalOnlineLinkTest {

    private fun localTrack(
        id: String = "local:1",
        title: String = "晴天",
        artist: String = "周杰伦",
        album: String = "叶惠美",
        durationMs: Long = 269_000L,
        filePath: String? = "/storage/emulated/0/Music/晴天 - 周杰伦.flac",
        bitrateKbps: Int = 980,
        mimeType: String? = "audio/flac",
        extraJson: String? = null
    ) = Track(
        id = id,
        sourceType = TrackSourceType.LOCAL,
        sourceTrackId = id,
        title = title,
        artist = artist,
        album = album,
        durationMs = durationMs,
        filePath = filePath,
        contentUri = "content://media/external/audio/media/${id.substringAfter(':')}",
        bitrateKbps = bitrateKbps,
        mimeType = mimeType,
        extraJson = extraJson
    )

    private fun onlineTrack(
        platform: String = "wy",
        sourceId: String = "186016",
        title: String = "晴天",
        artist: String = "周杰伦",
        album: String = "叶惠美",
        durationMs: Long = 269_500L,
        artworkUri: String? = "https://example.com/cover.jpg"
    ) = Track(
        id = Track.pluginTrackId(platform, sourceId),
        sourceType = TrackSourceType.PLUGIN,
        pluginId = platform,
        sourceTrackId = sourceId,
        title = title,
        artist = artist,
        album = album,
        durationMs = durationMs,
        artworkUri = artworkUri
    )

    @Test
    fun cairnOnlineMarkerRoundTripsManualLinkAndArtworkWhileKeepingLegacyCompatible() {
        val online = onlineTrack()
        val marker = CairnOnlineMarker.fromTrack(online, quality = "super", manualLink = true)
        val wrapped = marker.toExtraJsonWrapper()
        assertTrue(wrapped.contains("\"manualLink\":true"))
        assertTrue(wrapped.contains("\"artworkUri\":\"https://example.com/cover.jpg\""))

        val parsed = CairnOnlineMarker.parseExtraJson(wrapped)
        assertNotNull(parsed)
        assertEquals("wy", parsed!!.platform)
        assertEquals("186016", parsed.sourceId)
        assertEquals(online.id, parsed.trackId)
        assertEquals("super", parsed.quality)
        assertTrue(parsed.manualLink)
        assertEquals("https://example.com/cover.jpg", parsed.artworkUri)

        // Legacy marker without manualLink or artworkUri still parses cleanly with defaults
        val legacyJson = "{\"cairnOnline\":{\"v\":1,\"source\":\"online\",\"platform\":\"tx\",\"sourceId\":\"abc\",\"trackId\":\"plugin:tx:abc\",\"quality\":\"high\"}}"
        val parsedLegacy = CairnOnlineMarker.parseExtraJson(legacyJson)
        assertNotNull(parsedLegacy)
        assertFalse(parsedLegacy!!.manualLink)
        assertEquals("", parsedLegacy.artworkUri)
        assertEquals("high", parsedLegacy.quality)
    }

    @Test
    fun infersQualityTierFromLocalTrackFormatAndBitrate() {
        assertEquals("super", CairnOnlineMarker.inferQualityForLocalTrack(localTrack(mimeType = "audio/flac", bitrateKbps = 900)))
        assertEquals("super", CairnOnlineMarker.inferQualityForLocalTrack(localTrack(filePath = "/Music/a.wav", mimeType = null, bitrateKbps = 0)))
        assertEquals("high", CairnOnlineMarker.inferQualityForLocalTrack(localTrack(filePath = "/Music/a.mp3", mimeType = "audio/mpeg", bitrateKbps = 320)))
        assertEquals("standard", CairnOnlineMarker.inferQualityForLocalTrack(localTrack(filePath = "/Music/a.mp3", mimeType = "audio/mpeg", bitrateKbps = 192)))
        assertEquals("low", CairnOnlineMarker.inferQualityForLocalTrack(localTrack(filePath = "/Music/a.mp3", mimeType = "audio/mpeg", bitrateKbps = 128)))
        assertEquals("standard", CairnOnlineMarker.inferQualityForLocalTrack(localTrack(filePath = "/Music/a.mp3", mimeType = "audio/mpeg", bitrateKbps = 0)))
    }

    @Test
    fun distinguishesOnlinePlaybackStyleAcrossPureLocalDownloadedLinkedAndStoreFlavor() {
        val pureLocal = localTrack()
        val online = onlineTrack()
        val downloadedLocal = localTrack(
            extraJson = CairnOnlineMarker.fromTrack(online, quality = "high", manualLink = false).toExtraJsonWrapper()
        )
        val manuallyLinkedLocal = localTrack(
            extraJson = LocalOnlineLink.create(pureLocal, online).toCairnOnlineMarker().toExtraJsonWrapper()
        )

        // Full flavor (onlineEnabled = true): downloaded & linked local tracks use online playback style
        assertFalse(pureLocal.usesOnlinePlaybackStyle(onlineEnabled = true))
        assertTrue(online.usesOnlinePlaybackStyle(onlineEnabled = true))
        assertTrue(downloadedLocal.usesOnlinePlaybackStyle(onlineEnabled = true))
        assertTrue(manuallyLinkedLocal.usesOnlinePlaybackStyle(onlineEnabled = true))

        assertFalse(downloadedLocal.isManuallyLinkedLocal())
        assertTrue(manuallyLinkedLocal.isManuallyLinkedLocal())
        assertEquals("wy", downloadedLocal.resolvedOnlinePlatformCode())
        assertEquals("wy", manuallyLinkedLocal.resolvedOnlinePlatformCode())
        assertNull(pureLocal.toOnlineTrackIdentity())
        assertEquals(online.id, manuallyLinkedLocal.toOnlineTrackIdentity()?.id)

        // Store flavor (onlineEnabled = false): everything renders in local playback style
        assertFalse(pureLocal.usesOnlinePlaybackStyle(onlineEnabled = false))
        assertFalse(online.usesOnlinePlaybackStyle(onlineEnabled = false))
        assertFalse(downloadedLocal.usesOnlinePlaybackStyle(onlineEnabled = false))
        assertFalse(manuallyLinkedLocal.usesOnlinePlaybackStyle(onlineEnabled = false))
    }

    @Test
    fun applyLinksToLocalTracksMatchesByIdAndMigratesByFilePathAcrossRescans() {
        val onlineA = onlineTrack(platform = "wy", sourceId = "101", title = "青花瓷")
        val onlineB = onlineTrack(platform = "tx", sourceId = "202", title = "稻香")

        val trackA = localTrack(id = "local:10", title = "青花瓷", filePath = "/Music/qhc.flac")
        // Track B had its MediaStore ID reassigned from local:20 -> local:99 after rescan
        val trackB = localTrack(id = "local:99", title = "稻香", filePath = "/Music/daoxiang.mp3")
        val trackC = localTrack(id = "local:30", title = "纯本地曲目", filePath = "/Music/local.mp3")

        val linkA = LocalOnlineLink.create(trackA, onlineA)
        val linkB = LocalOnlineLink.create(trackB.copy(id = "local:20"), onlineB)

        val (merged, migrations) = LocalOnlineLinkMatcher.applyLinksToLocalTracks(
            localTracks = listOf(trackA, trackB, trackC),
            links = listOf(linkA, linkB)
        )

        assertEquals(listOf("local:20" to "local:99"), migrations)
        assertTrue(merged[0].isManuallyLinkedLocal())
        assertEquals("wy", merged[0].resolvedOnlinePlatformCode())
        assertTrue(merged[1].isManuallyLinkedLocal())
        assertEquals("tx", merged[1].resolvedOnlinePlatformCode())
        assertFalse(merged[2].isPairedOnlineLocal())
    }

    @Test
    fun mergeSearchResultsDoesNotSwallowOnlineResultsForUnlinkedLocalFiles() {
        val unlinkedLocal = localTrack(id = "local:1", title = "晴天", artist = "周杰伦")
        val onlineWy = onlineTrack(platform = "wy", sourceId = "186016", title = "晴天", artist = "周杰伦")
        val onlineTx = onlineTrack(platform = "tx", sourceId = "0039Mn", title = "晴天", artist = "周杰伦")

        // Before linking: both the unlinked local file AND online results remain visible so the user can link
        val (beforeList, beforeDownloaded) = LocalOnlineLinkMatcher.mergeSearchResults(
            localMatches = listOf(unlinkedLocal),
            allLocalTracks = listOf(unlinkedLocal),
            onlineTracks = listOf(onlineWy, onlineTx)
        )
        assertEquals(3, beforeList.size)
        assertTrue(beforeDownloaded.isEmpty())

        // After linking unlinkedLocal -> onlineWy: onlineWy collapses into the linked local entry marked downloaded
        val linkedLocal = unlinkedLocal.copy(
            extraJson = LocalOnlineLink.create(unlinkedLocal, onlineWy).toCairnOnlineMarker().toExtraJsonWrapper()
        )
        val (afterList, afterDownloaded) = LocalOnlineLinkMatcher.mergeSearchResults(
            localMatches = listOf(linkedLocal),
            allLocalTracks = listOf(linkedLocal),
            onlineTracks = listOf(onlineWy, onlineTx)
        )
        assertEquals(2, afterList.size)
        assertEquals(setOf(linkedLocal.id), afterDownloaded)
        assertTrue(afterList.any { it.id == linkedLocal.id })
        assertTrue(afterList.any { it.id == onlineTx.id })
        assertFalse(afterList.any { it.id == onlineWy.id })
    }

    @Test
    fun rankCandidatesPrioritizesBestMatchesAndSupportsFilenameSearch() {
        val target = onlineTrack(platform = "wy", sourceId = "186016", title = "晴天", artist = "周杰伦", durationMs = 269_000L)
        val exact = localTrack(id = "local:1", title = "晴天", artist = "周杰伦", durationMs = 269_200L)
        val filenameOnly = localTrack(
            id = "local:2",
            title = "Track 03",
            artist = "未知艺术家",
            durationMs = 268_000L,
            filePath = "/Music/Downloads/晴天_hq.flac"
        )
        val unrelated = localTrack(
            id = "local:3",
            title = "夜曲",
            artist = "周杰伦",
            durationMs = 226_000L,
            filePath = "/storage/emulated/0/Music/夜曲 - 周杰伦.flac"
        )

        val ranked = LocalOnlineLinkMatcher.rankCandidates(listOf(unrelated, filenameOnly, exact), target)
        assertEquals("local:1", ranked[0].track.id)
        assertTrue(ranked[0].isRecommended)
        assertEquals("local:2", ranked[1].track.id)

        val filteredByFile = LocalOnlineLinkMatcher.rankCandidates(listOf(unrelated, filenameOnly, exact), target, query = "_hq")
        assertEquals(1, filteredByFile.size)
        assertEquals("local:2", filteredByFile[0].track.id)
    }

    @Test
    fun cairnOnlineMarkerParsesFieldsContainingBracesAndEscapedQuotes() {
        val tricky = onlineTrack(
            platform = "wy",
            sourceId = "777",
            title = "Song {Remix} \"Live\"",
            artist = "A {ft. B}",
            album = "Album {Vol. 1}",
            artworkUri = "https://cdn.example.com/art?spec={size}"
        )
        val wrapped = CairnOnlineMarker.fromTrack(tricky, quality = "super", manualLink = true).toExtraJsonWrapper()
        val parsed = CairnOnlineMarker.parseExtraJson(wrapped)
        assertNotNull(parsed)
        assertEquals("wy", parsed!!.platform)
        assertEquals("777", parsed.sourceId)
        assertEquals("Song {Remix} \"Live\"", parsed.title)
        assertEquals("A {ft. B}", parsed.artist)
        assertEquals("Album {Vol. 1}", parsed.album)
        assertEquals("https://cdn.example.com/art?spec={size}", parsed.artworkUri)
        assertTrue(parsed.manualLink)
    }

    @Test
    fun mergeSearchResultsMergesAlternateIdsEnrichesMetadataAndPreservesInPlaceRank() {
        val rawLocal = localTrack(
            id = "local:55",
            title = "Track 05",
            artist = "未知艺术家",
            album = "未知专辑",
            durationMs = 269_000L,
            filePath = "/Music/track_05.flac"
        )
        val onlineTx = Track(
            id = "plugin:qq:0039MnYb0qxYhV",
            sourceType = TrackSourceType.PLUGIN,
            pluginId = "qq",
            sourceTrackId = "0039MnYb0qxYhV",
            title = "晴天",
            artist = "周杰伦",
            album = "叶惠美",
            durationMs = 269_500L,
            artworkUri = "https://cdn.example.com/qingtian.jpg",
            extraJson = "{\"source\":\"tx\",\"songmid\":\"0039MnYb0qxYhV\",\"songId\":\"97773\"}"
        )
        val linkedLocal = rawLocal.copy(
            extraJson = LocalOnlineLink.create(rawLocal, onlineTx).toCairnOnlineMarker().toExtraJsonWrapper()
        )
        // Search result returned from another card using numeric songId + normalized tx platform code
        val onlineTxFromOtherCard = Track(
            id = "plugin:tx:97773",
            sourceType = TrackSourceType.PLUGIN,
            pluginId = "tx",
            sourceTrackId = "97773",
            title = "晴天",
            artist = "周杰伦",
            album = "叶惠美",
            durationMs = 269_500L,
            artworkUri = "https://cdn.example.com/qingtian.jpg",
            extraJson = "{\"source\":\"tx\",\"songmid\":\"0039mnyb0qxyhv\",\"songId\":\"97773\"}"
        )
        val topOnline = onlineTrack(platform = "wy", sourceId = "100", title = "晴天", artist = "周杰伦")

        // When linkedLocal is NOT in localMatches (e.g., platform filter or unrelated local filename),
        // it merges IN-PLACE at onlineTx's rank (index 1) and enriches missing artist/album/cover!
        val (merged, downloaded) = LocalOnlineLinkMatcher.mergeSearchResults(
            localMatches = emptyList(),
            allLocalTracks = listOf(linkedLocal),
            onlineTracks = listOf(topOnline, onlineTxFromOtherCard)
        )
        assertEquals(2, merged.size)
        assertEquals(topOnline.id, merged[0].id)
        assertEquals(linkedLocal.id, merged[1].id)
        assertEquals("周杰伦", merged[1].artist)
        assertEquals("叶惠美", merged[1].album)
        assertEquals("https://cdn.example.com/qingtian.jpg", merged[1].artworkUri)
        assertEquals(setOf(linkedLocal.id), downloaded)

        // LocalTrackSearch also matches linked online title/artist even when local filename is generic
        val foundLocally = com.litho.cairn.data.repository.LocalTrackSearch.search(listOf(linkedLocal), "晴天 周杰伦")
        assertEquals(listOf(linkedLocal), foundLocally)
    }

    @Test
    fun mergeSearchResultsDeduplicatesSamePlatformCanonicalOnlineResults() {
        val onlineWyA = onlineTrack(platform = "wy", sourceId = "186016", title = "晴天")
        val onlineWyB = Track(
            id = "plugin:netease:186016",
            sourceType = TrackSourceType.PLUGIN,
            pluginId = "netease",
            sourceTrackId = "186016",
            title = "晴天",
            artist = "周杰伦",
            album = "叶惠美"
        )
        val (merged, _) = LocalOnlineLinkMatcher.mergeSearchResults(
            localMatches = emptyList(),
            allLocalTracks = emptyList(),
            onlineTracks = listOf(onlineWyA, onlineWyB)
        )
        assertEquals(1, merged.size)
        assertEquals(onlineWyA.id, merged[0].id)
    }
}
