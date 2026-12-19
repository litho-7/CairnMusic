package com.litho.cairn.plugin.metadata

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CustomMetadataProviderTest {

    @Test
    fun normalizesValidHttpUrlsAndRejectsInvalidSchemes() {
        assertEquals(
            "https://meta.example.com/api",
            CustomMetadataProvider.normalizeEndpointUrl("  https://meta.example.com/api///  ")
        )
        assertNull(CustomMetadataProvider.normalizeEndpointUrl(""))
        assertNull(CustomMetadataProvider.normalizeEndpointUrl("   "))
        assertNull(CustomMetadataProvider.normalizeEndpointUrl("ftp://meta.example.com"))
        assertNull(CustomMetadataProvider.normalizeEndpointUrl("meta.example.com"))
    }

    @Test
    fun parsesTrackListFromObjectOrRootArrayAndBlocksUnsafeArtwork() {
        val json = """
            {
              "tracks": [
                {
                  "id": "track_101",
                  "platform": "demo",
                  "title": "Morning Trail",
                  "artist": "Artist A",
                  "album": "First Walk",
                  "durationMs": 215000,
                  "artworkUrl": "https://img.example.com/cover.jpg",
                  "qualities": ["128k", "320k", "flac"]
                },
                {
                  "id": "track_102",
                  "title": "Evening Rain",
                  "artist": "Artist B",
                  "duration": 180,
                  "artworkUrl": "http://127.0.0.1/private.jpg"
                }
              ]
            }
        """.trimIndent()

        val tracks = CustomMetadataProvider.parseTrackListResponse(json)
        assertEquals(2, tracks.size)
        assertEquals("plugin:demo:track_101", tracks[0].id)
        assertEquals("Morning Trail", tracks[0].title)
        assertEquals("Artist A", tracks[0].artist)
        assertEquals(215000L, tracks[0].durationMs)
        assertEquals("https://img.example.com/cover.jpg", tracks[0].artworkUri)

        assertEquals("plugin:custom:track_102", tracks[1].id)
        assertEquals(180_000L, tracks[1].durationMs)
        assertNull(tracks[1].artworkUri)
    }

    @Test
    fun parsesLyricsChartsAndPlaylists() {
        val lyric = CustomMetadataProvider.parseLyricResponse(
            """{"lrc":"[00:01.00]Sample line","tlyric":"[00:01.00]示例翻译"}"""
        )
        assertNotNull(lyric)
        assertEquals("[00:01.00]Sample line", lyric?.lrc)
        assertEquals("[00:01.00]示例翻译", lyric?.tlyric)
        assertNull(CustomMetadataProvider.parseLyricResponse("{}"))

        val charts = CustomMetadataProvider.parseChartListResponse(
            """{"charts":[{"id":"top1","title":"Demo Chart","platform":"demo","description":"Daily"}]}"""
        )
        assertEquals(1, charts.size)
        assertEquals("top1", charts[0].id)
        assertEquals("Demo Chart", charts[0].title)

        val playlist = CustomMetadataProvider.parsePlaylistResponse(
            """
            {
              "id": "pl_1",
              "name": "Morning Mix",
              "platform": "demo",
              "tracks": [{"id": "s1", "title": "Song One", "artist": "Singer A"}]
            }
            """.trimIndent(),
            fallbackId = "fallback"
        )
        assertNotNull(playlist)
        assertEquals("pl_1", playlist?.id)
        assertEquals("Morning Mix", playlist?.title)
        assertEquals("DEMO", playlist?.platformName)
        assertTrue(playlist?.tracks?.size == 1)
    }

    @Test
    fun roundTripsServiceConfigListAndDefaultsMissingName() {
        val configs = listOf(
            MetadataServiceConfig(
                id = "svc-1",
                name = "Main Catalog",
                provider = "self-hosted",
                baseUrl = "https://meta.example.com/api",
                enabled = true
            ),
            MetadataServiceConfig(
                id = "svc-2",
                name = "",
                provider = "backup",
                baseUrl = "https://backup.example.org",
                enabled = false
            )
        )
        val encoded = CustomMetadataProvider.serializeConfigs(configs)
        val decoded = CustomMetadataProvider.parseConfigs(encoded)
        assertEquals(2, decoded.size)
        assertEquals("Main Catalog", decoded[0].name)
        assertEquals("self-hosted", decoded[0].provider)
        assertEquals("https://meta.example.com/api", decoded[0].baseUrl)
        assertTrue(decoded[0].enabled)

        assertEquals("backup.example.org", decoded[1].name)
        assertEquals("backup", decoded[1].provider)
        assertEquals(false, decoded[1].enabled)
    }
}
