package com.litho.cairn.data.repository

import com.litho.cairn.data.model.Track
import com.litho.cairn.data.model.TrackSourceType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalTrackSearchTest {

    private fun track(
        id: String,
        title: String,
        artist: String = "Unknown",
        album: String = "Album",
        filePath: String? = null,
        folderPath: String? = null
    ) = Track(
        id = id,
        sourceType = TrackSourceType.LOCAL,
        sourceTrackId = id,
        title = title,
        artist = artist,
        album = album,
        filePath = filePath,
        folderPath = folderPath
    )

    @Test
    fun `blank query returns original list`() {
        val tracks = listOf(
            track("1", "Alpha"),
            track("2", "Beta")
        )
        assertEquals(tracks, LocalTrackSearch.search(tracks, "   "))
    }

    @Test
    fun `multi-token search matches across title and artist`() {
        val t1 = track("1", "晴天", artist = "周杰伦", album = "叶惠美")
        val t2 = track("2", "七里香", artist = "周杰伦", album = "七里香")
        val t3 = track("3", "晴天", artist = "其他歌手", album = "翻唱")

        val results = LocalTrackSearch.search(listOf(t2, t3, t1), "周杰伦 晴天")
        assertEquals(listOf(t1), results)
    }

    @Test
    fun `matches file name and folder name when tags miss keyword`() {
        val t1 = track(
            "1",
            title = "Track 01",
            artist = "Unknown",
            album = "Unknown",
            filePath = "/storage/emulated/0/Music/LiveSession/neon_lights_live.flac",
            folderPath = "/storage/emulated/0/Music/LiveSession"
        )
        val t2 = track("2", title = "Other Song", artist = "Someone")

        assertEquals(listOf(t1), LocalTrackSearch.search(listOf(t1, t2), "livesession flac"))
        assertEquals(listOf(t1), LocalTrackSearch.search(listOf(t1, t2), "neon_lights"))
    }

    @Test
    fun `ranks exact and prefix title matches ahead of artist and album matches`() {
        val albumMatch = track("1", "Interlude", artist = "Artist A", album = "Star")
        val artistMatch = track("2", "Moon", artist = "Starlight Band", album = "Night")
        val titleContains = track("3", "Shooting Star", artist = "Artist B", album = "Sky")
        val titlePrefix = track("4", "Starfall", artist = "Artist C", album = "Sky")
        val titleExact = track("5", "Star", artist = "Artist D", album = "Sky")

        val results = LocalTrackSearch.search(
            listOf(albumMatch, artistMatch, titleContains, titlePrefix, titleExact),
            "star"
        )
        assertEquals(listOf("5", "4", "3", "2", "1"), results.map { it.id })
    }

    @Test
    fun `returns empty when not all tokens match`() {
        val tracks = listOf(track("1", "晴天", artist = "周杰伦"))
        assertTrue(LocalTrackSearch.search(tracks, "晴天 林俊杰").isEmpty())
    }

    @Test
    fun `supports full pinyin spaced pinyin and initials across fields`() {
        val matcher = testPinyinMatcher()
        val sunny = track("1", "晴天", artist = "周杰伦", album = "叶惠美")
        val qilixiang = track("2", "七里香", artist = "周杰伦", album = "七里香")
        val green = track("3", "绿色", artist = "陈雪凝", album = "绿色")
        val tracks = listOf(sunny, qilixiang, green)

        assertEquals(listOf(sunny), LocalTrackSearch.search(tracks, "qingtian", matcher))
        assertEquals(listOf(sunny), LocalTrackSearch.search(tracks, "qing tian", matcher))
        assertEquals(listOf(sunny), LocalTrackSearch.search(tracks, "qt", matcher))
        assertEquals(listOf(sunny), LocalTrackSearch.search(tracks, "zjl qt", matcher))
        assertEquals(listOf(sunny), LocalTrackSearch.search(tracks, "zhoujielun 晴天", matcher))
        assertEquals(listOf(qilixiang), LocalTrackSearch.search(tracks, "qlx", matcher))
        assertEquals(listOf(green), LocalTrackSearch.search(tracks, "lvse", matcher))
        assertEquals(listOf(green), LocalTrackSearch.search(tracks, "luse", matcher))
        assertEquals(listOf(green), LocalTrackSearch.search(tracks, "cxn ls", matcher))
    }

    @Test
    fun `ranks direct text matches ahead of pinyin matches and exact pinyin ahead of prefix or contains`() {
        val matcher = testPinyinMatcher()
        val direct = track("1", "qingtian", artist = "Other")
        val exactPinyin = track("2", "晴天", artist = "周杰伦")
        val prefixPinyin = track("3", "晴天雨夜", artist = "Someone")
        val containsPinyin = track("4", "今天晴天", artist = "Someone")
        val artistPinyin = track("5", "Other", artist = "晴天乐队")

        val results = LocalTrackSearch.search(
            listOf(artistPinyin, containsPinyin, prefixPinyin, exactPinyin, direct),
            "qingtian",
            matcher
        )
        assertEquals(listOf("1", "2", "3", "4", "5"), results.map { it.id })
    }

    @Test
    fun `matches pinyin in file name and folder name when tags are missing`() {
        val matcher = testPinyinMatcher()
        val t1 = track(
            "1",
            title = "Track 01",
            artist = "Unknown",
            album = "Unknown",
            filePath = "/storage/emulated/0/Music/周杰伦/晴天_Live.flac",
            folderPath = "/storage/emulated/0/Music/周杰伦"
        )
        val t2 = track("2", title = "Other")

        assertEquals(listOf(t1), LocalTrackSearch.search(listOf(t1, t2), "zjl qt", matcher))
    }

    @Test
    fun `umlaut substitution does not alter english words containing v`() {
        val matcher = testPinyinMatcher()
        val field = matcher.fieldFor("绿色 live")!!
        assertEquals("lvselive", field.full)
        assertEquals("luselive", field.fullU)
        assertEquals("lsl", field.initials)
    }

    @Test
    fun `normalizeLatinWithUmlautV handles precomposed and decomposed umlaut tones`() {
        assertEquals("lv se", PinyinMatcher.normalizeLatinWithUmlautV("lǜ sè"))
        assertEquals("lv se", PinyinMatcher.normalizeLatinWithUmlautV("lu\u0308\u0300 se\u0300"))
        assertEquals("nv hai", PinyinMatcher.normalizeLatinWithUmlautV("nǚ hái"))
        assertEquals("yin yue", PinyinMatcher.normalizeLatinWithUmlautV("yīn yuè"))
    }

    private fun testPinyinMatcher(): PinyinMatcher {
        val map = mapOf(
            "晴天" to "qíng tiān",
            "晴天雨夜" to "qíng tiān yǔ yè",
            "今天晴天" to "jīn tiān qíng tiān",
            "晴天乐队" to "qíng tiān yuè duì",
            "周杰伦" to "zhōu jié lún",
            "叶惠美" to "yè huì měi",
            "七里香" to "qī lǐ xiāng",
            "绿色" to "lǜ sè",
            "陈雪凝" to "chén xuě níng"
        )
        return PinyinMatcher { han -> map[han].orEmpty() }
    }
}
