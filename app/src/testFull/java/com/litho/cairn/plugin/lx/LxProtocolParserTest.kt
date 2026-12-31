package com.litho.cairn.plugin.lx

import com.litho.cairn.data.model.MusicPlatform
import com.litho.cairn.data.model.Track
import com.litho.cairn.data.model.TrackSourceType
import com.litho.cairn.flavor.OnlineSourceEngine
import com.litho.cairn.flavor.PluginExecutionException
import com.litho.cairn.plugin.MiniJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LxProtocolParserTest {

    @Test
    fun parsesScriptHeaderAndInitedPayload() {
        val script = """
            /*!
             * @name 测试洛雪源
             * @description 支持多平台 2.0 协议
             * @version v2.4.0
             * @author LXAuthor
             * @homepage https://example.com
             */
            const { EVENT_NAMES, on, send } = globalThis.lx;
        """.trimIndent()

        val header = LxProtocolParser.parseScriptHeader(script)
        assertEquals("测试洛雪源", header.name)
        assertEquals("支持多平台 2.0 协议", header.description)
        assertEquals("v2.4.0", header.version)
        assertEquals("LXAuthor", header.author)
        assertEquals("https://example.com", header.homepage)

        val initedJson = """
            {
              "openDevTools": false,
              "status": true,
              "sources": {
                "wy": {
                  "name": "网易云音乐",
                  "type": "music",
                  "actions": ["musicUrl", "lyric", "pic"],
                  "qualitys": ["128k", "320k", "flac", "flac24bit"]
                },
                "tx": {
                  "name": "QQ音乐",
                  "type": "music",
                  "actions": ["musicUrl"],
                  "qualitys": ["128k", "320k"]
                }
              }
            }
        """.trimIndent()
        val inited = LxProtocolParser.parseInitedPayload(initedJson)
        assertTrue(inited.status)
        assertEquals(2, inited.platforms.size)
        assertEquals("wy", inited.platforms[0].platform)
        assertEquals(listOf("musicUrl", "lyric", "pic"), inited.platforms[0].actions)
        assertEquals(listOf("128k", "320k", "flac", "flac24bit"), inited.platforms[0].qualities)

        val failed = LxProtocolParser.parseInitedPayload("""{"status":false,"message":"Key 已失效"}""")
        assertFalse(failed.status)
        assertEquals("Key 已失效", failed.message)
    }

    @Test
    fun resolvesQualityFallbackPlanAndNormalizesMusicInfo() {
        assertEquals(
            listOf("320k", "128k"),
            LxProtocolParser.resolveQualityPlan(OnlineSourceEngine.QUALITY_HIGH, listOf("128k", "320k"))
        )
        assertEquals(
            listOf("flac24bit", "flac", "320k", "128k"),
            LxProtocolParser.resolveQualityPlan(OnlineSourceEngine.QUALITY_SUPER, emptyList())
        )

        val legacyTrack = Track(
            id = "plugin:wy:186016",
            sourceType = TrackSourceType.PLUGIN,
            pluginId = "wy",
            sourceTrackId = "186016",
            title = "晴天",
            artist = "周杰伦",
            album = "叶惠美",
            durationMs = 269_000L,
            extraJson = """{"id":"wy_186016","songmid":"wy_186016","meta":{"songId":"wy_186016","strMediaMid":"m1"}}"""
        )
        val normalized = MiniJson.parseObject(LxProtocolParser.normalizeLxMusicInfoJson(legacyTrack, "wy"))
        assertNotNull(normalized)
        assertEquals("wy", normalized!!.str("source"))
        assertEquals("186016", normalized.str("id"))
        assertEquals("186016", normalized.str("songmid"))
        assertEquals("186016", normalized.str("songId"))
        assertEquals("186016", normalized.obj("meta")?.str("songId"))
        assertEquals("m1", normalized.str("strMediaMid"))
        assertEquals("晴天", normalized.str("name"))
        assertEquals("周杰伦", normalized.str("singer"))
        assertEquals("叶惠美", normalized.str("albumName"))
        assertEquals("04:29", normalized.str("interval"))

        assertEquals("wy", MusicPlatform.normalizeCode("cairn_netease_api"))
        assertEquals("wy", MusicPlatform.normalizeCode("网易云音乐"))
        assertEquals("tx", MusicPlatform.normalizeCode("qq_music"))
        assertEquals("kw", MusicPlatform.normalizeCode("kuwo_src"))
    }

    @Test
    fun parsesMusicUrlLyricPicAndRejectsUnsafeUrls() {
        val strStream = LxProtocolParser.parseMusicUrlResult(
            sourceId = "src1",
            sourceName = "测试源",
            rawJson = "\"https://cdn.example.com/song.flac\"",
            requestedQuality = "flac"
        )
        assertNotNull(strStream)
        assertEquals("https://cdn.example.com/song.flac", strStream!!.url)
        assertEquals("flac", strStream.quality)
        assertEquals("测试源", strStream.sourceName)

        val objStream = LxProtocolParser.parseMusicUrlResult(
            sourceId = "src1",
            sourceName = "测试源",
            rawJson = """{"url":"https://cdn.example.com/a.mp3","type":"320k","headers":{"Referer":"https://example.com"}}""",
            requestedQuality = "320k"
        )
        assertNotNull(objStream)
        assertEquals("https://example.com", objStream!!.headers["Referer"])

        var blocked = false
        try {
            LxProtocolParser.parseMusicUrlResult("src1", "测试源", "\"http://127.0.0.1/hack.mp3\"", "128k")
        } catch (_: PluginExecutionException) {
            blocked = true
        }
        assertTrue(blocked)

        val lyric = LxProtocolParser.parseLyricResult("""{"lyric":"[00:00.00]Hello","tlyric":"[00:00.00]你好"}""")
        assertNotNull(lyric)
        assertEquals("[00:00.00]Hello", lyric!!.lrc)
        assertEquals("[00:00.00]你好", lyric.tlyric)

        assertEquals("https://img.example.com/cover.jpg", LxProtocolParser.parsePicResult("""{"url":"http://img.example.com/cover.jpg"}"""))
        assertNull(LxProtocolParser.parsePicResult("\"http://192.168.1.1/a.jpg\""))

        val protoStream = LxProtocolParser.parseMusicUrlResult(
            sourceId = "src1",
            sourceName = "测试源",
            rawJson = """{"data":{"url":"//cdn.example.com/proto.mp3"}}""",
            requestedQuality = "320k"
        )
        assertNotNull(protoStream)
        assertEquals("https://cdn.example.com/proto.mp3", protoStream!!.url)

        val id1 = LxProtocolParser.deriveSafePluginId("音源甲", null)
        val id2 = LxProtocolParser.deriveSafePluginId("音源乙", null)
        assertNotEquals(id1, id2)

        // Chinese names sharing a generic filename or ASCII version suffix must never collide
        val cnLatest1 = LxProtocolParser.deriveSafePluginId("野花音源", "latest.js")
        val cnLatest2 = LxProtocolParser.deriveSafePluginId("星海音源", "latest.js")
        assertNotEquals(cnLatest1, cnLatest2)
        assertNotEquals("latest", cnLatest1)

        val cnVer1 = LxProtocolParser.deriveSafePluginId("野花音源 v1.0", "wf.js")
        val cnVer2 = LxProtocolParser.deriveSafePluginId("星海音源 v1.0", "xh.js")
        assertNotEquals(cnVer1, cnVer2)

        // Generic filename without @name disambiguates by sourceUrl
        val urlLatest1 = LxProtocolParser.deriveSafePluginId("", "latest.js", "https://a.example.com/1/latest.js")
        val urlLatest2 = LxProtocolParser.deriveSafePluginId("", "latest.js", "https://b.example.com/2/latest.js")
        assertNotEquals(urlLatest1, urlLatest2)

        assertEquals("密钥无效", LxProtocolParser.cleanJsErrorMessage("Error: 密钥无效\n    at fn (lx.js:10:2)"))
    }
}
