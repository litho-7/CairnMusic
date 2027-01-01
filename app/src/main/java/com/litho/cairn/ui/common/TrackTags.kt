package com.litho.cairn.ui.common

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import com.litho.cairn.R
import com.litho.cairn.data.local.CairnOnlineMarker
import com.litho.cairn.data.local.isPairedOnlineLocal
import com.litho.cairn.data.local.resolvedOnlinePlatformCode
import com.litho.cairn.data.model.MusicPlatform
import com.litho.cairn.data.model.Track
import com.litho.cairn.theme.CairnTheme

enum class TrackTagKind {
    DOWNLOADED,
    SOURCE,
    ORIGINAL,
    RESOLVING
}

data class TrackTag(
    val kind: TrackTagKind,
    val label: String
)

data class SearchTrackDisplayTags(
    val isDownloaded: Boolean,
    val sourceLabel: String?,
    val isOriginal: Boolean,
    val isResolving: Boolean = false
) {
    fun toOrderedTags(): List<TrackTag> = buildList(4) {
        if (isResolving) {
            add(TrackTag(TrackTagKind.RESOLVING, "解析中…"))
            return@buildList
        }
        if (isDownloaded) {
            add(TrackTag(TrackTagKind.DOWNLOADED, "已下载"))
        }
        if (!sourceLabel.isNullOrBlank()) {
            add(TrackTag(TrackTagKind.SOURCE, sourceLabel))
        }
        if (isOriginal) {
            add(TrackTag(TrackTagKind.ORIGINAL, "原唱"))
        }
    }
}

/**
 * Unified tag resolution logic for track list surfaces (search results, playlists, charts).
 * Original-version (`原唱`) badges are strictly driven by explicit metadata service flags
 * (`isOriginal` / `original` / `originCoverType` / `isCover`) rather than hardcoded heuristics.
 */
object TrackTagResolver {

    fun parseExplicitOriginalFlag(extraJson: String?): Boolean? =
        CairnOnlineMarker.parseOriginalFlagFromExtraJson(extraJson)

    fun resolveBatchTags(
        tracks: List<Track>,
        downloadedTrackIds: Set<String>,
        onlineEnabled: Boolean,
        explicitOriginalOverrides: Map<String, Boolean> = emptyMap()
    ): Map<String, SearchTrackDisplayTags> {
        if (tracks.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, SearchTrackDisplayTags>(tracks.size * 2)

        for (track in tracks) {
            val isPairedLocal = track.isPairedOnlineLocal()
            val isOnlineIdentity = onlineEnabled && (track.isOnline || isPairedLocal)
            val isDownloaded = track.id in downloadedTrackIds || (onlineEnabled && isPairedLocal)

            val platformCode = if (isOnlineIdentity) track.resolvedOnlinePlatformCode() else null
            val sourceLabel = if (isOnlineIdentity) {
                MusicPlatform.displayName(platformCode)
            } else {
                "本地"
            }

            val explicitOriginal = explicitOriginalOverrides[track.id] ?: parseExplicitOriginalFlag(track.extraJson)
            val isOriginal = isOnlineIdentity && explicitOriginal == true

            result[track.id] = SearchTrackDisplayTags(
                isDownloaded = isDownloaded,
                sourceLabel = sourceLabel,
                isOriginal = isOriginal
            )
        }
        return result
    }

    fun formatArtistSubtitle(track: Track): String {
        val artist = track.artist.trim().ifBlank { "未知艺术家" }
        val album = track.album.trim()
        return if (album.isNotEmpty() && album != "未知专辑") {
            "$artist - $album"
        } else {
            artist
        }
    }
}

/**
 * Shared MD2 visual renderer for inline track metadata pills.
 * Uses flat, borderless full-pill tonal surfaces matching MD2 Chip geometry (`50%` corner radius)
 * and Cairn's restrained color hierarchy across light, dark, and cover-adaptive themes.
 */
object TrackTagBinder {

    fun bindSearchRowTags(
        context: Context,
        tags: SearchTrackDisplayTags,
        resolvingView: TextView,
        downloadedIcon: ImageView,
        sourceView: TextView,
        originalView: TextView
    ) {
        val density = context.resources.displayMetrics.density
        val pillCornerPx = 999f * density
        val compactGapPx = (4f * density).toInt()
        val trailingGapPx = (8f * density).toInt()

        if (tags.isResolving) {
            val badgeBg = CairnTheme.color(context, R.color.cairn_badge_online_bg)
            val badgeText = CairnTheme.color(context, R.color.cairn_badge_online_text)
            resolvingView.visibility = View.VISIBLE
            resolvingView.setTextColor(badgeText)
            resolvingView.background = createTonalPillDrawable(badgeBg, pillCornerPx)
            setEndMargin(resolvingView, trailingGapPx)
            downloadedIcon.visibility = View.GONE
            sourceView.visibility = View.GONE
            originalView.visibility = View.GONE
            return
        }

        resolvingView.visibility = View.GONE

        val showDownloaded = tags.isDownloaded
        val sourceLabel = tags.sourceLabel?.takeIf { it.isNotBlank() }
        val showSource = sourceLabel != null
        val showOriginal = tags.isOriginal

        if (showDownloaded) {
            downloadedIcon.visibility = View.VISIBLE
            downloadedIcon.imageTintList = ColorStateList.valueOf(
                CairnTheme.color(context, R.color.cairn_secondary_text)
            )
            setEndMargin(downloadedIcon, if (showSource || showOriginal) compactGapPx else trailingGapPx)
        } else {
            downloadedIcon.visibility = View.GONE
        }

        if (showSource) {
            val isLocal = sourceLabel == "本地"
            val bgColor = CairnTheme.color(
                context,
                if (isLocal) R.color.cairn_surface_elevated else R.color.cairn_badge_online_bg
            )
            val textColor = CairnTheme.color(
                context,
                if (isLocal) R.color.cairn_text_secondary else R.color.cairn_badge_online_text
            )
            sourceView.visibility = View.VISIBLE
            sourceView.text = sourceLabel
            sourceView.setTextColor(textColor)
            sourceView.background = createTonalPillDrawable(bgColor, pillCornerPx)
            setEndMargin(sourceView, if (showOriginal) compactGapPx else trailingGapPx)
        } else {
            sourceView.visibility = View.GONE
        }

        if (showOriginal) {
            val bgColor = CairnTheme.color(context, R.color.cairn_surface_elevated)
            val textColor = CairnTheme.color(context, R.color.cairn_primary)
            originalView.visibility = View.VISIBLE
            originalView.text = "原唱"
            originalView.setTextColor(textColor)
            originalView.background = createTonalPillDrawable(bgColor, pillCornerPx)
            setEndMargin(originalView, trailingGapPx)
        } else {
            originalView.visibility = View.GONE
        }
    }

    private fun createTonalPillDrawable(fillColor: Int, cornerPx: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cornerPx
            setColor(fillColor)
        }

    private fun setEndMargin(view: View, marginEndPx: Int) {
        val lp = view.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        if (lp.marginEnd != marginEndPx) {
            lp.marginEnd = marginEndPx
            view.layoutParams = lp
        }
    }
}
