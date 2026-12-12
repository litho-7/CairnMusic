package com.litho.cairn.plugin.metadata

import com.litho.cairn.data.model.MusicPlatform
import com.litho.cairn.plugin.MiniJson
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class NativeMetadataParserTest {

    @Test
    fun parsesWySearchLyricsChartsAndPlaylist() {
        val searchJson = """
            {
              "result": {
                "songs": [
                  {
                    "id": 186016,
                    "name": "晴天",
                    "ar": [{"name": "周杰伦"}],
                    "al": {"id": 18905, "name": "叶惠美", "picUrl": "http://p1.music.126.net/cover.jpg"},
                    "dt": 269000,
                    "h": {"br": 320000},
                    "sq": {"br": 999000}
                  }
                ]
              }
            }
        """.trimIndent()
        val tracks = WyMetadataProvider.parseSearchResponse(searchJson)
        assertEquals(1, tracks.size)
        val t = tracks[0]
        assertEquals("plugin:wy:186016", t.id)
        assertEquals(MusicPlatform.WY, t.platformCode)
        assertEquals("186016", t.sourceTrackId)
        assertEquals("晴天", t.title)
        assertEquals("周杰伦", t.artist)
        assertEquals("叶惠美", t.album)
        assertEquals("https://p1.music.126.net/cover.jpg", t.artworkUri)

        val extra = MiniJson.parseObject(t.extraJson!!)
        assertNotNull(extra)
        assertEquals("wy", extra!!.str("source"))
        assertEquals("186016", extra.str("id"))
        assertEquals("186016", extra.str("songmid"))
        assertEquals("186016", extra.str("songId"))
        assertEquals("04:29", extra.str("interval"))

        val plJson = """
            {
              "playlist": {
                "id": 3778678,
                "name": "热歌榜",
                "tracks": [{"id": 186016, "name": "晴天", "ar": [{"name": "周杰伦"}], "al": {"name": "叶惠美"}, "dt": 269000}],
                "trackIds": [{"id": 186016}, {"id": 186017}]
              }
            }
        """.trimIndent()
        assertEquals(listOf("186016", "186017"), WyMetadataProvider.extractPlaylistTrackIds(plJson))
        val detailSongs = WyMetadataProvider.parseSongDetailResponse(
            """{"songs":[{"id":186017,"name":"七里香","ar":[{"name":"周杰伦"}],"al":{"name":"七里香"},"dt":299000}]}"""
        )
        assertEquals(1, detailSongs.size)
        assertEquals("186017", detailSongs[0].sourceTrackId)

        val lyric = WyMetadataProvider.parseLyricResponse("""{"lrc":{"lyric":"[00:01.00]故事的小黄花"},"tlyric":{"lyric":""}}""")
        assertEquals("[00:01.00]故事的小黄花", lyric?.lrc)
        assertNull(lyric?.tlyric)

        val charts = WyMetadataProvider.parseToplistResponse("""{"list":[{"id":19723756,"name":"飙升榜","updateFrequency":"每天更新"}]}""")
        assertEquals(1, charts.size)
        assertEquals(MusicPlatform.WY, charts[0].platform)

        val wy = WyMetadataProvider(OkHttpClient())
        assertEquals("3778678", wy.matchPlaylistUrl("https://music.163.com/#/playlist?id=3778678"))
        assertEquals("123456", wy.matchPlaylistUrl("wy:123456"))
    }

    @Test
    fun parsesTxSearchBase64LyricsAndPlaylist() {
        val searchJson = """
            {
              "req": {
                "data": {
                  "body": {
                    "song": {
                      "list": [
                        {
                          "mid": "0039MnYb0qxYhV",
                          "id": 97773,
                          "name": "七里香",
                          "singer": [{"name": "周杰伦"}],
                          "album": {"id": 8217, "mid": "000MkMni19ClKG", "name": "七里香"},
                          "interval": 299,
                          "file": {"media_mid": "0039MnYb0qxYhV", "size_128mp3": 4000, "size_320mp3": 9000, "size_flac": 30000}
                        }
                      ]
                    }
                  }
                }
              }
            }
        """.trimIndent()
        val tracks = TxMetadataProvider.parseSearchResponse(searchJson)
        assertEquals(1, tracks.size)
        assertEquals("plugin:tx:0039MnYb0qxYhV", tracks[0].id)
        assertEquals(MusicPlatform.TX, tracks[0].platformCode)
        assertEquals(299_000L, tracks[0].durationMs)
        assertTrue(tracks[0].artworkUri!!.contains("000MkMni19ClKG"))

        val lrcB64 = Base64.getEncoder().encodeToString("[00:00.00]窗外的麻雀".toByteArray(Charsets.UTF_8))
        val transB64 = Base64.getEncoder().encodeToString("[00:00.00]Sparrow outside".toByteArray(Charsets.UTF_8))
        val lyric = TxMetadataProvider.parseLyricResponse("""MusicJsonCallback({"lyric":"$lrcB64","trans":"$transB64"})""")
        assertEquals("[00:00.00]窗外的麻雀", lyric?.lrc)
        assertEquals("[00:00.00]Sparrow outside", lyric?.tlyric)

        val tx = TxMetadataProvider(OkHttpClient())
        assertEquals("888888", tx.matchPlaylistUrl("https://y.qq.com/n/ryqq/playlist/888888"))
        assertEquals("777777", tx.matchPlaylistUrl("tx:777777"))
    }

    @Test
    fun parsesKwSearchLrcConversionAndPlaylist() {
        val searchJson = """
            {
              "abslist": [
                {
                  "MUSICRID": "MUSIC_324244",
                  "SONGNAME": "稻香 &amp; 回忆",
                  "ARTIST": "周杰伦",
                  "ALBUM": "魔杰座",
                  "ALBUMID": "1001",
                  "DURATION": "223",
                  "MINFO": "level:ff,bitrate:2000,format:flac,size:25M"
                }
              ]
            }
        """.trimIndent()
        val tracks = KwMetadataProvider.parseSearchResponse(searchJson)
        assertEquals(1, tracks.size)
        assertEquals("plugin:kw:324244", tracks[0].id)
        assertEquals(MusicPlatform.KW, tracks[0].platformCode)
        assertEquals("稻香 & 回忆", tracks[0].title)
        assertEquals(223_000L, tracks[0].durationMs)

        val lyricJson = """
            {
              "data": {
                "lrclist": [
                  {"time": "12.5", "lineLyric": "对这个世界如果你有太多的抱怨"},
                  {"time": "65.25", "lineLyric": "跌倒了就不敢继续往前走"}
                ]
              }
            }
        """.trimIndent()
        val lyric = KwMetadataProvider.parseLyricResponse(lyricJson)
        assertNotNull(lyric?.lrc)
        assertTrue(lyric!!.lrc!!.contains("[00:12.50]对这个世界如果你有太多的抱怨"))
        assertTrue(lyric.lrc!!.contains("[01:05.25]跌倒了就不敢继续往前走"))

        val kw = KwMetadataProvider(OkHttpClient())
        assertEquals("3456789", kw.matchPlaylistUrl("https://www.kuwo.cn/playlist_detail/3456789"))
        assertEquals("112233", kw.matchPlaylistUrl("kw:112233"))
    }
}
