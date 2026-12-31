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
    fun preservesExplicitOriginalFlagsInTrackExtraJson() {
        val json = """
            [
              { "id": "1", "platform": "wy", "title": "晴天", "artist": "周杰伦", "originCoverType": 1 },
              { "id": "2", "platform": "wy", "title": "晴天", "artist": "翻唱", "originCoverType": 2 },
              { "id": "3", "platform": "tx", "title": "稻香", "artist": "周杰伦", "isOriginal": true },
              { "id": "4", "platform": "tx", "title": "稻香", "artist": "翻唱", "isCover": true }
            ]
        """.trimIndent()
        val tracks = CustomMetadataProvider.parseTrackListResponse(json)
        assertEquals(4, tracks.size)
        assertEquals(true, com.litho.cairn.ui.common.TrackTagResolver.parseExplicitOriginalFlag(tracks[0].extraJson))
        assertEquals(false, com.litho.cairn.ui.common.TrackTagResolver.parseExplicitOriginalFlag(tracks[1].extraJson))
        assertEquals(true, com.litho.cairn.ui.common.TrackTagResolver.parseExplicitOriginalFlag(tracks[2].extraJson))
        assertEquals(false, com.litho.cairn.ui.common.TrackTagResolver.parseExplicitOriginalFlag(tracks[3].extraJson))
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

    @Test
    fun parsesOneClickImportJsonFormatsAndHeaders() {
        val singleScriptCard = """
            {
              "name": "Demo Script Card",
              "provider": "demo",
              "headers": { "X-Custom-Key": "sample-value" },
              "script": "module.exports = { search() { return []; } };"
            }
        """.trimIndent()
        val singleRes = CustomMetadataProvider.parseImportJson(singleScriptCard)
        assertTrue(singleRes.isSuccess)
        val single = singleRes.getOrThrow()
        assertEquals(1, single.size)
        assertEquals("Demo Script Card", single[0].name)
        assertEquals("sample-value", single[0].headers["X-Custom-Key"])
        assertTrue(single[0].hasScript)

        val wrapped = """
            {
              "services": [
                { "name": "Allowed", "baseUrl": "https://meta.example.com" },
                { "name": "Blocked", "baseUrl": "http://127.0.0.1/api" }
              ]
            }
        """.trimIndent()
        val wrappedRes = CustomMetadataProvider.parseImportJson(wrapped).getOrThrow()
        assertEquals(1, wrappedRes.size)
        assertEquals("Allowed", wrappedRes[0].name)

        assertTrue(CustomMetadataProvider.parseImportJson("not json").isFailure)
        assertTrue(CustomMetadataProvider.parseImportJson("{}").isFailure)
        assertTrue(CustomMetadataProvider.parseHeadersJson("[]").isFailure)
        assertEquals(
            mapOf("Cookie" to "a=1"),
            CustomMetadataProvider.parseHeadersJson("""{"Cookie":"a=1"}""").getOrThrow()
        )

        val singleExport = CustomMetadataProvider.exportSingleConfigJson(single[0])
        val reimportedSingle = CustomMetadataProvider.parseImportJson(singleExport).getOrThrow()
        assertEquals(1, reimportedSingle.size)
        assertEquals(single[0].name, reimportedSingle[0].name)
        assertEquals(single[0].headers, reimportedSingle[0].headers)
        assertEquals(single[0].script, reimportedSingle[0].script)

        val allExport = CustomMetadataProvider.exportAllConfigsJson(single + wrappedRes)
        val reimportedAll = CustomMetadataProvider.parseImportJson(allExport).getOrThrow()
        assertEquals(2, reimportedAll.size)
    }
}
