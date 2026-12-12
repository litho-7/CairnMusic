package com.litho.cairn.plugin

import com.litho.cairn.data.model.Track
import com.litho.cairn.flavor.OnlineSourceEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class Media3AudioDiskCacheTest {

    @Test
    fun buildsStableCacheKeysByTrackAndQuality() {
        assertEquals(
            "plugin:wy:186016@320k",
            Media3AudioDiskCache.buildCacheKey("plugin:wy:186016", "320k")
        )
        assertEquals(
            "plugin:wy:186016@${OnlineSourceEngine.QUALITY_STANDARD}",
            Media3AudioDiskCache.buildCacheKey("plugin:wy:186016", "  ")
        )
    }

    @Test
    fun parsesPluginUriToStableCacheKeyAndIgnoresNonPluginSchemes() {
        val pluginUri = Track.buildPluginUri("wy", "186016")
        assertEquals(
            "plugin:wy:186016@high",
            Media3AudioDiskCache.parseCacheKeyFromPluginUri(pluginUri, OnlineSourceEngine.QUALITY_HIGH)
        )

        val encodedUri = Track.buildPluginUri("tx", "0039MnYb/0qx")
        assertEquals(
            "plugin:tx:0039MnYb/0qx@standard",
            Media3AudioDiskCache.parseCacheKeyFromPluginUri(encodedUri, OnlineSourceEngine.QUALITY_STANDARD)
        )

        assertNull(Media3AudioDiskCache.parseCacheKeyFromPluginUri("content://media/external/audio/media/42", "high"))
        assertNull(Media3AudioDiskCache.parseCacheKeyFromPluginUri("file:///sdcard/Music/song.flac", "high"))
        assertNull(Media3AudioDiskCache.parseCacheKeyFromPluginUri("https://cdn.example.com/song.mp3?token=abc", "high"))
    }

    @Test
    fun parsesTrackIdFromCacheKeyAndPluginTrackId() {
        assertEquals(
            "plugin:wy:186016",
            Media3AudioDiskCache.parseTrackIdFromCacheKey("plugin:wy:186016@high")
        )
        assertEquals(
            "plugin:tx:0039MnYb:0qx",
            Media3AudioDiskCache.parseTrackIdFromCacheKey("plugin:tx:0039MnYb:0qx@super")
        )
        assertNull(Media3AudioDiskCache.parseTrackIdFromCacheKey("https://cdn.example.com/song.mp3"))
        assertNull(Media3AudioDiskCache.parseTrackIdFromCacheKey("  "))
        assertNull(Media3AudioDiskCache.parseTrackIdFromCacheKey(null))

        assertEquals("wy" to "186016", Track.parsePluginTrackId("plugin:wy:186016"))
        assertEquals("tx" to "0039MnYb:0qx", Track.parsePluginTrackId("plugin:tx:0039MnYb:0qx"))
        assertNull(Track.parsePluginTrackId("local:12"))
        assertNull(Track.parsePluginTrackId("plugin:wy:"))
        assertNull(Track.parsePluginTrackId("plugin::186016"))
    }
}
