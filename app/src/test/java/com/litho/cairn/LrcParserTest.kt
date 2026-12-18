package com.litho.cairn

import com.litho.cairn.data.local.CairnOnlineMarker
import com.litho.cairn.data.model.Track
import com.litho.cairn.data.model.TrackSourceType
import com.litho.cairn.lyrics.LrcParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
    fun sameTimestampSingerLabelWithSeparateTranslationPreservesLabelThenLyricAndTranslation() {
        val mainLrc = """
            [00:23.10](The Kid LAROI)
            [00:23.10]I get drunk, wake up, I'm wasted still
            [00:26.50]I realize the time that I wasted here
        """.trimIndent()
        val transLrc = """
            [00:23.10]我买醉 醒来依然烂醉如泥
            [00:26.50]才意识到我在这里荒废的光阴
        """.trimIndent()

        val parsed = LrcParser.parse(mainLrc, transLrc)
        assertTrue(parsed.isSynced)
        assertEquals(2, parsed.lines.size)

        assertEquals(23100L, parsed.lines[0].timestampMs)
        assertEquals("(The Kid LAROI)", parsed.lines[0].speaker)
        assertEquals("I get drunk, wake up, I'm wasted still", parsed.lines[0].text)
        assertEquals("我买醉 醒来依然烂醉如泥", parsed.lines[0].translation)

        assertEquals(26500L, parsed.lines[1].timestampMs)
        assertNull(parsed.lines[1].speaker)
        assertEquals("I realize the time that I wasted here", parsed.lines[1].text)
        assertEquals("才意识到我在这里荒废的光阴", parsed.lines[1].translation)

        assertEquals(0, parsed.findActiveIndex(23100L))
        assertEquals(0, parsed.findActiveIndexWithLead(22900L, 240L))
    }

    @Test
    fun sameTimestampSingerLabelWithRepeatedLabelOrSlashPlaceholderInTranslation() {
        val mainLrc = """
            [00:23.10](The Kid LAROI)
            [00:23.10]I get drunk, wake up, I'm wasted still
            [00:30.00]Justin Bieber:
            [00:30.00]I do the same thing I told you that I never would
        """.trimIndent()
        val transLrc = """
            [00:23.10](The Kid LAROI)
            [00:23.10]我买醉 醒来依然烂醉如泥
            [00:30.00]//
            [00:30.00]我又重蹈覆辙 做着发誓不再做的事
        """.trimIndent()

        val parsed = LrcParser.parse(mainLrc, transLrc)
        assertEquals(2, parsed.lines.size)

        assertEquals("(The Kid LAROI)", parsed.lines[0].speaker)
        assertEquals("I get drunk, wake up, I'm wasted still", parsed.lines[0].text)
        assertEquals("我买醉 醒来依然烂醉如泥", parsed.lines[0].translation)

        assertEquals("Justin Bieber:", parsed.lines[1].speaker)
        assertEquals("I do the same thing I told you that I never would", parsed.lines[1].text)
        assertEquals("我又重蹈覆辙 做着发誓不再做的事", parsed.lines[1].translation)
    }

    @Test
    fun nearTimestampSingerLabelGivesPriorityToActualLyricLine() {
        val mainLrc = """
            [00:23.00](The Kid LAROI)
            [00:23.25]I get drunk, wake up, I'm wasted still
        """.trimIndent()
        val transLrc = """
            [00:23.00]我买醉 醒来依然烂醉如泥
        """.trimIndent()

        val parsed = LrcParser.parse(mainLrc, transLrc)
        assertEquals(1, parsed.lines.size)

        assertEquals(23250L, parsed.lines[0].timestampMs)
        assertEquals("(The Kid LAROI)", parsed.lines[0].speaker)
        assertEquals("I get drunk, wake up, I'm wasted still", parsed.lines[0].text)
        assertEquals("我买醉 醒来依然烂醉如泥", parsed.lines[0].translation)
    }

    @Test
    fun inlineSameTimestampSingerRoleAndCreditLabelsAreSeparatedCorrectly() {
        val inlineThreeLines = """
            [00:01.00]作词 : A
            [00:01.00]作曲 : B
            [00:23.10](The Kid LAROI)
            [00:23.10]I get drunk, wake up, I'm wasted still
            [00:23.10]我买醉 醒来依然烂醉如泥
        """.trimIndent()
        val parsedThree = LrcParser.parse(inlineThreeLines)
        assertEquals(3, parsedThree.lines.size)
        assertNull(parsedThree.lines[0].speaker)
        assertEquals("作词 : A", parsedThree.lines[0].text)
        assertNull(parsedThree.lines[0].translation)
        assertNull(parsedThree.lines[1].speaker)
        assertEquals("作曲 : B", parsedThree.lines[1].text)
        assertNull(parsedThree.lines[1].translation)
        assertEquals("(The Kid LAROI)", parsedThree.lines[2].speaker)
        assertEquals("I get drunk, wake up, I'm wasted still", parsedThree.lines[2].text)
        assertEquals("我买醉 醒来依然烂醉如泥", parsedThree.lines[2].translation)

        val inlineTwoLines = """
            [00:23.10](The Kid LAROI)
            [00:23.10]I get drunk, wake up, I'm wasted still
            [00:35.00]Justin Bieber：
            [00:35.00]I told you that I'd change
            [00:40.00]（男）
            [00:40.00]夜晚的风吹过
            [00:45.00][Verse 1]
            [00:45.00]City lights fade away
        """.trimIndent()
        val parsedTwo = LrcParser.parse(inlineTwoLines)
        assertEquals(4, parsedTwo.lines.size)
        assertEquals("(The Kid LAROI)", parsedTwo.lines[0].speaker)
        assertEquals("I get drunk, wake up, I'm wasted still", parsedTwo.lines[0].text)
        assertNull(parsedTwo.lines[0].translation)

        assertEquals("Justin Bieber：", parsedTwo.lines[1].speaker)
        assertEquals("I told you that I'd change", parsedTwo.lines[1].text)
        assertNull(parsedTwo.lines[1].translation)

        assertEquals("（男）", parsedTwo.lines[2].speaker)
        assertEquals("夜晚的风吹过", parsedTwo.lines[2].text)
        assertNull(parsedTwo.lines[2].translation)

        assertEquals("[Verse 1]", parsedTwo.lines[3].speaker)
        assertEquals("City lights fade away", parsedTwo.lines[3].text)
        assertNull(parsedTwo.lines[3].translation)
    }

    @Test
    fun standaloneFarApartSpeakerLabelIsPreservedAsOwnLine() {
        val raw = """
            [00:18.00](The Kid LAROI)
            [00:23.10]I get drunk, wake up, I'm wasted still
        """.trimIndent()
        val parsed = LrcParser.parse(raw)
        assertEquals(2, parsed.lines.size)
        assertEquals("(The Kid LAROI)", parsed.lines[0].text)
        assertNull(parsed.lines[0].speaker)
        assertEquals("I get drunk, wake up, I'm wasted still", parsed.lines[1].text)
        assertNull(parsed.lines[1].speaker)
    }

    @Test
    fun bracketedBackingVocalsStillMergeWithTranslation() {
        val inlineBacking = """
            [00:45.00](Ooh, yeah)
            [00:45.00]（哦，耶）
        """.trimIndent()
        val parsedInline = LrcParser.parse(inlineBacking)
        assertEquals(1, parsedInline.lines.size)
        assertNull(parsedInline.lines[0].speaker)
        assertEquals("(Ooh, yeah)", parsedInline.lines[0].text)
        assertEquals("（哦，耶）", parsedInline.lines[0].translation)

        val separateBacking = LrcParser.parse(
            rawLrc = "[00:45.00](Ooh, yeah)",
            rawTranslation = "[00:45.00]（哦，耶）"
        )
        assertEquals(1, separateBacking.lines.size)
        assertNull(separateBacking.lines[0].speaker)
        assertEquals("(Ooh, yeah)", separateBacking.lines[0].text)
        assertEquals("（哦，耶）", separateBacking.lines[0].translation)
    }

    @Test
    fun verbatimLinesWithSameTimestampSingerLabelAttachTranslationToLyricLine() {
        val yrc = """
            [23100,500](23100,500,0)(The Kid LAROI)
            [23100,3000](23100,400,0)I (23500,600,0)get (24100,800,0)drunk
        """.trimIndent()
        val trans = "[00:23.10]我买醉"

        val parsedYrc = LrcParser.parse(rawLrc = null, rawTranslation = trans, rawVerbatim = yrc)
        assertTrue(parsedYrc.isVerbatim)
        assertEquals(1, parsedYrc.lines.size)
        assertEquals("(The Kid LAROI)", parsedYrc.lines[0].speaker)
        assertEquals("I get drunk", parsedYrc.lines[0].text)
        assertEquals("我买醉", parsedYrc.lines[0].translation)
        assertEquals(3, parsedYrc.lines[0].words.size)

        val qrc = """
            [23100,500](The Kid LAROI)(23100,500)
            [23100,3000]I (23100,400)get (23500,600)drunk(24100,800)
        """.trimIndent()
        val parsedQrc = LrcParser.parse(rawLrc = null, rawTranslation = trans, rawVerbatim = qrc)
        assertTrue(parsedQrc.isVerbatim)
        assertEquals(1, parsedQrc.lines.size)
        assertEquals("(The Kid LAROI)", parsedQrc.lines[0].speaker)
        assertEquals("I get drunk", parsedQrc.lines[0].text)
        assertEquals("我买醉", parsedQrc.lines[0].translation)
        assertEquals(3, parsedQrc.lines[0].words.size)

        val krc = """
            [23100,500]<0,500,0>(The Kid LAROI)
            [23100,3000]<0,400,0>I <400,600,0>get <1000,800,0>drunk
        """.trimIndent()
        val parsedKrc = LrcParser.parse(rawLrc = null, rawTranslation = trans, rawVerbatim = krc)
        assertTrue(parsedKrc.isVerbatim)
        assertEquals(1, parsedKrc.lines.size)
        assertEquals("(The Kid LAROI)", parsedKrc.lines[0].speaker)
        assertEquals("I get drunk", parsedKrc.lines[0].text)
        assertEquals("我买醉", parsedKrc.lines[0].translation)
        assertEquals(3, parsedKrc.lines[0].words.size)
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
        assertEquals(2, yrcParsed.lines.size)
        assertEquals(0L, yrcParsed.lines[0].timestampMs)
        assertEquals("作词: Test", yrcParsed.lines[0].text)
        assertFalse(yrcParsed.lines[0].hasWords)
        assertEquals("你好世界", yrcParsed.lines[1].text)
        assertEquals("Hello World", yrcParsed.lines[1].translation)
        assertEquals(3, yrcParsed.lines[1].words.size)
        assertEquals(1500L, yrcParsed.lines[1].words[1].startMs)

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

    @Test
    fun parseYrcVariantsJsonBomOffsetRelativeAndMixedLines() {
        // 1. UTF-8 BOM + [offset] + spaces + relative word offsets + mixed plain line
        val yrcWithOffsetAndRelative = "\uFEFF" + """
            [ti:测试曲目]
            [offset:500]
            [ 2000 , 1500 ]纯音乐
            [ 4000 , 2000 ]( 0 , 400 , 0 )你( 400 , 600 , 0 )好
        """.trimIndent()
        val parsedRel = LrcParser.parse(yrcWithOffsetAndRelative)
        assertTrue(parsedRel.isVerbatim)
        assertEquals(2, parsedRel.lines.size)
        assertEquals(1500L, parsedRel.lines[0].timestampMs)
        assertEquals("纯音乐", parsedRel.lines[0].text)
        assertFalse(parsedRel.lines[0].hasWords)
        assertEquals(3500L, parsedRel.lines[1].timestampMs)
        assertEquals("你好", parsedRel.lines[1].text)
        assertEquals(3500L, parsedRel.lines[1].words[0].startMs)
        assertEquals(3900L, parsedRel.lines[1].words[1].startMs)

        // 2. JSON-wrapped NetEase YRC + translation bundle
        val jsonBundle = """
            {
              "sgc": false,
              "lrc": { "version": 1, "lyric": "[00:01.00]Fallback" },
              "tlyric": { "version": 1, "lyric": "[00:01.00]你好世界" },
              "yrc": { "version": 1, "lyric": "[1000,2000](1000,500,0)Hello (1500,500,0)World" }
            }
        """.trimIndent()
        val parsedJson = LrcParser.parse(jsonBundle)
        assertTrue(parsedJson.isVerbatim)
        assertEquals(1, parsedJson.lines.size)
        assertEquals("Hello World", parsedJson.lines[0].text)
        assertEquals("你好世界", parsedJson.lines[0].translation)
        assertEquals(2, parsedJson.lines[0].words.size)

        // 3. 2-arg prefix YRC vs QRC disambiguation
        val prefix2Arg = "[1000,2000](1000,400)星(1400,600)河"
        val parsed2Arg = LrcParser.parse(prefix2Arg)
        assertTrue(parsed2Arg.isVerbatim)
        assertEquals("星河", parsed2Arg.lines[0].text)
        assertEquals(2, parsed2Arg.lines[0].words.size)

        // 4. TTML verbatim
        val ttml = """
            <tt><body><div>
              <p begin="00:01.000" end="00:02.500"><span begin="1.0s" end="1.5s">微</span><span begin="1.5s" end="2.5s">风</span></p>
            </div></body></tt>
        """.trimIndent()
        val parsedTtml = LrcParser.parse(ttml)
        assertTrue(parsedTtml.isVerbatim)
        assertEquals("微风", parsedTtml.lines[0].text)
        assertEquals(1000L, parsedTtml.lines[0].words[0].startMs)
        assertEquals(500L, parsedTtml.lines[0].words[0].durationMs)
    }

    @Test
    fun extractBilingualTranslationsPairsWithYrc() {
        val bilingualLrc = """
            [00:10.00]Hello world
            [00:10.00]你好世界
        """.trimIndent()
        val trans = LrcParser.extractBilingualTranslations(bilingualLrc)
        assertNotNull(trans)
        val yrc = "[10000,2000](10000,500,0)Hello (10500,500,0)world"
        val parsed = LrcParser.parse(rawLrc = bilingualLrc, rawTranslation = trans, rawVerbatim = yrc)
        assertTrue(parsed.isVerbatim)
        assertEquals("Hello world", parsed.lines[0].text)
        assertEquals("你好世界", parsed.lines[0].translation)
    }

    @Test
    fun netEaseYrcAndLrcPreserveJsonCreditsWithoutSwallowingLyrics() {
        val yrc = """
            {"t":0,"c":[{"tx":"作词: "},{"tx":"James Napier"},{"tx":"/"},{"tx":"Jack Patterson"}]}
            {"t":1000,"c":[{"tx":"作曲: "},{"tx":"James Napier"},{"tx":"/"},{"tx":"Jack Patterson"}]}
            {"t":2000,"c":[{"tx":"制作人: "},{"tx":"Jack Patterson"},{"tx":"/"},{"tx":"Grace Chatto"}]}
            [16160,3930](16160,420,0)We're (16580,120,0)a (16700,900,0)thousand (17600,630,0)miles (18230,240,0)from (18470,1320,0)comfort(19790,300,0),
        """.trimIndent()
        val trans = """
            [00:00.00]作词: James Napier/Jack Patterson
            [00:16.16]我们远离安逸 千山万水
        """.trimIndent()

        val parsed = LrcParser.parse(rawLrc = null, rawTranslation = trans, rawVerbatim = yrc)
        assertTrue(parsed.isVerbatim)
        assertEquals(4, parsed.lines.size)
        assertEquals(0L, parsed.lines[0].timestampMs)
        assertEquals("作词: James Napier/Jack Patterson", parsed.lines[0].text)
        assertNull(parsed.lines[0].translation)
        assertEquals(1000L, parsed.lines[1].timestampMs)
        assertEquals("作曲: James Napier/Jack Patterson", parsed.lines[1].text)
        assertEquals(2000L, parsed.lines[2].timestampMs)
        assertEquals("制作人: Jack Patterson/Grace Chatto", parsed.lines[2].text)
        assertEquals(16160L, parsed.lines[3].timestampMs)
        assertEquals("We're a thousand miles from comfort,", parsed.lines[3].text)
        assertEquals("我们远离安逸 千山万水", parsed.lines[3].translation)
        assertNull(parsed.lines[3].speaker)
    }

    @Test
    fun pairedLrcCreditsArePreservedWhenVerbatimOmitsThemAndSpeakerLabelsDoNotSwallowCredits() {
        val lrcWithCredits = """
            [00:00.00]作词 : A
            [00:00.30]作曲 : B
            [00:00.50]OP/SP : Studio C
            [00:00.80](作词/作曲: D)
            [00:10.00]Hello world
        """.trimIndent()
        val yrcWithoutCredits = "[10000,2000](10000,1000,0)Hello (11000,1000,0)world"

        val parsed = LrcParser.parse(rawLrc = lrcWithCredits, rawVerbatim = yrcWithoutCredits)
        assertTrue(parsed.isVerbatim)
        assertEquals(5, parsed.lines.size)
        assertEquals("作词 : A", parsed.lines[0].text)
        assertEquals("作曲 : B", parsed.lines[1].text)
        assertEquals("OP/SP : Studio C", parsed.lines[2].text)
        assertEquals("(作词/作曲: D)", parsed.lines[3].text)
        assertNull(parsed.lines[4].speaker)
        assertEquals("Hello world", parsed.lines[4].text)
    }

    @Test
    fun inlineMixedScriptSingerLabelDoesNotBecomeMainLyricOverActualLine() {
        val inlineLrc = """
            [00:23.10](周杰伦)
            [00:23.10]Baby you light up my world
            [00:28.00](Jess Glynne)
            [00:28.80]We're a thousand miles
        """.trimIndent()
        val parsed = LrcParser.parse(inlineLrc)
        assertEquals(2, parsed.lines.size)

        assertEquals("(周杰伦)", parsed.lines[0].speaker)
        assertEquals("Baby you light up my world", parsed.lines[0].text)
        assertNull(parsed.lines[0].translation)

        assertEquals("(Jess Glynne)", parsed.lines[1].speaker)
        assertEquals("We're a thousand miles", parsed.lines[1].text)
        assertNull(parsed.lines[1].translation)
    }

    @Test
    fun nearTimestampRepeatedSpeakerInTranslationDoesNotOverrideRealTranslation() {
        val mainLrc = """
            [00:16.00](Jess Glynne)
            [00:16.16]We're a thousand miles
        """.trimIndent()
        val transLrc = """
            [00:00.20]作词: Test
            [00:16.00](Jess Glynne)
            [00:16.00]我们相隔千里
        """.trimIndent()
        val parsed = LrcParser.parse(mainLrc, transLrc)
        assertEquals(1, parsed.lines.size)
        assertEquals("(Jess Glynne)", parsed.lines[0].speaker)
        assertEquals("We're a thousand miles", parsed.lines[0].text)
        assertEquals("我们相隔千里", parsed.lines[0].translation)
    }

    @Test
    fun withInterludesInsertsThreeDotCountdownForIntroCreditsAndLongGaps() {
        val yrc = """
            {"t":0,"c":[{"tx":"作词: Test"}]}
            {"t":2000,"c":[{"tx":"制作人: Test"}]}
            [16160,3930](16160,420,0)We're (16580,120,0)a (16700,900,0)thousand (17600,630,0)miles (18230,240,0)from (18470,1320,0)comfort
            [21500,2000](21500,1000,0)Next (22500,1000,0)line
            [35000,2000](35000,1000,0)After (36000,1000,0)solo
        """.trimIndent()

        val display = LrcParser.parse(rawLrc = null, rawVerbatim = yrc).withInterludes()
        assertTrue(display.hasInterludes)
        assertTrue(display.hasAnimatedContent)
        // Lines: 作词(0), 制作人(2000), Interlude(4500..16160), We're...(16160..20090),
        // Next line(21500..23500), Interlude(23500..35000), After solo(35000..37000)
        assertEquals(7, display.lines.size)

        // Interlude after credits (between 4500ms and 16160ms)
        val firstInterlude = display.lines[2]
        assertTrue(firstInterlude.isInterlude)
        assertEquals(4500L, firstInterlude.timestampMs)
        assertEquals(16160L, firstInterlude.endTimestampMs)
        assertEquals(3, firstInterlude.words.size)
        assertEquals(16160L - 4200L, firstInterlude.words[0].startMs)
        assertEquals(16160L, firstInterlude.words[2].endMs)

        // Short gap (20090 -> 21500 = 1410ms) must NOT insert an interlude
        assertFalse(display.lines[3].isInterlude)
        assertFalse(display.lines[4].isInterlude)

        // Long instrumental solo (23500 -> 35000 = 11500ms) DOES insert an interlude
        val soloInterlude = display.lines[5]
        assertTrue(soloInterlude.isInterlude)
        assertEquals(23500L, soloInterlude.timestampMs)
        assertEquals(35000L, soloInterlude.endTimestampMs)
        assertEquals(3, soloInterlude.words.size)
        assertEquals(35000L - 4200L, soloInterlude.words[0].startMs)
        assertEquals(35000L, soloInterlude.words[2].endMs)

        // Active line during interlude is the interlude (previous lyric is no longer active)
        assertEquals(5, display.findActiveIndex(28000L))
        assertTrue(display.getActiveLine(28000L)?.isInterlude == true)
        assertEquals(6, display.findActiveIndex(35000L))

        // Idempotent when called twice
        assertEquals(display, display.withInterludes())
    }

    @Test
    fun withInterludesSupportsLeadingIntroAndStandardLrcGaps() {
        val standardLrc = """
            [00:12.00]First verse line
            [00:15.00]Second verse line
            [00:32.00]Third verse after interlude
        """.trimIndent()

        val display = LrcParser.parse(standardLrc).withInterludes()
        assertEquals(5, display.lines.size)
        assertTrue(display.lines[0].isInterlude)
        assertEquals(0L, display.lines[0].timestampMs)
        assertEquals(12_000L, display.lines[0].endTimestampMs)
        assertEquals("First verse line", display.lines[1].text)
        assertEquals("Second verse line", display.lines[2].text)
        assertTrue(display.lines[3].isInterlude)
        assertEquals(32_000L, display.lines[3].endTimestampMs)
        assertEquals("Third verse after interlude", display.lines[4].text)

        // Pure LRC slow ballad phrasing (10s between line timestamps) must NOT cut off singing early
        val slowBalladLrc = """
            [00:04.00]我怎会把死守的寂寞放任了
            [00:14.00]说不痛苦那是假的
        """.trimIndent()
        val slowDisplay = LrcParser.parse(slowBalladLrc).withInterludes()
        assertEquals(2, slowDisplay.lines.size)
        assertFalse(slowDisplay.hasInterludes)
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
