package com.litho.cairn.ui.home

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
import com.litho.cairn.data.model.Track
import com.litho.cairn.databinding.HomeLeadBinding
import com.litho.cairn.databinding.ItemHomeSongBinding
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnTypography
import com.litho.cairn.ui.common.PlayingEqDrawable
import com.litho.cairn.ui.common.SearchTrackDisplayTags
import com.litho.cairn.ui.common.TrackActionsHelper
import com.litho.cairn.ui.common.TrackMetadataLayout
import com.litho.cairn.ui.common.TrackTagResolver
import com.litho.cairn.ui.common.formatDurationMs
import kotlinx.coroutines.CoroutineScope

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
    private var expanded: Boolean = false
    private var showingPlayingEq: Boolean = false
    private val playingEqDrawable = PlayingEqDrawable()

    val hiddenPickCount: Int
        get() = if (leadActions != null) (rows.size - DEFAULT_VISIBLE_WITH_LEAD).coerceAtLeast(0) else 0

    var isExpanded: Boolean
        get() = expanded
        set(value) {
            if (expanded == value) return
            expanded = value
            applyRowVisibility()
        }

    fun bind(tracks: List<Track>, lead: HomeLeadBinding? = null, limit: Int = tracks.size) {
        if (tracks == queue) {
            applyRowVisibility()
            return
        }
        queue = tracks
        expanded = false
        showingPlayingEq = false
        playingEqDrawable.stop()
        leadActions = lead?.takeIf { tracks.isNotEmpty() }
        rows.forEach { row -> row.cover?.let(locator.artworkLoader::cancelLoad) }
        rows.clear()
        container.removeAllViews()
        val onlineEnabled = locator.flavorCapabilities.isOnlineEnabled
        tracks.take(limit).forEachIndexed { index, track ->
            val displayTags = TrackTagResolver.resolveTags(track, emptySet(), onlineEnabled)
            val row = if (index == 0 && lead != null) {
                lead.favorite.setOnClickListener { TrackActionsHelper.toggleFavorite(context, scope, track) }
                lead.playNext.setOnClickListener { TrackActionsHelper.playNext(context, track) }
                val playLead = View.OnClickListener {
                    locator.playbackController.playTracks(tracks, 0)
                    TrackActionsHelper.openPlayer(context, lead.cover)
                }
                lead.leadCard.setOnClickListener(playLead)
                lead.btnPlayLead.setOnClickListener(playLead)
                val album = track.album.trim().takeUnless { it == "未知专辑" || it == "<unknown>" || it == track.title }
                lead.artist.text = listOfNotNull(track.artist, album).filter { it.isNotBlank() }.joinToString(" · ")
                Row(
                    track = track,
                    root = lead.leadCard,
                    title = lead.title,
                    metadata = lead.trackMetadata.root,
                    tags = displayTags,
                    duration = lead.duration,
                    more = lead.more,
                    cover = lead.cover,
                    rankView = null,
                    isChartRow = false
                )
            } else {
                val item = ItemHomeSongBinding.inflate(LayoutInflater.from(context), container, true)
                val isChart = lead == null
                item.chartRank.isVisible = true
                item.chartRank.text = context.getString(R.string.home_pick_index, index + 1)
                CairnTypography.markRole(item.chartRank, CairnTypography.Role.SERIF_DISPLAY)
                item.cover.isVisible = true
                CairnTypography.applyToHierarchy(item.root)
                Row(
                    track = track,
                    root = item.root,
                    title = item.title,
                    metadata = item.trackMetadata.root,
                    tags = displayTags,
                    duration = item.duration,
                    more = item.more,
                    cover = item.cover,
                    rankView = item.chartRank,
                    isChartRow = isChart
                )
            }
            rows.add(row)
            row.cover?.let { cover ->
                locator.artworkLoader.loadInto(cover, track, sizePx = if (index == 0 && lead != null) 640 else 128)
            }
            row.title.text = track.title
            ViewCompat.replaceAccessibilityAction(
                row.root, AccessibilityActionCompat.ACTION_CLICK,
                context.getString(R.string.home_play_song, track.title, track.artist), null
            )
            if (!(index == 0 && lead != null)) {
                row.root.setOnClickListener {
                    locator.playbackController.playTracks(tracks, index)
                    TrackActionsHelper.openPlayer(context, row.cover)
                }
            }
            row.more.setOnClickListener {
                if (locator.playbackController.state.value.resolvingTrack?.id == track.id) {
                    locator.playbackController.cancelResolving()
                } else {
                    TrackActionsHelper.showTrackOverflowMenu(context, it, scope, track)
                }
            }
        }
        applyRowVisibility()
        updateFavorite()
        updatePlayback()
    }

    private fun applyRowVisibility() {
        if (leadActions == null) return
        rows.forEachIndexed { index, row ->
            if (index > 0) {
                row.root.isVisible = expanded || index < DEFAULT_VISIBLE_WITH_LEAD
            }
        }
    }

    fun updateFavorite() {
        val favorite = leadActions?.favorite ?: return
        val track = queue.firstOrNull() ?: return
        val liked = locator.repository.isFavoriteTrack(track)
        favorite.setImageResource(if (liked) R.drawable.ic_favorite else R.drawable.ic_favorite_border)
        favorite.imageTintList = CairnTheme.colorStateList(
            context,
            if (liked) R.color.cairn_favorite_active else R.color.cairn_text_secondary
        )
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
            row.title.setTextColor(
                CairnTheme.color(
                    context,
                    if (active) R.color.cairn_secondary_text else R.color.cairn_text_primary
                )
            )
            row.rankView?.setTextColor(
                CairnTheme.color(
                    context,
                    if (active || row.isChartRow) R.color.cairn_secondary_text else R.color.cairn_text_secondary
                )
            )
            val isLead = row.root == leadActions?.leadCard
            if (isLead) {
                leadActions?.btnPlayLead?.let { playButton ->
                    val playingLead = active && state.isPlaying
                    playButton.setText(if (playingLead) R.string.home_lead_playing else R.string.home_lead_play)
                    if (playingLead) {
                        if (!showingPlayingEq) {
                            playButton.icon = playingEqDrawable
                            showingPlayingEq = true
                        }
                        playingEqDrawable.start()
                    } else {
                        playingEqDrawable.stop()
                        if (showingPlayingEq) {
                            playButton.setIconResource(R.drawable.ic_play)
                            showingPlayingEq = false
                        }
                    }
                    playButton.contentDescription = playButton.text
                }
            }
            row.metadata.bind(
                if (resolving) row.tags.copy(isResolving = true) else row.tags,
                if (isLead) null else row.track.artist
            )
            row.duration.isVisible = !resolving && row.track.durationMs > 0
            if (row.duration.isVisible) row.duration.text = formatDurationMs(row.track.durationMs)
            row.duration.setTextColor(CairnTheme.color(context, R.color.cairn_text_secondary))
            row.more.setImageResource(
                when {
                    resolving -> R.drawable.ic_close
                    isLead -> R.drawable.ic_more_horiz
                    else -> R.drawable.ic_more_vert
                }
            )
            row.more.contentDescription = context.getString(
                if (resolving) R.string.action_cancel_resolve else R.string.cd_more_options
            )
            row.more.imageTintList = CairnTheme.colorStateList(
                context,
                if (resolving) R.color.cairn_secondary_text else R.color.cairn_text_secondary
            )
        }
    }

    fun stopAnimations() {
        playingEqDrawable.stop()
    }

    private class Row(
        val track: Track,
        val root: View,
        val title: TextView,
        val metadata: TrackMetadataLayout,
        val tags: SearchTrackDisplayTags,
        val duration: TextView,
        val more: ImageButton,
        val cover: ImageView?,
        val rankView: TextView?,
        val isChartRow: Boolean
    )

    companion object {
        // Lead track (index 0) + 4 visible picks before the expand toggle.
        const val DEFAULT_VISIBLE_WITH_LEAD = 5
    }
}
