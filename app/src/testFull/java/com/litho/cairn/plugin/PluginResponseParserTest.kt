package com.litho.cairn.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginResponseParserTest {

    @Test
    fun parsesDurationsSafely() {
        assertEquals(225_000L, PluginResponseParser.parseDurationMs("03:45"))
        assertEquals(3_723_000L, PluginResponseParser.parseDurationMs("01:02:03"))
        assertEquals(135_500L, PluginResponseParser.parseDurationMs("02:15.500"))
        assertEquals(180_000L, PluginResponseParser.parseDurationMs(180))
        assertEquals(180_000L, PluginResponseParser.parseDurationMs("180"))
        assertEquals(240_000L, PluginResponseParser.parseDurationMs(240_000))
        assertEquals(0L, PluginResponseParser.parseDurationMs("invalid"))
    }

    @Test
    fun derivesUniquePluginIdsAndCleansJsErrors() {
        assertEquals("cairn_src", PluginResponseParser.deriveSafePluginId("cairn_src", null))
        val cn1 = PluginResponseParser.deriveSafePluginId("音源甲", null)
        val cn2 = PluginResponseParser.deriveSafePluginId("音源乙", null)
        assertTrue(cn1.startsWith("plugin_"))
        assertTrue(cn2.startsWith("plugin_"))
        assertNotEquals(cn1, cn2)

        val cleaned = PluginResponseParser.cleanJsErrorMessage("Error: Cookie 已过期\n    at search (plugin.js:12:5)")
        assertEquals("Cookie 已过期", cleaned)
    }

    @Test
    fun parsesLxHeadersAndInfersSourceCandidates() {
        val lxScript = """
            /**
             * @name 测试洛雪源
             * @description 支持多平台换链
             * @version v2.1.0
             * @author LXUser
             */
            const { EVENT_NAMES, on, send } = globalThis.lx;
        """.trimIndent()

        val header = PluginResponseParser.parseLxScriptHeader(lxScript)
        assertEquals("测试洛雪源", header.name)
        assertEquals("支持多平台换链", header.description)
        assertEquals("v2.1.0", header.version)
        assertEquals("LXUser", header.author)

        val supported = listOf("kw", "wy", "tx", "kg")
        assertEquals(
            listOf("wy"),
            PluginResponseParser.inferLxSourceCandidates("cairn_netease_api", """{"id":"123"}""", supported)
        )
        assertEquals(
            listOf("tx"),
            PluginResponseParser.inferLxSourceCandidates("community_src", """{"songmid":"001abc"}""", supported)
        )
        assertEquals(
            listOf("wy", "tx", "kw", "kg"),
            PluginResponseParser.inferLxSourceCandidates("generic_src", """{}""", supported)
        )
    }
}
