package com.litho.cairn.ui.player

import android.content.Context
import com.litho.cairn.data.model.Track
import com.litho.cairn.flavor.OnlineSourceEngine
import kotlinx.coroutines.CoroutineScope
import java.util.Locale

/**
 * Entry point and shared quality label formatter for track details.
 * Opens the dedicated sectioned [TrackInfoActivity].
 */
object TrackInfoDialog {

    @Suppress("UNUSED_PARAMETER")
    fun show(
        context: Context,
        scope: CoroutineScope,
        track: Track,
        preferredQuality: String
    ) {
        TrackInfoActivity.start(context, track, preferredQuality)
    }

    fun normalizeQualityCode(quality: String?): String = when (quality?.trim()?.lowercase(Locale.ROOT)) {
        OnlineSourceEngine.QUALITY_LOW, "128k", "128" -> OnlineSourceEngine.QUALITY_LOW
        OnlineSourceEngine.QUALITY_STANDARD, "192k", "192" -> OnlineSourceEngine.QUALITY_STANDARD
        OnlineSourceEngine.QUALITY_HIGH, "320k", "320", "hq" -> OnlineSourceEngine.QUALITY_HIGH
        OnlineSourceEngine.QUALITY_SUPER, "flac", "flac24bit", "lossless", "hires", "hi-res", "sq", "master" ->
            OnlineSourceEngine.QUALITY_SUPER
        else -> quality?.trim().orEmpty()
    }

    fun qualityDisplayName(quality: String): String = when (normalizeQualityCode(quality)) {
        OnlineSourceEngine.QUALITY_LOW -> "流畅音质"
        OnlineSourceEngine.QUALITY_STANDARD -> "标准音质"
        OnlineSourceEngine.QUALITY_HIGH -> "高品音质"
        OnlineSourceEngine.QUALITY_SUPER -> "无损音质"
        else -> quality
    }
}
