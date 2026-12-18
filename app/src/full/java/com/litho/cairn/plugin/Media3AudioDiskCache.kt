package com.litho.cairn.plugin

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import com.litho.cairn.data.model.Track
import com.litho.cairn.diagnostics.CairnLogger
import com.litho.cairn.flavor.AudioDiskCache
import com.litho.cairn.flavor.OnlineSourceEngine
import java.io.File

/**
 * Bounded Media3 `SimpleCache` (300 MB LRU) for online audio streams (`full` flavor only).
 * Keys cached resources by stable `(trackId, quality)` rather than ephemeral signed CDN URLs,
 * enabling instant offline replay even after upstream URLs expire.
 */
@OptIn(UnstableApi::class)
class Media3AudioDiskCache(
    context: Context
) : AudioDiskCache {

    private val appContext = context.applicationContext
    private val cacheDir = File(appContext.cacheDir, CACHE_DIR_NAME)

    @Volatile
    private var cacheInstance: SimpleCache? = null

    private fun getOrCreateCache(): SimpleCache {
        cacheInstance?.let { return it }
        return synchronized(this) {
            cacheInstance ?: SimpleCache(
                cacheDir.apply { mkdirs() },
                LeastRecentlyUsedCacheEvictor(MAX_CACHE_BYTES),
                StandaloneDatabaseProvider(appContext)
            ).also { cacheInstance = it }
        }
    }

    override fun wrapOnlineDataSourceFactory(
        upstreamFactory: DataSource.Factory,
        qualityProvider: () -> String
    ): DataSource.Factory {
        val cache = runCatching { getOrCreateCache() }
            .onFailure { CairnLogger.w(TAG, "Audio disk cache init failed; falling back to direct stream", it) }
            .getOrNull() ?: return upstreamFactory

        return CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(upstreamFactory)
            .setCacheKeyFactory { dataSpec ->
                parseCacheKeyFromPluginUri(dataSpec.uri.toString(), qualityProvider())
                    ?: dataSpec.key
                    ?: dataSpec.uri.toString()
            }
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }

    override fun isFullyCached(trackId: String, quality: String): Boolean {
        if (cacheInstance == null && !cacheDir.exists()) return false
        val cache = getOrCreateCache()
        val key = buildCacheKey(trackId, quality)
        val len = ContentMetadata.getContentLength(cache.getContentMetadata(key))
        return len > 0L && cache.isCached(key, 0L, len)
    }

    override fun getCacheSizeBytes(): Long {
        if (cacheInstance == null && !cacheDir.exists()) return 0L
        return getOrCreateCache().cacheSpace
    }

    override fun remove(trackId: String, quality: String) {
        if (cacheInstance == null && !cacheDir.exists()) return
        val key = buildCacheKey(trackId, quality)
        runCatching {
            getOrCreateCache().removeResource(key)
        }.onFailure {
            CairnLogger.w(TAG, "Failed to remove audio cache resource: $key", it)
        }
    }

    override fun clear() {
        synchronized(this) {
            val active = cacheInstance
            if (active != null) {
                for (key in active.keys.toList()) {
                    runCatching { active.removeResource(key) }
                }
            } else if (cacheDir.exists()) {
                runCatching { cacheDir.deleteRecursively() }
            }
        }
    }

    companion object {
        private const val TAG = "Media3AudioDiskCache"
        private const val CACHE_DIR_NAME = "audio_stream_cache"
        const val MAX_CACHE_BYTES = 300L * 1024L * 1024L

        fun buildCacheKey(trackId: String, quality: String): String {
            val q = quality.trim().ifBlank { OnlineSourceEngine.QUALITY_STANDARD }
            return "$trackId@$q"
        }

        fun parseCacheKeyFromPluginUri(uriString: String, quality: String): String? {
            val parsed = Track.parsePluginUri(uriString) ?: return null
            val trackId = Track.pluginTrackId(parsed.first, parsed.second)
            return buildCacheKey(trackId, quality)
        }

        fun parseTrackIdFromCacheKey(cacheKey: String?): String? {
            if (cacheKey.isNullOrBlank()) return null
            val atIdx = cacheKey.lastIndexOf('@')
            val rawTrackId = if (atIdx > 0) cacheKey.substring(0, atIdx) else cacheKey
            return rawTrackId.takeIf { it.startsWith("plugin:") }
        }
    }
}
