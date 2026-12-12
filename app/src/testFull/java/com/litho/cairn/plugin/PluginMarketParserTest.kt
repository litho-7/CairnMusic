package com.litho.cairn.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PluginMarketParserTest {

    @Test
    fun resolvesRemoteAndRelativeUrlsSafely() {
        val base = "https://example.com/repo/plugins.json"
        assertEquals(
            "https://example.com/repo/dist/netease.js",
            PluginMarketParser.resolveScriptUrl(base, "./dist/netease.js")
        )
        assertEquals(
            "https://cdn.example.org/plugins/demo.js",
            PluginMarketParser.resolveScriptUrl(base, "https://cdn.example.org/plugins/demo.js")
        )
        assertNull(PluginMarketParser.resolveScriptUrl(base, "http://127.0.0.1/evil.js"))
        assertNull(PluginMarketParser.resolveScriptUrl(base, "file:///etc/passwd"))
    }

    @Test
    fun formatsAndNormalizesVersions() {
        assertEquals("v1.2.0", PluginMarketParser.formatVersionLabel("1.2.0"))
        assertEquals("v1.2.0", PluginMarketParser.formatVersionLabel("v1.2.0"))
        assertEquals("V2.0.1", PluginMarketParser.formatVersionLabel("V2.0.1"))
        assertEquals("1.2.0", PluginMarketParser.normalizeVersionForCompare("v1.2.0"))
        assertEquals("1.2.0", PluginMarketParser.normalizeVersionForCompare("1.2.0"))
    }
}
