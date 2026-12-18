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
}
