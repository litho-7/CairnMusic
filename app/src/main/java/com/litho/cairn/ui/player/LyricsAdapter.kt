package com.litho.cairn.ui.player

import android.graphics.Typeface
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.litho.cairn.R
import com.litho.cairn.databinding.ItemLyricLineBinding
import com.litho.cairn.lyrics.LyricLine

class LyricsAdapter(
    private val onLineClick: (LyricLine) -> Unit
) : RecyclerView.Adapter<LyricsAdapter.LyricViewHolder>() {

    private var lines: List<LyricLine> = emptyList()
    private var activeIndex: Int = -1

    fun submitLyrics(newLines: List<LyricLine>) {
        lines = newLines
        activeIndex = -1
        notifyDataSetChanged()
    }

    fun setActiveIndex(index: Int): Boolean {
        if (index == activeIndex) return false
        val previous = activeIndex
        activeIndex = index
        if (previous in lines.indices) notifyItemChanged(previous)
        if (activeIndex in lines.indices) notifyItemChanged(activeIndex)
        return true
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): LyricViewHolder {
        val binding = ItemLyricLineBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return LyricViewHolder(binding)
    }

    override fun onBindViewHolder(holder: LyricViewHolder, position: Int) {
        holder.bind(lines[position], position == activeIndex)
    }

    override fun getItemCount(): Int = lines.size

    inner class LyricViewHolder(
        private val binding: ItemLyricLineBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(line: LyricLine, isActive: Boolean) {
            val ctx = binding.root.context
            binding.lyricText.text = line.text
            binding.lyricText.textSize = if (isActive) 16f else 14f
            binding.lyricText.typeface = if (isActive) {
                Typeface.create("sans-serif-medium", Typeface.NORMAL)
            } else {
                Typeface.SANS_SERIF
            }
            binding.lyricText.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    if (isActive) R.color.cairn_primary else R.color.cairn_text_secondary
                )
            )

            if (!line.translation.isNullOrBlank()) {
                binding.lyricTranslation.visibility = View.VISIBLE
                binding.lyricTranslation.text = line.translation
                binding.lyricTranslation.setTextColor(
                    ContextCompat.getColor(
                        ctx,
                        if (isActive) R.color.cairn_secondary_text else R.color.cairn_text_secondary
                    )
                )
            } else {
                binding.lyricTranslation.visibility = View.GONE
            }

            binding.root.setOnClickListener { onLineClick(line) }
        }
    }
}
