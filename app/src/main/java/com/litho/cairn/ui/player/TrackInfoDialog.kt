package com.litho.cairn.ui.player

import android.content.Context
import com.litho.cairn.data.model.Track
import com.litho.cairn.flavor.OnlineSourceEngine
import kotlinx.coroutines.CoroutineScope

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

    fun qualityDisplayName(quality: String): String = when (quality) {
        OnlineSourceEngine.QUALITY_LOW -> "流畅音质"
        OnlineSourceEngine.QUALITY_STANDARD -> "标准音质"
        OnlineSourceEngine.QUALITY_HIGH -> "高品音质"
        OnlineSourceEngine.QUALITY_SUPER -> "无损音质"
        else -> quality
    }
}
