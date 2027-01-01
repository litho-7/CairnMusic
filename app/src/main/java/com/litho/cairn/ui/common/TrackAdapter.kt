package com.litho.cairn.ui.common

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.litho.cairn.R
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnTypography
import com.litho.cairn.artwork.ArtworkLoader
import com.litho.cairn.data.local.resolvedOnlinePlatformCode
import com.litho.cairn.data.model.MusicPlatform
import com.litho.cairn.data.model.Track
import com.litho.cairn.databinding.ItemTrackBinding

class TrackAdapter(
    private val artworkLoader: ArtworkLoader,
    private val onTrackClick: (Track, Int, View) -> Unit,
    private val onTrackMoreClick: (View, Track) -> Unit,
    private val onCancelResolving: (() -> Unit)? = null
) : ListAdapter<Track, TrackAdapter.TrackViewHolder>(DIFF_CALLBACK) {

    private var activeTrackId: String? = null
    private var resolvingTrackId: String? = null
    private var downloadedTrackIds: Set<String> = emptySet()

    fun setDownloadedTrackIds(trackIds: Set<String>) {
        if (downloadedTrackIds == trackIds) return
        val oldIds = downloadedTrackIds
        downloadedTrackIds = trackIds
        currentList.forEachIndexed { index, track ->
            if ((track.id in oldIds) != (track.id in trackIds)) {
                notifyItemChanged(index)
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
        holder.bind(getItem(position))
    }

    inner class TrackViewHolder(
        private val binding: ItemTrackBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        private var boundTrack: Track? = null

        init {
            binding.root.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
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

        fun bind(track: Track) {
            boundTrack = track
            val ctx = binding.root.context
            val isActive = track.id == activeTrackId
            val isResolving = track.id == resolvingTrackId
            CairnTypography.markRole(
                binding.trackTitle,
                if (isActive || isResolving) CairnTypography.Role.SANS_MEDIUM else CairnTypography.Role.SANS_REGULAR
            )
            CairnTypography.applyToHierarchy(binding.root)

            binding.trackTitle.text = track.title
            binding.trackTitle.setTextColor(
                CairnTheme.color(
                    ctx,
                    if (isActive || isResolving) R.color.cairn_secondary_text else R.color.cairn_text_primary
                )
            )
            binding.trackSubtitle.text = buildString {
                append(track.artist)
                if (track.album.isNotBlank()) {
                    append(" · ")
                    append(track.album)
                }
                if (track.bitrateKbps > 0) {
                    append(" · ")
                    append(track.bitrateKbps)
                    append("k")
                }
            }
            if (isResolving) {
                binding.trackResolvingProgress.visibility = View.VISIBLE
                binding.trackDuration.visibility = View.GONE
                binding.trackBadge.visibility = View.VISIBLE
                binding.trackBadge.text = "解析中…"
                if (onCancelResolving != null) {
                    binding.btnTrackCancelResolve.visibility = View.VISIBLE
                    binding.btnTrackMore.visibility = View.GONE
                } else {
                    binding.btnTrackCancelResolve.visibility = View.GONE
                    binding.btnTrackMore.visibility = View.VISIBLE
                }
            } else {
                binding.trackResolvingProgress.visibility = View.GONE
                binding.trackDuration.visibility = View.VISIBLE
                binding.trackDuration.text = formatDurationMs(track.durationMs)
                binding.btnTrackCancelResolve.visibility = View.GONE
                binding.btnTrackMore.visibility = View.VISIBLE
                val isDownloaded = track.id in downloadedTrackIds
                if (track.isOnline) {
                    val shortPlatform = MusicPlatform.shortBadge(
                        MusicPlatform.normalizeCode(track.platformCode, track.extraJson)
                    )
                    binding.trackBadge.visibility = View.VISIBLE
                    binding.trackBadge.text = if (isDownloaded) "已下载 · $shortPlatform" else shortPlatform
                } else if (isDownloaded) {
                    val pairedPlatform = track.resolvedOnlinePlatformCode()?.let(MusicPlatform::shortBadge)
                    binding.trackBadge.visibility = View.VISIBLE
                    binding.trackBadge.text = if (!pairedPlatform.isNullOrBlank()) {
                        "已下载 · $pairedPlatform"
                    } else {
                        "已下载"
                    }
                } else {
                    binding.trackBadge.visibility = View.GONE
                }
            }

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
