package com.litho.cairn.plugin

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.litho.cairn.artwork.ArtworkLoader
import com.litho.cairn.flavor.RemoteArtworkFetcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest

/**
 * Memory-conscious remote artwork fetcher for `full` flavor.
 * Uses a bounded disk cache and RGB_565 downsampling.
 */
class OkHttpRemoteArtworkFetcher(
    context: Context,
    private val httpClient: OkHttpClient
) : RemoteArtworkFetcher {

    private val cacheDir = File(context.cacheDir, "cairn_remote_art").apply { mkdirs() }

    override suspend fun fetch(url: String, targetSizePx: Int): Bitmap? = withContext(Dispatchers.IO) {
        if (NetworkUrlValidator.validateUrl(url) !is NetworkUrlValidator.ValidationResult.Allowed) {
            return@withContext null
        }
        val cacheFile = File(cacheDir, sha256Short(url))
        if (cacheFile.isFile && cacheFile.length() > 0L) {
            return@withContext decodeDownsampledFile(cacheFile, targetSizePx)
        }
        val request = Request.Builder().url(url).get().build()
        val bytes = runCatching {
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val body = response.body ?: return@use null
                val source = body.source()
                if (source.request(MAX_IMAGE_BYTES + 1L)) return@use null
                val buffer = source.buffer
                if (buffer.size !in 1L..MAX_IMAGE_BYTES.toLong()) return@use null
                val data = buffer.readByteArray()
                runCatching { cacheFile.writeBytes(data) }
                data
            }
        }.getOrNull() ?: return@withContext null

        decodeDownsampled(bytes, targetSizePx)
    }

    private fun decodeDownsampledFile(file: File, targetSizePx: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val opts = BitmapFactory.Options().apply {
            inSampleSize = ArtworkLoader.calculateInSampleSize(bounds.outWidth, bounds.outHeight, targetSizePx)
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeFile(file.path, opts)
    }

    private fun decodeDownsampled(bytes: ByteArray, targetSizePx: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val opts = BitmapFactory.Options().apply {
            inSampleSize = ArtworkLoader.calculateInSampleSize(bounds.outWidth, bounds.outHeight, targetSizePx)
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    private fun sha256Short(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
        return buildString(24) {
            for (i in 0 until minOf(12, digest.size)) {
                val b = digest[i].toInt() and 0xFF
                append(HEX_DIGITS[b ushr 4])
                append(HEX_DIGITS[b and 0x0F])
            }
        }
    }

    companion object {
        private const val MAX_IMAGE_BYTES = 4 * 1024 * 1024 // 4MB cap
        private const val HEX_DIGITS = "0123456789abcdef"
    }
}
