package com.litho.cairn.ui.common

import com.litho.cairn.data.local.CairnOnlineMarker
import com.litho.cairn.data.model.Track
import com.litho.cairn.data.model.TrackSourceType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackTagResolverTest {

    private fun onlineTrack(
        platform: String,
        sourceId: String,
        title: String,
        artist: String,
        album: String = "叶惠美",
        extraJson: String? = null
    ) = Track(
        id = Track.pluginTrackId(platform, sourceId),
        sourceType = TrackSourceType.PLUGIN,
        pluginId = platform,
        sourceTrackId = sourceId,
        title = title,
        artist = artist,
        album = album,
        extraJson = extraJson
    )

    private fun localTrack(
        id: String,
        title: String,
        artist: String,
        album: String = "未知专辑",
        extraJson: String? = null
    ) = Track(
        id = id,
        sourceType = TrackSourceType.LOCAL,
        sourceTrackId = id,
        title = title,
        artist = artist,
        album = album,
        extraJson = extraJson
    )

    @Test
    fun parsesExplicitOriginalFlagsFromMetadataJson() {
        assertEquals(true, TrackTagResolver.parseExplicitOriginalFlag("""{"isOriginal":true}"""))
        assertEquals(false, TrackTagResolver.parseExplicitOriginalFlag("""{"isOriginal":false}"""))
        assertEquals(true, TrackTagResolver.parseExplicitOriginalFlag("""{"originCoverType":1}"""))
        assertEquals(false, TrackTagResolver.parseExplicitOriginalFlag("""{"originCoverType":2}"""))
        assertEquals(false, TrackTagResolver.parseExplicitOriginalFlag("""{"isCover":true}"""))
        assertNull(TrackTagResolver.parseExplicitOriginalFlag("""{"source":"wy"}"""))
        assertNull(TrackTagResolver.parseExplicitOriginalFlag(null))
    }

    @Test
    fun resolvesOriginalBadgeStrictlyFromMetadataServiceFlags() {
        val wyOriginalOnline = onlineTrack(
            platform = "wy",
            sourceId = "186016",
            title = "晴天",
            artist = "周杰伦",
            extraJson = """{"source":"wy","isOriginal":true}"""
        )
        val downloadedLinked = localTrack(
            id = "local:10",
            title = "晴天",
            artist = "周杰伦",
            album = "叶惠美",
            extraJson = CairnOnlineMarker.fromTrack(wyOriginalOnline, quality = "super", manualLink = true)
                .toExtraJsonWrapper()
        )
        val wyNoMetadataFlag = onlineTrack("wy", "186099", "晴天", "周杰伦", extraJson = """{"source":"wy"}""")
        val wyCoverFlag = onlineTrack(
            platform = "wy",
            sourceId = "999999",
            title = "晴天",
            artist = "翻唱达人",
            extraJson = """{"source":"wy","originCoverType":2}"""
        )
        val txOriginal = onlineTrack("tx", "0039Mn", "晴天", "周杰伦", extraJson = """{"isOriginal":true}""")
        val txExplicitCover = onlineTrack("tx", "004444", "晴天", "某歌手", extraJson = """{"isOriginal":false}""")
        val pureLocal = localTrack("local:20", "自制录音", "我")

        val tracks = listOf(downloadedLinked, wyNoMetadataFlag, wyCoverFlag, txOriginal, txExplicitCover, pureLocal)
        val resolved = TrackTagResolver.resolveBatchTags(
            tracks = tracks,
            downloadedTrackIds = setOf(downloadedLinked.id),
            onlineEnabled = true
        )

        // 1. Downloaded/linked online track preserves metadata-sourced isOriginal=true: [✓已下载] -> [网易云] -> [原唱]
        val linkedTags = resolved[downloadedLinked.id]!!
        assertTrue(linkedTags.isDownloaded)
        assertEquals("网易云", linkedTags.sourceLabel)
        assertTrue(linkedTags.isOriginal)
        assertEquals(
            listOf(TrackTagKind.DOWNLOADED, TrackTagKind.SOURCE, TrackTagKind.ORIGINAL),
            linkedTags.toOrderedTags().map { it.kind }
        )

        // 2. Online track with no metadata original flag: NEVER fabricates 原唱 via Kotlin heuristics
        val noFlagTags = resolved[wyNoMetadataFlag.id]!!
        assertEquals("网易云", noFlagTags.sourceLabel)
        assertFalse(noFlagTags.isOriginal)

        // 3. Cover flagged via originCoverType=2: NOT marked original
        assertFalse(resolved[wyCoverFlag.id]!!.isOriginal)

        // 4. QQ Music explicit original from metadata service: [QQ音乐] -> [原唱]
        val txOrigTags = resolved[txOriginal.id]!!
        assertFalse(txOrigTags.isDownloaded)
        assertEquals("QQ音乐", txOrigTags.sourceLabel)
        assertTrue(txOrigTags.isOriginal)

        // 5. QQ Music explicit non-original
        assertFalse(resolved[txExplicitCover.id]!!.isOriginal)

        // 6. Pure local track: no redundant source badge, not downloaded-check, not original
        val pureLocalTags = resolved[pureLocal.id]!!
        assertFalse(pureLocalTags.isDownloaded)
        assertNull(pureLocalTags.sourceLabel)
        assertFalse(pureLocalTags.isOriginal)

        // 7. Store flavor (onlineEnabled = false): everything renders cleanly without online badges
        val storeTags = TrackTagResolver.resolveBatchTags(
            tracks = listOf(downloadedLinked, pureLocal),
            downloadedTrackIds = emptySet(),
            onlineEnabled = false
        )
        assertFalse(storeTags[downloadedLinked.id]!!.isDownloaded)
        assertNull(storeTags[downloadedLinked.id]!!.sourceLabel)
        assertFalse(storeTags[downloadedLinked.id]!!.isOriginal)
    }

    @Test
    fun appliesExplicitOriginalOverridesFromLiveMetadataSearch() {
        val legacyLinked = localTrack(
            id = "local:30",
            title = "稻香",
            artist = "周杰伦",
            extraJson = CairnOnlineMarker(
                platform = "wy",
                sourceId = "186001",
                trackId = "plugin:wy:186001",
                quality = "super",
                manualLink = false
            ).toExtraJsonWrapper()
        )
        val resolved = TrackTagResolver.resolveBatchTags(
            tracks = listOf(legacyLinked),
            downloadedTrackIds = setOf(legacyLinked.id),
            onlineEnabled = true,
            explicitOriginalOverrides = mapOf(legacyLinked.id to true)
        )
        assertTrue(resolved[legacyLinked.id]!!.isOriginal)
    }

    @Test
    fun formatsArtistSubtitleWithoutUnknownAlbumNoise() {
        assertEquals("周杰伦 - 叶惠美", TrackTagResolver.formatArtistSubtitle(onlineTrack("wy", "1", "晴天", "周杰伦", "叶惠美")))
        assertEquals("周杰伦", TrackTagResolver.formatArtistSubtitle(localTrack("local:1", "晴天", "周杰伦", "未知专辑")))
        assertEquals("周杰伦", TrackTagResolver.formatArtistSubtitle(localTrack("local:2", "晴天", "周杰伦", "")))
    }
}
