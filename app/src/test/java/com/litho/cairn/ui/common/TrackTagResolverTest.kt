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
    fun parsesExplicitOriginalFlagsFromExtraJson() {
        assertEquals(true, TrackTagResolver.parseExplicitOriginalFlag("""{"isOriginal":true}"""))
        assertEquals(false, TrackTagResolver.parseExplicitOriginalFlag("""{"isOriginal":false}"""))
        assertEquals(true, TrackTagResolver.parseExplicitOriginalFlag("""{"originCoverType":1}"""))
        assertEquals(false, TrackTagResolver.parseExplicitOriginalFlag("""{"originCoverType":2}"""))
        assertEquals(false, TrackTagResolver.parseExplicitOriginalFlag("""{"isCover":true}"""))
        assertNull(TrackTagResolver.parseExplicitOriginalFlag("""{"source":"wy"}"""))
        assertNull(TrackTagResolver.parseExplicitOriginalFlag(null))
    }

    @Test
    fun detectsNonOriginalDerivativeVersionsAccurately() {
        assertTrue(TrackTagResolver.looksLikeNonOriginalVersion("晴天 (Live)", "演唱会"))
        assertTrue(TrackTagResolver.looksLikeNonOriginalVersion("晴天 (女生翻唱版)", "翻唱合集"))
        assertTrue(TrackTagResolver.looksLikeNonOriginalVersion("晴天 (DJ版)", "热歌DJ"))
        assertTrue(TrackTagResolver.looksLikeNonOriginalVersion("晴天 (伴奏)", "叶惠美"))
        assertTrue(TrackTagResolver.looksLikeNonOriginalVersion("Sunny Day (Acoustic)", "Sessions"))
        assertFalse(TrackTagResolver.looksLikeNonOriginalVersion("晴天", "叶惠美"))
        // Should not false-positive on words containing "live" as substring (e.g. "Alive", "Deliver")
        assertFalse(TrackTagResolver.looksLikeNonOriginalVersion("Stay Alive", "Deliverance"))
    }

    @Test
    fun resolvesOrderedSearchTagsForDownloadedOnlineOriginalCoverAndPureLocalTracks() {
        val wyOriginalOnline = onlineTrack("wy", "186016", "晴天", "周杰伦")
        val downloadedLinked = localTrack(
            id = "local:10",
            title = "晴天",
            artist = "周杰伦",
            album = "叶惠美",
            extraJson = CairnOnlineMarker.fromTrack(wyOriginalOnline, quality = "super", manualLink = true).toExtraJsonWrapper()
        )
        val wyCoverDuplicate = onlineTrack("wy", "999999", "晴天", "翻唱达人", album = "翻唱精选")
        val wyLive = onlineTrack("wy", "186017", "晴天 (Live)", "周杰伦", album = "地表最强演唱会")
        val txOriginal = onlineTrack("tx", "0039Mn", "晴天", "周杰伦", extraJson = """{"isOriginal":true}""")
        val txExplicitCover = onlineTrack("tx", "004444", "晴天", "某歌手", extraJson = """{"isOriginal":false}""")
        val pureLocal = localTrack("local:20", "自制录音", "我")

        val tracks = listOf(downloadedLinked, wyCoverDuplicate, wyLive, txOriginal, txExplicitCover, pureLocal)
        val resolved = TrackTagResolver.resolveBatchTags(
            tracks = tracks,
            downloadedTrackIds = setOf(downloadedLinked.id),
            onlineEnabled = true
        )

        // 1. Downloaded/linked online track: [✓已下载] -> [网易云] -> [原唱]
        val linkedTags = resolved[downloadedLinked.id]!!
        assertTrue(linkedTags.isDownloaded)
        assertEquals("网易云", linkedTags.sourceLabel)
        assertTrue(linkedTags.isOriginal)
        assertEquals(
            listOf(TrackTagKind.DOWNLOADED, TrackTagKind.SOURCE, TrackTagKind.ORIGINAL),
            linkedTags.toOrderedTags().map { it.kind }
        )

        // 2. Second same-title entry on same platform (wy): NOT marked original
        val dupTags = resolved[wyCoverDuplicate.id]!!
        assertFalse(dupTags.isDownloaded)
        assertEquals("网易云", dupTags.sourceLabel)
        assertFalse(dupTags.isOriginal)

        // 3. Live version: NOT marked original
        assertFalse(resolved[wyLive.id]!!.isOriginal)

        // 4. QQ Music explicit original: [QQ音乐] -> [原唱]
        val txOrigTags = resolved[txOriginal.id]!!
        assertFalse(txOrigTags.isDownloaded)
        assertEquals("QQ音乐", txOrigTags.sourceLabel)
        assertTrue(txOrigTags.isOriginal)

        // 5. QQ Music explicit non-original
        assertFalse(resolved[txExplicitCover.id]!!.isOriginal)

        // 6. Pure local track: [本地], not downloaded-check, not original
        val pureLocalTags = resolved[pureLocal.id]!!
        assertFalse(pureLocalTags.isDownloaded)
        assertEquals("本地", pureLocalTags.sourceLabel)
        assertFalse(pureLocalTags.isOriginal)

        // 7. Store flavor (onlineEnabled = false): everything renders cleanly as local
        val storeTags = TrackTagResolver.resolveBatchTags(
            tracks = listOf(downloadedLinked, pureLocal),
            downloadedTrackIds = emptySet(),
            onlineEnabled = false
        )
        assertFalse(storeTags[downloadedLinked.id]!!.isDownloaded)
        assertEquals("本地", storeTags[downloadedLinked.id]!!.sourceLabel)
        assertFalse(storeTags[downloadedLinked.id]!!.isOriginal)
    }

    @Test
    fun formatsArtistSubtitleWithoutUnknownAlbumNoise() {
        assertEquals("周杰伦 - 叶惠美", TrackTagResolver.formatArtistSubtitle(onlineTrack("wy", "1", "晴天", "周杰伦", "叶惠美")))
        assertEquals("周杰伦", TrackTagResolver.formatArtistSubtitle(localTrack("local:1", "晴天", "周杰伦", "未知专辑")))
        assertEquals("周杰伦", TrackTagResolver.formatArtistSubtitle(localTrack("local:2", "晴天", "周杰伦", "")))
    }
}
