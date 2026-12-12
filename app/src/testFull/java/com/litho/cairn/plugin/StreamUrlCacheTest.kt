package com.litho.cairn.plugin

import com.litho.cairn.data.model.ResolvedStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class StreamUrlCacheTest {

    @Test
    fun respectsTtlLruAndInvalidation() {
        var now = 1_000L
        val cache = StreamUrlCache(maxEntries = 2, defaultTtlMs = 5_000L, clockMs = { now })

        val s1 = ResolvedStream(url = "https://cdn.example.com/1.mp3")
        val s2 = ResolvedStream(url = "https://cdn.example.com/2.mp3")
        val s3 = ResolvedStream(url = "https://cdn.example.com/3.mp3")

        cache.put("plugin:p1:1", "standard", s1, pluginId = "p1")
        cache.put("plugin:p1:2", "standard", s2, pluginId = "p1")
        assertEquals(s1, cache.get("plugin:p1:1", "standard"))

        // Adding 3rd evicts LRU (s2, since s1 was just accessed)
        cache.put("plugin:p2:3", "high", s3, pluginId = "p2")
        assertNotNull(cache.get("plugin:p1:1", "standard"))
        assertNull(cache.get("plugin:p1:2", "standard"))
        assertNotNull(cache.get("plugin:p2:3", "high"))

        // TTL expiration
        now += 5_001L
        assertNull(cache.get("plugin:p1:1", "standard"))
        assertNull(cache.get("plugin:p2:3", "high"))

        // Explicit & plugin-level invalidation
        cache.put("plugin:p1:1", "standard", s1, pluginId = "p1")
        cache.put("plugin:p1:1", "high", s2, pluginId = "p1")
        cache.put("plugin:p2:3", "standard", s3, pluginId = "p2")
        cache.invalidate("plugin:p1:1", "standard")
        assertNull(cache.get("plugin:p1:1", "standard"))
        assertNotNull(cache.get("plugin:p1:1", "high"))

        cache.invalidateByPlugin("p1")
        assertNull(cache.get("plugin:p1:1", "high"))
        assertNotNull(cache.get("plugin:p2:3", "standard"))

        cache.clear()
        assertEquals(0, cache.size())
    }
}
