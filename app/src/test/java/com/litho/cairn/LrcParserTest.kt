package com.litho.cairn

import com.litho.cairn.data.local.CairnOnlineMarker
import com.litho.cairn.data.model.Track
import com.litho.cairn.data.model.TrackSourceType
import com.litho.cairn.lyrics.LrcParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.Deflater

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
        // Lookahead activates upcoming line 240ms early so animation settles at timestamp
        assertEquals(0, parsed.findActiveIndexWithLead(1260L, 240L))
        assertEquals(1, parsed.findActiveIndexWithLead(5010L, 240L))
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

    @Test
    fun parseYrcQrcKrcAndEnhancedLrcVerbatimFormats() {
        val yrc = """
            {"t":0,"c":[{"tx":"作词: Test"}]}
            [1000,2000](1000,500,0)你(1500,500,0)好(2000,1000,0)世界
        """.trimIndent()
        val trans = "[00:01.00]Hello World"
        val yrcParsed = LrcParser.parse(rawLrc = null, rawTranslation = trans, rawVerbatim = yrc)
        assertTrue(yrcParsed.isVerbatim)
        assertEquals(1, yrcParsed.lines.size)
        assertEquals("你好世界", yrcParsed.lines[0].text)
        assertEquals("Hello World", yrcParsed.lines[0].translation)
        assertEquals(3, yrcParsed.lines[0].words.size)
        assertEquals(1500L, yrcParsed.lines[0].words[1].startMs)

        val qrc = "[2000,1500]星(2000,400)河(2400,600)长明(3000,500)"
        val qrcParsed = LrcParser.parse(qrc)
        assertTrue(qrcParsed.isVerbatim)
        assertEquals("星河长明", qrcParsed.lines[0].text)
        assertEquals(3, qrcParsed.lines[0].words.size)
        assertEquals("长明", qrcParsed.lines[0].words[2].text)

        val krcText = "[5000,2000]<0,400,0>风<400,600,0>吹<1000,1000,0>过"
        val krcBytes = encodeMockKrc(krcText)
        val decodedKrc = LrcParser.decodeKrcBytes(krcBytes)
        assertNotNull(decodedKrc)
        val krcParsed = LrcParser.parse(decodedKrc)
        assertTrue(krcParsed.isVerbatim)
        assertEquals("风吹过", krcParsed.lines[0].text)
        assertEquals(5400L, krcParsed.lines[0].words[1].startMs)

        val enhancedLrc = """
            [00:10.00]<00:10.00>One <00:10.50>Two <00:11.00>Three
            [00:12.00]Plain line
        """.trimIndent()
        val enhParsed = LrcParser.parse(enhancedLrc)
        assertTrue(enhParsed.isVerbatim)
        assertEquals(2, enhParsed.lines.size)
        assertEquals("One Two Three", enhParsed.lines[0].text)
        assertEquals(3, enhParsed.lines[0].words.size)
        assertEquals(500L, enhParsed.lines[0].words[0].durationMs)

        // Broken verbatim payload silently falls back to standard LRC
        val fallbackParsed = LrcParser.parse(
            rawLrc = "[00:02.00]Fallback line",
            rawVerbatim = "corrupt_unparseable_payload"
        )
        assertFalse(fallbackParsed.isVerbatim)
        assertEquals(1, fallbackParsed.lines.size)
        assertEquals("Fallback line", fallbackParsed.lines[0].text)
    }

    @Test
    fun cairnOnlineMarkerRoundTrip() {
        val online = Track(
            id = Track.pluginTrackId("wy", "186016"),
            sourceType = TrackSourceType.PLUGIN,
            pluginId = "wy",
            sourceTrackId = "186016",
            title = "晴天",
            artist = "周杰伦",
            album = "叶惠美"
        )
        val marker = CairnOnlineMarker.fromTrack(online, "high")
        val comment = marker.toCommentString()
        val parsed = CairnOnlineMarker.parseComment(comment)
        assertNotNull(parsed)
        assertEquals("wy", parsed?.platform)
        assertEquals("186016", parsed?.sourceId)
        assertEquals("plugin:wy:186016", parsed?.trackId)
        assertEquals("high", parsed?.quality)

        val wrapped = marker.toExtraJsonWrapper()
        val parsedExtra = CairnOnlineMarker.parseExtraJson(wrapped)
        assertNotNull(parsedExtra)
        assertEquals("plugin:wy:186016", parsedExtra?.trackId)
    }

    private fun encodeMockKrc(text: String): ByteArray {
        val key = byteArrayOf(
            0x40, 0x47, 0x61, 0x77, 0x5E, 0x32, 0x74, 0x47,
            0x51, 0x36, 0x31, 0x2D, 0xCE.toByte(), 0xD2.toByte(), 0x6E, 0x69
        )
        val raw = text.toByteArray(StandardCharsets.UTF_8)
        val deflater = Deflater()
        deflater.setInput(raw)
        deflater.finish()
        val compressed = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            compressed.write(buf, 0, n)
        }
        deflater.end()
        val compBytes = compressed.toByteArray()
        val out = ByteArray(4 + compBytes.size)
        out[0] = 'k'.code.toByte()
        out[1] = 'r'.code.toByte()
        out[2] = 'c'.code.toByte()
        out[3] = '1'.code.toByte()
        for (i in compBytes.indices) {
            out[4 + i] = (compBytes[i].toInt() xor key[i % key.size].toInt()).toByte()
        }
        return out
    }
}
