package com.litho.cairn.ui.home

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.TooltipCompat
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import com.litho.cairn.R
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.data.local.pairedOnlineMarker
import com.litho.cairn.data.local.resolvedOnlinePlatformCode
import com.litho.cairn.data.model.MusicPlatform
import com.litho.cairn.data.model.Track
import com.litho.cairn.databinding.HomeLeadBinding
import com.litho.cairn.databinding.ItemHomeSongBinding
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnTypography
import com.litho.cairn.ui.common.SearchTrackDisplayTags
import com.litho.cairn.ui.common.TrackActionsHelper
import com.litho.cairn.ui.common.TrackMetadataLayout
import com.litho.cairn.ui.common.TrackTagResolver
import com.litho.cairn.ui.common.formatDurationMs
import kotlinx.coroutines.CoroutineScope

internal fun homeSourceLabel(context: Context, track: Track, onlineEnabled: Boolean): String? {
    if (!onlineEnabled) return null
    val marker = track.pairedOnlineMarker()
    val status = context.getString(when {
        track.isOnline -> R.string.badge_online
        marker == null -> return null
        marker.manualLink -> R.string.home_linked
        else -> R.string.home_downloaded
    })
    val code = track.resolvedOnlinePlatformCode()?.takeIf { it.isNotBlank() } ?: return status
    return context.getString(R.string.home_source, status, MusicPlatform.displayName(code))
}

/** The lead and today's picks share a queue. Charts use the same rows with their own queue. */
internal class HomeSongs(
    private val container: LinearLayout,
    private val locator: CairnServiceLocator,
    private val scope: CoroutineScope
) {
    private val context get() = container.context
    private val rows = mutableListOf<Row>()
    private var queue: List<Track> = emptyList()
    private var leadActions: HomeLeadBinding? = null

    fun bind(tracks: List<Track>, lead: HomeLeadBinding? = null, limit: Int = tracks.size) {
        if (tracks == queue) return
        queue = tracks
        leadActions = lead?.takeIf { tracks.isNotEmpty() }
        rows.forEach { locator.artworkLoader.cancelLoad(it.cover) }
        rows.clear()
        container.removeAllViews()
        val onlineEnabled = locator.flavorCapabilities.isOnlineEnabled
        tracks.take(limit).forEachIndexed { index, track ->
            val tags = TrackTagResolver.resolveTags(track, emptySet(), onlineEnabled)
            val source = homeSourceLabel(context, track, onlineEnabled)
            val displayTags = if (source == null) tags else tags.copy(sourceLabel = source)
            val row = if (index == 0 && lead != null) {
                lead.favorite.setOnClickListener { TrackActionsHelper.toggleFavorite(context, scope, track) }
                lead.playNext.setOnClickListener { TrackActionsHelper.playNext(context, track) }
                val album = track.album.trim().takeUnless { it == "未知专辑" || it == "<unknown>" || it == track.title }
                lead.artist.text = listOfNotNull(track.artist, album).filter { it.isNotBlank() }.joinToString(" · ")
                Row(track, lead.root, lead.title, lead.trackMetadata.root, displayTags, lead.duration, lead.more, lead.cover)
            } else {
                val item = ItemHomeSongBinding.inflate(LayoutInflater.from(context), container, true)
                if (lead == null) {
                    item.chartRank.isVisible = true
                    item.chartRank.text = context.getString(R.string.home_chart_rank, index + 1)
                    CairnTypography.markRole(item.chartRank, CairnTypography.Role.SANS_MEDIUM)
                }
                CairnTypography.applyToHierarchy(item.root)
                Row(track, item.root, item.title, item.trackMetadata.root, displayTags, item.duration, item.more, item.cover)
            }
            rows.add(row)
            locator.artworkLoader.loadInto(row.cover, track, sizePx = if (row.root == lead?.root) 640 else 128)
            row.title.text = track.title
            ViewCompat.replaceAccessibilityAction(
                row.root, AccessibilityActionCompat.ACTION_CLICK,
                context.getString(R.string.home_play_song, track.title, track.artist), null
            )
            row.root.setOnClickListener {
                locator.playbackController.playTracks(tracks, index)
                TrackActionsHelper.openPlayer(context, row.cover)
            }
            row.more.setOnClickListener {
                if (locator.playbackController.state.value.resolvingTrack?.id == track.id) {
                    locator.playbackController.cancelResolving()
                } else {
                    TrackActionsHelper.showTrackOverflowMenu(context, it, scope, track)
                }
            }
        }
        updateFavorite()
        updatePlayback()
    }

    fun updateFavorite() {
        val favorite = leadActions?.favorite ?: return
        val track = queue.firstOrNull() ?: return
        val liked = locator.repository.isFavoriteTrack(track)
        favorite.setImageResource(if (liked) R.drawable.ic_favorite else R.drawable.ic_favorite_border)
        favorite.imageTintList = CairnTheme.colorStateList(context,
            if (liked) R.color.cairn_favorite_active else R.color.cairn_text_secondary)
        favorite.contentDescription = context.getString(
            if (liked) R.string.home_unlike else R.string.home_like, track.title
        )
        TooltipCompat.setTooltipText(favorite, favorite.contentDescription)
    }

    fun updatePlayback() {
        val state = locator.playbackController.state.value
        for (row in rows) {
            val resolving = row.track.id == state.resolvingTrack?.id
            val active = resolving || row.track.id == state.currentTrack?.id
            row.title.setTextColor(CairnTheme.color(context,
                if (active) R.color.cairn_secondary_text else R.color.cairn_text_primary))
            val isLead = row.root == leadActions?.root
            row.metadata.bind(
                if (resolving) row.tags.copy(isResolving = true) else row.tags,
                if (isLead) null else row.track.artist
            )
            row.duration.isVisible = !resolving && row.track.durationMs > 0
            if (row.duration.isVisible) row.duration.text = formatDurationMs(row.track.durationMs)
            row.duration.setTextColor(CairnTheme.color(context, R.color.cairn_text_secondary))
            row.more.setImageResource(when {
                resolving -> R.drawable.ic_close
                isLead -> R.drawable.ic_more_horiz
                else -> R.drawable.ic_more_vert
            })
            row.more.contentDescription = context.getString(
                if (resolving) R.string.action_cancel_resolve else R.string.cd_more_options
            )
            row.more.imageTintList = CairnTheme.colorStateList(context,
                if (resolving) R.color.cairn_secondary_text else R.color.cairn_text_secondary)
        }
    }

    private class Row(
        val track: Track,
        val root: View,
        val title: TextView,
        val metadata: TrackMetadataLayout,
        val tags: SearchTrackDisplayTags,
        val duration: TextView,
        val more: ImageButton,
        val cover: ImageView
    )
}
