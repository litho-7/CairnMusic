package com.litho.cairn.ui.common

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import com.litho.cairn.R
import com.litho.cairn.data.local.isPairedOnlineLocal
import com.litho.cairn.data.local.resolvedOnlinePlatformCode
import com.litho.cairn.data.model.MusicPlatform
import com.litho.cairn.data.model.Track
import com.litho.cairn.theme.CairnTheme
import java.util.Locale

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
 * Encapsulates downloaded state, source platform labels, and original-version detection so
 * tag conventions remain consistent across the app and easy to refine later.
 */
object TrackTagResolver {

    private val EXPLICIT_IS_ORIGINAL_TRUE = Regex(""""(?:isOriginal|original)"\s*:\s*true\b""", RegexOption.IGNORE_CASE)
    private val EXPLICIT_IS_ORIGINAL_FALSE = Regex(""""(?:isOriginal|original)"\s*:\s*false\b""", RegexOption.IGNORE_CASE)
    private val EXPLICIT_IS_COVER_TRUE = Regex(""""isCover"\s*:\s*true\b""", RegexOption.IGNORE_CASE)
    private val EXPLICIT_ORIGIN_COVER_TYPE = Regex(""""originCoverType"\s*:\s*(\d+)""", RegexOption.IGNORE_CASE)

    private val ASCII_NON_ORIGINAL_PATTERNS = listOf(
        "live", "cover", "dj", "remix", "instrumental", "karaoke",
        "sped up", "slowed", "mashup", "bootleg", "demo", "acoustic"
    ).map { kw -> Regex("""(?<![a-z])${Regex.escape(kw)}(?![a-z])""") }

    private val CJK_NON_ORIGINAL_KEYWORDS = listOf(
        "现场", "演唱会", "翻唱", "伴奏", "纯音乐", "卡拉ok", "消音",
        "钢琴版", "吉他版", "吉他弹唱", "男声版", "女声版", "男生版", "女生版",
        "烟嗓", "加速", "降调", "升调", "慢放", "0.8x", "1.2x",
        "戏腔", "改编", "铃声", "片段", "试听", "二胡", "古筝", "唢呐", "笛子"
    )

    private val EXPLICIT_ORIGINAL_TITLE_MARKER = Regex("""[\(（\[【]原唱[\)）\]】]""")

    fun parseExplicitOriginalFlag(extraJson: String?): Boolean? {
        if (extraJson.isNullOrBlank()) return null
        if (EXPLICIT_IS_ORIGINAL_TRUE.containsMatchIn(extraJson)) return true
        if (EXPLICIT_IS_ORIGINAL_FALSE.containsMatchIn(extraJson)) return false
        if (EXPLICIT_IS_COVER_TRUE.containsMatchIn(extraJson)) return false
        val originType = EXPLICIT_ORIGIN_COVER_TYPE.find(extraJson)?.groupValues?.getOrNull(1)?.toIntOrNull()
        return when (originType) {
            1 -> true
            2 -> false
            else -> null
        }
    }

    fun looksLikeNonOriginalVersion(title: String, album: String): Boolean {
        val combined = "$title $album".lowercase(Locale.ROOT)
        for (keyword in CJK_NON_ORIGINAL_KEYWORDS) {
            if (combined.contains(keyword)) return true
        }
        for (pattern in ASCII_NON_ORIGINAL_PATTERNS) {
            if (pattern.containsMatchIn(combined)) return true
        }
        return false
    }

    fun resolveBatchTags(
        tracks: List<Track>,
        downloadedTrackIds: Set<String>,
        onlineEnabled: Boolean,
        explicitOriginalOverrides: Map<String, Boolean> = emptyMap()
    ): Map<String, SearchTrackDisplayTags> {
        if (tracks.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, SearchTrackDisplayTags>(tracks.size * 2)
        val claimedOriginalKeys = HashSet<Pair<String, String>>()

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
            val isOriginal = when {
                explicitOriginal != null -> explicitOriginal
                EXPLICIT_ORIGINAL_TITLE_MARKER.containsMatchIn(track.title) -> true
                !isOnlineIdentity -> false
                looksLikeNonOriginalVersion(track.title, track.album) -> false
                track.artist.isBlank() || track.artist == "未知艺术家" -> false
                else -> {
                    val normTitle = normalizeTitleKey(track.title)
                    val groupPlatform = platformCode.orEmpty()
                    if (normTitle.isNotEmpty()) {
                        claimedOriginalKeys.add(groupPlatform to normTitle)
                    } else {
                        false
                    }
                }
            }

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

    private fun normalizeTitleKey(title: String): String =
        title.trim()
            .lowercase(Locale.ROOT)
            .replace(Regex("""[\s\-_·•()（）\[\]【】《》'"`.,!?！？]+"""), "")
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
