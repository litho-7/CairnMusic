package com.litho.cairn.artwork

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.LruCache
import android.util.Size
import android.widget.ImageView
import androidx.core.net.toUri
import com.litho.cairn.R
import com.litho.cairn.data.local.pairedOnlineMarker
import com.litho.cairn.data.model.Track
import com.litho.cairn.flavor.RemoteArtworkFetcher
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Lightweight album artwork loader:
 * - Hard-capped 4MB RGB_565 bitmap LruCache.
 * - Immediately evicts in-memory cache when UI hides via [clearMemoryCache].
 * - Zero reflection, zero network code in `store` flavor.
 */
class ArtworkLoader(
    private val context: Context,
    private val remoteFetcher: RemoteArtworkFetcher?
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val memoryCache = object : LruCache<String, Bitmap>(MAX_CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }

    private val preloadJobs = ConcurrentHashMap<String, Job>()

    fun getCachedBitmap(track: Track?, sizePx: Int = 160): Bitmap? {
        val fallbackRemoteUri = track?.pairedOnlineMarker()?.artworkUri?.takeIf { it.isNotBlank() }
        val cacheKey = buildCacheKey(track?.artworkUri, track?.contentUri, fallbackRemoteUri, sizePx) ?: return null
        val cached = memoryCache.get(cacheKey)
        return cached?.takeIf { !it.isRecycled }
    }

    fun preload(track: Track?, sizePx: Int = 640) {
        if (track == null) return
        val artworkUri = track.artworkUri
        val fallbackContentUri = track.contentUri
        val fallbackRemoteUri = track.pairedOnlineMarker()?.artworkUri?.takeIf { it.isNotBlank() }
        val cacheKey = buildCacheKey(artworkUri, fallbackContentUri, fallbackRemoteUri, sizePx) ?: return

        val existing = memoryCache.get(cacheKey)
        if (existing != null && !existing.isRecycled) return
        if (preloadJobs[cacheKey]?.isActive == true) return

        val job = scope.launch {
            try {
                val bitmap = decodeArtwork(artworkUri, fallbackContentUri, sizePx, fallbackRemoteUri)
                if (bitmap != null && !bitmap.isRecycled) {
                    memoryCache.put(cacheKey, bitmap)
                }
            } finally {
                preloadJobs.remove(cacheKey)
            }
        }
        preloadJobs[cacheKey] = job
    }

    fun cancelLoad(imageView: ImageView) {
        (imageView.getTag(R.id.tag_artwork_job) as? Job)?.cancel()
        imageView.setTag(R.id.tag_artwork_job, null)
        imageView.setTag(R.id.tag_artwork_key, null)
    }

    fun loadInto(
        imageView: ImageView,
        track: Track?,
        sizePx: Int = 160,
        placeholderRes: Int = R.drawable.ic_album_placeholder,
        clearOnPendingLoad: Boolean = true,
        onBitmapLoaded: ((Bitmap?) -> Unit)? = null
    ) {
        loadInto(
            imageView = imageView,
            artworkUri = track?.artworkUri,
            fallbackContentUri = track?.contentUri,
            fallbackRemoteUri = track?.pairedOnlineMarker()?.artworkUri?.takeIf { it.isNotBlank() },
            sizePx = sizePx,
            placeholderRes = placeholderRes,
            clearOnPendingLoad = clearOnPendingLoad,
            onBitmapLoaded = onBitmapLoaded
        )
    }

    fun loadInto(
        imageView: ImageView,
        artworkUri: String?,
        fallbackContentUri: String? = null,
        sizePx: Int = 160,
        placeholderRes: Int = R.drawable.ic_album_placeholder,
        clearOnPendingLoad: Boolean = true,
        onBitmapLoaded: ((Bitmap?) -> Unit)? = null,
        fallbackRemoteUri: String? = null
    ) {
        (imageView.getTag(R.id.tag_artwork_job) as? Job)?.cancel()

        val cacheKey = buildCacheKey(artworkUri, fallbackContentUri, fallbackRemoteUri, sizePx)
        if (cacheKey == null) {
            imageView.setTag(R.id.tag_artwork_key, null)
            imageView.setImageResource(placeholderRes)
            onBitmapLoaded?.invoke(null)
            return
        }

        val cached = memoryCache.get(cacheKey)
        if (cached != null && !cached.isRecycled) {
            imageView.setTag(R.id.tag_artwork_key, cacheKey)
            if ((imageView.drawable as? BitmapDrawable)?.bitmap !== cached) {
                imageView.setImageBitmap(cached)
            }
            onBitmapLoaded?.invoke(cached)
            return
        }

        imageView.setTag(R.id.tag_artwork_key, cacheKey)
        var previewCached: Bitmap? = null
        for (candidateSize in PREVIEW_SIZES) {
            if (candidateSize == sizePx) continue
            val candidateKey = buildCacheKey(artworkUri, fallbackContentUri, fallbackRemoteUri, candidateSize) ?: continue
            val candidate = memoryCache.get(candidateKey)
            if (candidate != null && !candidate.isRecycled) {
                previewCached = candidate
                break
            }
        }
        if (previewCached != null) {
            if ((imageView.drawable as? BitmapDrawable)?.bitmap !== previewCached) {
                imageView.setImageBitmap(previewCached)
            }
        } else if (clearOnPendingLoad) {
            imageView.setImageResource(placeholderRes)
        }

        val job = scope.launch {
            val bitmap = decodeArtwork(artworkUri, fallbackContentUri, sizePx, fallbackRemoteUri)
            if (bitmap != null) {
                memoryCache.put(cacheKey, bitmap)
            }
            withContext(Dispatchers.Main.immediate) {
                if (imageView.getTag(R.id.tag_artwork_key) == cacheKey) {
                    if (bitmap != null && !bitmap.isRecycled) {
                        if ((imageView.drawable as? BitmapDrawable)?.bitmap !== bitmap) {
                            imageView.setImageBitmap(bitmap)
                        }
                        onBitmapLoaded?.invoke(bitmap)
                    } else if (previewCached != null && !previewCached.isRecycled) {
                        onBitmapLoaded?.invoke(previewCached)
                    } else {
                        imageView.setImageResource(placeholderRes)
                        onBitmapLoaded?.invoke(null)
                    }
                }
            }
        }
        imageView.setTag(R.id.tag_artwork_job, job)
    }

    fun clearMemoryCache() {
        preloadJobs.values.forEach { it.cancel() }
        preloadJobs.clear()
        memoryCache.evictAll()
    }

    private suspend fun decodeArtwork(
        artworkUri: String?,
        fallbackContentUri: String?,
        targetSizePx: Int,
        fallbackRemoteUri: String? = null
    ): Bitmap? {
        if (!artworkUri.isNullOrBlank()) {
            if (artworkUri.startsWith("http://") || artworkUri.startsWith("https://")) {
                return runCatching { remoteFetcher?.fetch(artworkUri, targetSizePx) }.getOrNull()
            }
            decodeLocalUri(artworkUri.toUri(), targetSizePx)?.let { return it }
        }
        if (!fallbackContentUri.isNullOrBlank()) {
            val uri = fallbackContentUri.toUri()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                runCatching {
                    context.contentResolver.loadThumbnail(uri, Size(targetSizePx, targetSizePx), null)
                }.getOrNull()?.let { thumb ->
                    return convertToRgb565IfOpaque(thumb)
                }
            }
            decodeEmbeddedArtwork(uri, targetSizePx)?.let { return it }
        }
        if (!fallbackRemoteUri.isNullOrBlank() &&
            (fallbackRemoteUri.startsWith("http://") || fallbackRemoteUri.startsWith("https://"))
        ) {
            return runCatching { remoteFetcher?.fetch(fallbackRemoteUri, targetSizePx) }.getOrNull()
        }
        return null
    }

    private fun decodeLocalUri(uri: Uri, targetSizePx: Int): Bitmap? {
        val resolver = context.contentResolver
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            val opts = BitmapFactory.Options().apply {
                inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, targetSizePx)
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        }.getOrNull()
    }

    private fun decodeEmbeddedArtwork(uri: Uri, targetSizePx: Int): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val bytes = retriever.embeddedPicture ?: return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val opts = BitmapFactory.Options().apply {
                inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, targetSizePx)
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun convertToRgb565IfOpaque(bitmap: Bitmap): Bitmap {
        if (bitmap.isRecycled || bitmap.config != Bitmap.Config.ARGB_8888 || bitmap.hasAlpha()) {
            return bitmap
        }
        val compact = bitmap.copy(Bitmap.Config.RGB_565, false) ?: return bitmap
        bitmap.recycle()
        return compact
    }

    private fun buildCacheKey(
        artworkUri: String?,
        fallbackContentUri: String?,
        fallbackRemoteUri: String?,
        sizePx: Int
    ): String? {
        val primary = artworkUri?.takeIf { it.isNotBlank() }
            ?: fallbackContentUri?.takeIf { it.isNotBlank() }
            ?: fallbackRemoteUri?.takeIf { it.isNotBlank() }
            ?: return null
        return if (!fallbackRemoteUri.isNullOrBlank() && fallbackRemoteUri != primary) {
            "$primary|$fallbackRemoteUri#$sizePx"
        } else {
            "$primary#$sizePx"
        }
    }

    companion object {
        private const val MAX_CACHE_BYTES = 4 * 1024 * 1024 // 4MB cap
        private val PREVIEW_SIZES = intArrayOf(128, 160, 640)

        fun calculateInSampleSize(width: Int, height: Int, reqSize: Int): Int {
            var sampleSize = 1
            if (width > reqSize || height > reqSize) {
                val halfW = width / 2
                val halfH = height / 2
                while ((halfW / sampleSize) >= reqSize && (halfH / sampleSize) >= reqSize) {
                    sampleSize *= 2
                }
            }
            return sampleSize.coerceAtLeast(1)
        }
    }
}
