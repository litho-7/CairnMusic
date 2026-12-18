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
 * Ultra-lightweight album artwork loader tailored for <50MB background RAM:
 * - Hard-capped 6MB RGB_565 bitmap LruCache.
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
        val key = track?.artworkUri ?: track?.contentUri
        if (key.isNullOrBlank()) return null
        val cached = memoryCache.get("$key#$sizePx")
        return cached?.takeIf { !it.isRecycled }
    }

    fun preload(track: Track?, sizePx: Int = 640) {
        if (track == null) return
        val artworkUri = track.artworkUri
        val fallbackContentUri = track.contentUri
        val key = artworkUri ?: fallbackContentUri
        if (key.isNullOrBlank()) return

        val cacheKey = "$key#$sizePx"
        val existing = memoryCache.get(cacheKey)
        if (existing != null && !existing.isRecycled) return
        if (preloadJobs[cacheKey]?.isActive == true) return

        val job = scope.launch {
            try {
                val bitmap = decodeArtwork(artworkUri, fallbackContentUri, sizePx)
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
        onBitmapLoaded: ((Bitmap?) -> Unit)? = null
    ) {
        (imageView.getTag(R.id.tag_artwork_job) as? Job)?.cancel()

        val key = artworkUri ?: fallbackContentUri
        if (key.isNullOrBlank()) {
            imageView.setTag(R.id.tag_artwork_key, null)
            imageView.setImageResource(placeholderRes)
            onBitmapLoaded?.invoke(null)
            return
        }

        val cacheKey = "$key#$sizePx"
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
        val previewCached = listOf(128, 160, 640)
            .asSequence()
            .filter { it != sizePx }
            .mapNotNull { memoryCache.get("$key#$it") }
            .firstOrNull { !it.isRecycled }
        if (previewCached != null) {
            if ((imageView.drawable as? BitmapDrawable)?.bitmap !== previewCached) {
                imageView.setImageBitmap(previewCached)
            }
        } else if (clearOnPendingLoad) {
            imageView.setImageResource(placeholderRes)
        }

        val job = scope.launch {
            val bitmap = decodeArtwork(artworkUri, fallbackContentUri, sizePx)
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
        targetSizePx: Int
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
                }.getOrNull()?.let { return it }
            }
            decodeEmbeddedArtwork(uri, targetSizePx)?.let { return it }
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

    companion object {
        private const val MAX_CACHE_BYTES = 6 * 1024 * 1024 // 6MB cap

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
