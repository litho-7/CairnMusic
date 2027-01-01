package com.litho.cairn.ui.common

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.litho.cairn.R
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnTypography
import com.litho.cairn.artwork.ArtworkLoader
import com.litho.cairn.data.model.Track
import com.litho.cairn.databinding.ItemTrackBinding

class TrackAdapter(
    private val artworkLoader: ArtworkLoader,
    private val onlineEnabled: Boolean,
    private val surface: Surface = Surface.LIST,
    private val showRank: Boolean = false,
    private val onTrackClick: (Track, Int, View) -> Unit,
    private val onTrackMoreClick: (View, Track) -> Unit,
    private val onCancelResolving: (() -> Unit)? = null
) : ListAdapter<Track, TrackAdapter.TrackViewHolder>(DIFF_CALLBACK) {

    enum class Surface { SEARCH, LIST, LIBRARY }

    private var activeTrackId: String? = null
    private var resolvingTrackId: String? = null
    private var downloadedTrackIds: Set<String> = emptySet()

    fun submitResults(tracks: List<Track>, downloadedIds: Set<String>) {
        val previousIds = downloadedTrackIds
        downloadedTrackIds = downloadedIds
        submitList(tracks) {
            if (previousIds != downloadedIds) {
                currentList.forEachIndexed { index, track ->
                    if ((track.id in previousIds) != (track.id in downloadedIds)) notifyItemChanged(index)
                }
            }
        }
    }

    fun setActiveTrackId(trackId: String?) {
        if (activeTrackId == trackId) return
        val oldId = activeTrackId
        activeTrackId = trackId
        currentList.forEachIndexed { index, track ->
            if (track.id == oldId || track.id == trackId) {
                notifyItemChanged(index)
            }
        }
    }

    fun setResolvingTrackId(trackId: String?) {
        if (resolvingTrackId == trackId) return
        val oldId = resolvingTrackId
        resolvingTrackId = trackId
        currentList.forEachIndexed { index, track ->
            if (track.id == oldId || track.id == trackId) {
                notifyItemChanged(index)
            }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TrackViewHolder {
        val binding = ItemTrackBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return TrackViewHolder(binding)
    }

    override fun onBindViewHolder(holder: TrackViewHolder, position: Int) {
        holder.bind(getItem(position), position)
    }

    inner class TrackViewHolder(
        private val binding: ItemTrackBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        private var boundTrack: Track? = null

        init {
            binding.root.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION && !getItem(pos).isUnavailable) {
                    onTrackClick(getItem(pos), pos, binding.trackCover)
                }
            }
            binding.btnTrackCancelResolve.setOnClickListener {
                onCancelResolving?.invoke()
            }
            binding.btnTrackMore.setOnClickListener { view ->
                boundTrack?.let { onTrackMoreClick(view, it) }
            }
        }

        fun bind(track: Track, position: Int) {
            boundTrack = track
            val ctx = binding.root.context
            binding.root.isClickable = !track.isUnavailable
            val isActive = !track.isUnavailable && track.id == activeTrackId
            val isResolving = !track.isUnavailable && track.id == resolvingTrackId
            binding.trackRank.isVisible = showRank
            if (showRank) {
                binding.trackRank.text = ctx.getString(R.string.home_pick_index, position + 1)
                CairnTypography.markRole(binding.trackRank, CairnTypography.Role.SERIF_DISPLAY)
                binding.trackRank.setTextColor(
                    CairnTheme.color(
                        ctx,
                        if (position < 3 || isActive || isResolving) {
                            R.color.cairn_secondary_text
                        } else {
                            R.color.cairn_text_secondary
                        }
                    )
                )
            }
            CairnTypography.markRole(
                binding.trackTitle,
                if (isActive || isResolving) CairnTypography.Role.SANS_MEDIUM else CairnTypography.Role.SANS_REGULAR
            )
            CairnTypography.applyToHierarchy(binding.root)

            binding.trackTitle.text = track.title
            binding.trackTitle.setTextColor(
                CairnTheme.color(
                    ctx,
                    when {
                        track.isUnavailable -> R.color.cairn_text_secondary
                        isActive || isResolving -> R.color.cairn_secondary_text
                        else -> R.color.cairn_text_primary
                    }
                )
            )
            val tags = TrackTagResolver.resolveTags(track, downloadedTrackIds, onlineEnabled)
            val subtitle = buildString {
                append(TrackTagResolver.formatArtistSubtitle(track))
                if (surface != Surface.SEARCH && track.bitrateKbps > 0) {
                    append(" · ")
                    append(track.bitrateKbps)
                    append("k")
                }
            }
            binding.trackMetadata.root.bind(
                tags.copy(isResolving = isResolving),
                subtitle, track.isUnavailable
            )
            binding.trackResolvingProgress.isVisible = isResolving
            if (isResolving) {
                binding.trackResolvingProgress.setIndicatorColor(CairnTheme.color(ctx, R.color.cairn_secondary))
            }
            binding.trackDuration.isVisible = !isResolving && surface != Surface.SEARCH
            if (binding.trackDuration.isVisible) binding.trackDuration.text = formatDurationMs(track.durationMs)
            binding.btnTrackCancelResolve.isVisible = isResolving && onCancelResolving != null
            binding.btnTrackMore.isVisible = !binding.btnTrackCancelResolve.isVisible

            artworkLoader.loadInto(binding.trackCover, track, sizePx = 128)
            binding.trackCover.alpha = if (CairnMotion.isHeroHidden(binding.trackCover)) 0f else 1f
        }
    }

    companion object {
        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<Track>() {
            override fun areItemsTheSame(oldItem: Track, newItem: Track): Boolean = oldItem.id == newItem.id
            override fun areContentsTheSame(oldItem: Track, newItem: Track): Boolean = oldItem == newItem
        }
    }
}

fun formatDurationMs(durationMs: Long): String {
    if (durationMs <= 0L) return "00:00"
    val totalSeconds = durationMs / 1000L
    val minutes = totalSeconds / 60L
    val seconds = totalSeconds % 60L
    return buildString(5) {
        if (minutes < 10L) append('0')
        append(minutes)
        append(':')
        if (seconds < 10L) append('0')
        append(seconds)
    }
}
