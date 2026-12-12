package com.litho.cairn.ui.common

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.litho.cairn.R
import com.litho.cairn.artwork.ArtworkLoader
import com.litho.cairn.data.model.Track
import com.litho.cairn.databinding.ItemTrackBinding

class TrackAdapter(
    private val artworkLoader: ArtworkLoader,
    private val onTrackClick: (Track, Int) -> Unit,
    private val onTrackMoreClick: (View, Track) -> Unit
) : ListAdapter<Track, TrackAdapter.TrackViewHolder>(DIFF_CALLBACK) {

    private var activeTrackId: String? = null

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

        fun bind(track: Track) {
            val ctx = binding.root.context
            val isActive = track.id == activeTrackId

            binding.trackTitle.text = track.title
            binding.trackTitle.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    if (isActive) R.color.cairn_secondary else R.color.cairn_text_primary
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
            binding.trackDuration.text = formatDurationMs(track.durationMs)
            binding.trackBadge.visibility = if (track.isOnline) View.VISIBLE else View.GONE

            artworkLoader.loadInto(binding.trackCover, track, sizePx = 128)

            binding.root.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    onTrackClick(getItem(pos), pos)
                }
            }
            binding.btnTrackMore.setOnClickListener { view ->
                onTrackMoreClick(view, track)
            }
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
    return "%02d:%02d".format(minutes, seconds)
}
