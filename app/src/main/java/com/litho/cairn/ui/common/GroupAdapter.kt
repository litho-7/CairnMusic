package com.litho.cairn.ui.common

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.litho.cairn.R
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.artwork.ArtworkLoader
import com.litho.cairn.databinding.ItemGroupBinding

data class GroupRow(
    val id: String,
    val title: String,
    val subtitle: String,
    val artworkUri: String? = null,
    @DrawableRes val iconRes: Int = R.drawable.ic_album_placeholder,
    val tintIcon: Boolean = true,
    val showMore: Boolean = false
)

class GroupAdapter(
    private val artworkLoader: ArtworkLoader,
    private val onClick: (GroupRow) -> Unit,
    private val onMoreClick: ((View, GroupRow) -> Unit)? = null
) : ListAdapter<GroupRow, GroupAdapter.GroupViewHolder>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): GroupViewHolder {
        val binding = ItemGroupBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return GroupViewHolder(binding)
    }

    override fun onBindViewHolder(holder: GroupViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class GroupViewHolder(
        private val binding: ItemGroupBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(row: GroupRow) {
            binding.groupTitle.text = row.title
            binding.groupSubtitle.text = row.subtitle

            if (!row.artworkUri.isNullOrBlank()) {
                binding.groupIcon.setPadding(0, 0, 0, 0)
                binding.groupIcon.imageTintList = null
                artworkLoader.loadInto(binding.groupIcon, row.artworkUri, sizePx = 128)
            } else {
                val pad = (8 * binding.root.resources.displayMetrics.density).toInt()
                binding.groupIcon.setPadding(pad, pad, pad, pad)
                binding.groupIcon.setImageResource(row.iconRes)
                binding.groupIcon.imageTintList = if (row.tintIcon) {
                    CairnTheme.colorStateList(binding.root.context, R.color.cairn_primary)
                } else null
            }

            binding.btnGroupMore.visibility = if (row.showMore && onMoreClick != null) View.VISIBLE else View.GONE
            binding.btnGroupMore.setOnClickListener { v -> onMoreClick?.invoke(v, row) }
            binding.root.setOnClickListener { onClick(row) }
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<GroupRow>() {
            override fun areItemsTheSame(oldItem: GroupRow, newItem: GroupRow): Boolean = oldItem.id == newItem.id
            override fun areContentsTheSame(oldItem: GroupRow, newItem: GroupRow): Boolean = oldItem == newItem
        }
    }
}
