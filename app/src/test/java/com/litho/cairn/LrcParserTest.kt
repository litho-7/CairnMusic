package com.litho.cairn

import com.litho.cairn.data.model.Track
import com.litho.cairn.data.model.TrackSourceType
import com.litho.cairn.lyrics.LrcParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LrcParserTest {

    @Test
    fun parseSyncedLrcWithMultiTimestampsAndTranslation() {
        val mainLrc = """
            [00:01.50][00:10.00]Hello Cairn
            [00:05.250]Second line
        """.trimIndent()
        val transLrc = """
            [00:01.55]你好 Cairn
            [00:05.30]第二行
        """.trimIndent()

        val parsed = LrcParser.parse(mainLrc, transLrc)
        assertTrue(parsed.isSynced)
        assertEquals(3, parsed.lines.size)

        assertEquals(1500L, parsed.lines[0].timestampMs)
        assertEquals("Hello Cairn", parsed.lines[0].text)
        assertEquals("你好 Cairn", parsed.lines[0].translation)

        assertEquals(5250L, parsed.lines[1].timestampMs)
        assertEquals("Second line", parsed.lines[1].text)
        assertEquals("第二行", parsed.lines[1].translation)

        assertEquals(10000L, parsed.lines[2].timestampMs)
        assertEquals(0, parsed.findActiveIndex(2000L))
        assertEquals(1, parsed.findActiveIndex(5250L))
        assertEquals(2, parsed.findActiveIndex(12000L))
        assertEquals(-1, parsed.findActiveIndex(500L))
    }

    @Test
    fun parseInlineSameTimestampBilingualLrcMergesTranslation() {
        val inlineBilingual = """
            [00:18.19]Wanna be in it forever girl
            [00:18.19]愿永困在此刻
            [00:30.08]I want you bad
            [00:30.08]心昭然无须隐
        """.trimIndent()

        val parsed = LrcParser.parse(inlineBilingual)
        assertTrue(parsed.isSynced)
        assertEquals(2, parsed.lines.size)

        assertEquals(18190L, parsed.lines[0].timestampMs)
        assertEquals("Wanna be in it forever girl", parsed.lines[0].text)
        assertEquals("愿永困在此刻", parsed.lines[0].translation)

        assertEquals(30080L, parsed.lines[1].timestampMs)
        assertEquals("I want you bad", parsed.lines[1].text)
        assertEquals("心昭然无须隐", parsed.lines[1].translation)

        assertEquals(1, parsed.findActiveIndex(30080L))
    }

    @Test
    fun parsePlainTextLyricsFallback() {
        val raw = "Line one\nLine two"
        val parsed = LrcParser.parse(raw)
        assertFalse(parsed.isSynced)
        assertEquals(2, parsed.lines.size)
        assertEquals("Line one", parsed.lines[0].text)
    }

    @Test
    fun unifiedTrackPlaybackUriMatchesSourceType() {
        val local = Track(
            id = Track.localId(42L),
            sourceType = TrackSourceType.LOCAL,
            sourceTrackId = "42",
            title = "Local Song",
            artist = "Artist",
            album = "Album",
            contentUri = "content://media/external/audio/media/42"
        )
        assertEquals("content://media/external/audio/media/42", local.toPlaybackUri())

        val online = Track(
            id = Track.pluginTrackId("cairn_src", "song_99"),
            sourceType = TrackSourceType.PLUGIN,
            pluginId = "cairn_src",
            sourceTrackId = "song_99",
            title = "Online Song",
            artist = "Artist",
            album = "Album"
        )
        assertEquals("cairn-plugin://cairn_src/song_99", online.toPlaybackUri())
    }

    @Test
    fun pluginUriRoundTripHandlesSpecialCharacters() {
        val standardUri = Track.buildPluginUri("cairn_src", "song_99")
        assertEquals("cairn-plugin://cairn_src/song_99", standardUri)
        assertEquals("cairn_src" to "song_99", Track.parsePluginUri(standardUri))

        val specialId = "dir/song?id=1#frag%20 name"
        val encodedUri = Track.buildPluginUri("cairn_src", specialId)
        assertEquals("cairn_src" to specialId, Track.parsePluginUri(encodedUri))
    }
}
