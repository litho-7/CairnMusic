package com.litho.cairn.plugin

import com.litho.cairn.data.model.ResolvedStream

/**
 * Bounded thread-safe in-memory TTL + LRU cache for resolved plugin audio stream URLs.
 * Avoids re-launching QuickJS on seek/replay while automatically expiring stale links.
 */
class StreamUrlCache(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val defaultTtlMs: Long = DEFAULT_TTL_MS,
    private val clockMs: () -> Long = System::currentTimeMillis
) {
    private data class CacheKey(val trackId: String, val quality: String)

    private data class CacheEntry(
        val pluginId: String?,
        val stream: ResolvedStream,
        val expiresAtMs: Long
    )

    private val entries = object : LinkedHashMap<CacheKey, CacheEntry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, CacheEntry>?): Boolean {
            return size > maxEntries
        }
    }

    @Synchronized
    fun get(trackId: String, quality: String): ResolvedStream? {
        val key = CacheKey(trackId, quality)
        val entry = entries[key] ?: return null
        if (clockMs() >= entry.expiresAtMs) {
            entries.remove(key)
            return null
        }
        return entry.stream
    }

    @Synchronized
    fun put(
        trackId: String,
        quality: String,
        stream: ResolvedStream,
        pluginId: String? = null,
        ttlMs: Long = defaultTtlMs
    ) {
        if (ttlMs <= 0L) return
        val key = CacheKey(trackId, quality)
        entries[key] = CacheEntry(
            pluginId = pluginId,
            stream = stream,
            expiresAtMs = clockMs() + ttlMs
        )
    }

    @Synchronized
    fun invalidate(trackId: String, quality: String? = null) {
        if (quality != null) {
            entries.remove(CacheKey(trackId, quality))
        } else {
            val iter = entries.keys.iterator()
            while (iter.hasNext()) {
                if (iter.next().trackId == trackId) {
                    iter.remove()
                }
            }
        }
    }

    @Synchronized
    fun invalidateByPlugin(pluginId: String) {
        val prefix = "plugin:$pluginId:"
        val iter = entries.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (entry.value.pluginId == pluginId || entry.key.trackId.startsWith(prefix)) {
                iter.remove()
            }
        }
    }

    @Synchronized
    fun clear() {
        entries.clear()
    }

    @Synchronized
    fun size(): Int = entries.size

    companion object {
        const val DEFAULT_MAX_ENTRIES = 64
        const val DEFAULT_TTL_MS = 8 * 60 * 1000L
    }
}
