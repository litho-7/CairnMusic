package com.litho.cairn.ui.search

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.litho.cairn.R
import com.litho.cairn.artwork.ArtworkLoader
import com.litho.cairn.data.model.Track
import com.litho.cairn.databinding.ItemSearchTrackBinding
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnTypography
import com.litho.cairn.ui.common.CairnMotion
import com.litho.cairn.ui.common.SearchTrackDisplayTags
import com.litho.cairn.ui.common.TrackTagBinder
import com.litho.cairn.ui.common.TrackTagResolver

/**
 * Search results adapter featuring a NetEase-inspired two-row layout:
 * - Row 1: Track title
 * - Row 2: Ordered inline tags on the left (downloaded checkmark -> source platform -> original badge)
 *   followed by the artist metadata on the right.
 */
class SearchTrackAdapter(
    private val artworkLoader: ArtworkLoader,
    private val onlineEnabled: Boolean,
    private val onTrackClick: (Track, Int, View) -> Unit,
    private val onTrackMoreClick: (View, Track) -> Unit,
    private val onCancelResolving: (() -> Unit)? = null
) : ListAdapter<Track, SearchTrackAdapter.SearchTrackViewHolder>(DIFF_CALLBACK) {

    private var activeTrackId: String? = null
    private var resolvingTrackId: String? = null
    private var downloadedTrackIds: Set<String> = emptySet()
    private var originalOverrides: Map<String, Boolean> = emptyMap()
    private var resolvedTagsById: Map<String, SearchTrackDisplayTags> = emptyMap()

    fun submitResults(
        tracks: List<Track>,
        downloadedIds: Set<String>,
        explicitOriginalOverrides: Map<String, Boolean> = emptyMap()
    ) {
        val oldTags = resolvedTagsById
        downloadedTrackIds = downloadedIds
        originalOverrides = explicitOriginalOverrides
        resolvedTagsById = TrackTagResolver.resolveBatchTags(
            tracks = tracks,
            downloadedTrackIds = downloadedIds,
            onlineEnabled = onlineEnabled,
            explicitOriginalOverrides = explicitOriginalOverrides
        )
        submitList(tracks) {
            currentList.forEachIndexed { index, track ->
                if (oldTags[track.id] != resolvedTagsById[track.id]) {
                    notifyItemChanged(index)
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

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): SearchTrackViewHolder {
        val binding = ItemSearchTrackBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return SearchTrackViewHolder(binding)
    }

    override fun onBindViewHolder(holder: SearchTrackViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class SearchTrackViewHolder(
        private val binding: ItemSearchTrackBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        private var boundTrack: Track? = null

        init {
            binding.root.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    onTrackClick(getItem(pos), pos, binding.searchTrackCover)
                }
            }
            binding.btnSearchTrackCancelResolve.setOnClickListener {
                onCancelResolving?.invoke()
            }
            binding.btnSearchTrackMore.setOnClickListener { view ->
                boundTrack?.let { onTrackMoreClick(view, it) }
            }
        }

        fun bind(track: Track) {
            boundTrack = track
            val ctx = binding.root.context
            val isActive = track.id == activeTrackId
            val isResolving = track.id == resolvingTrackId
            CairnTypography.markRole(
                binding.searchTrackTitle,
                if (isActive || isResolving) CairnTypography.Role.SANS_MEDIUM else CairnTypography.Role.SANS_REGULAR
            )
            CairnTypography.applyToHierarchy(binding.root)

            binding.searchTrackTitle.text = track.title
            binding.searchTrackTitle.setTextColor(
                CairnTheme.color(
                    ctx,
                    if (isActive || isResolving) R.color.cairn_secondary_text else R.color.cairn_text_primary
                )
            )
            binding.searchTrackArtist.text = TrackTagResolver.formatArtistSubtitle(track)
            binding.searchTrackArtist.setTextColor(CairnTheme.color(ctx, R.color.cairn_text_secondary))

            val baseTags = resolvedTagsById[track.id] ?: SearchTrackDisplayTags(
                isDownloaded = track.id in downloadedTrackIds,
                sourceLabel = if (track.isOnline) "在线" else "本地",
                isOriginal = false
            )
            val displayTags = if (isResolving) baseTags.copy(isResolving = true) else baseTags
            TrackTagBinder.bindSearchRowTags(
                context = ctx,
                tags = displayTags,
                resolvingView = binding.tagTrackResolving,
                downloadedIcon = binding.iconDownloadedCheck,
                sourceView = binding.tagTrackSource,
                originalView = binding.tagTrackOriginal
            )

            if (isResolving) {
                binding.searchTrackResolvingProgress.visibility = View.VISIBLE
                binding.searchTrackResolvingProgress.setIndicatorColor(
                    CairnTheme.color(ctx, R.color.cairn_secondary)
                )
                if (onCancelResolving != null) {
                    binding.btnSearchTrackCancelResolve.visibility = View.VISIBLE
                    binding.btnSearchTrackMore.visibility = View.GONE
                } else {
                    binding.btnSearchTrackCancelResolve.visibility = View.GONE
                    binding.btnSearchTrackMore.visibility = View.VISIBLE
                }
            } else {
                binding.searchTrackResolvingProgress.visibility = View.GONE
                binding.btnSearchTrackCancelResolve.visibility = View.GONE
                binding.btnSearchTrackMore.visibility = View.VISIBLE
            }

            artworkLoader.loadInto(binding.searchTrackCover, track, sizePx = 128)
            binding.searchTrackCover.alpha = if (CairnMotion.isHeroHidden(binding.searchTrackCover)) 0f else 1f
        }
    }

    companion object {
        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<Track>() {
            override fun areItemsTheSame(oldItem: Track, newItem: Track): Boolean = oldItem.id == newItem.id
            override fun areContentsTheSame(oldItem: Track, newItem: Track): Boolean = oldItem == newItem
        }
    }
}
