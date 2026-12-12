package com.litho.cairn.ui.player

import android.graphics.Typeface
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.litho.cairn.R
import com.litho.cairn.databinding.ItemLyricLineBinding
import com.litho.cairn.lyrics.LyricLine
import com.litho.cairn.player.LyricAlignment
import com.litho.cairn.player.LyricFontSize

class LyricsAdapter(
    private val onLineClick: (LyricLine) -> Unit,
    private val onLineLongClick: (LyricLine) -> Unit
) : RecyclerView.Adapter<LyricsAdapter.LyricViewHolder>() {

    private var lines: List<LyricLine> = emptyList()
    private var activeIndex: Int = -1
    private var previewIndex: Int = -1
    private var fontSize: LyricFontSize = LyricFontSize.MEDIUM
    private var alignment: LyricAlignment = LyricAlignment.LEFT
    private var showTranslation: Boolean = true

    fun submitLyrics(newLines: List<LyricLine>) {
        lines = newLines
        activeIndex = -1
        previewIndex = -1
        notifyDataSetChanged()
    }

    fun getLineAt(position: Int): LyricLine? = lines.getOrNull(position)

    fun setActiveIndex(index: Int): Boolean {
        if (index == activeIndex) return false
        val previous = activeIndex
        activeIndex = index
        if (previous in lines.indices) notifyItemChanged(previous, PAYLOAD_STATE)
        if (activeIndex in lines.indices) notifyItemChanged(activeIndex, PAYLOAD_STATE)
        return true
    }

    fun setPreviewIndex(index: Int) {
        if (index == previewIndex) return
        val previous = previewIndex
        previewIndex = index
        if (previous in lines.indices) notifyItemChanged(previous, PAYLOAD_STATE)
        if (previewIndex in lines.indices) notifyItemChanged(previewIndex, PAYLOAD_STATE)
    }

    fun updateDisplayOptions(
        fontSize: LyricFontSize,
        alignment: LyricAlignment,
        showTranslation: Boolean
    ) {
        val changed = this.fontSize != fontSize ||
            this.alignment != alignment ||
            this.showTranslation != showTranslation
        if (!changed) return
        this.fontSize = fontSize
        this.alignment = alignment
        this.showTranslation = showTranslation
        if (lines.isNotEmpty()) {
            notifyItemRangeChanged(0, lines.size)
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): LyricViewHolder {
        val binding = ItemLyricLineBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return LyricViewHolder(binding)
    }

    override fun onBindViewHolder(holder: LyricViewHolder, position: Int) {
        holder.bind(lines[position], position == activeIndex, position == previewIndex)
    }

    override fun onBindViewHolder(holder: LyricViewHolder, position: Int, payloads: MutableList<Any>) {
        holder.bind(lines[position], position == activeIndex, position == previewIndex)
    }

    override fun getItemCount(): Int = lines.size

    inner class LyricViewHolder(
        private val binding: ItemLyricLineBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(line: LyricLine, isActive: Boolean, isPreview: Boolean) {
            val ctx = binding.root.context
            val textGravity = if (alignment == LyricAlignment.CENTER) {
                Gravity.CENTER_HORIZONTAL
            } else {
                Gravity.START
            }

            binding.lyricText.gravity = textGravity
            binding.lyricText.text = line.text
            binding.lyricText.textSize = if (isActive) fontSize.activeSp else fontSize.inactiveSp
            binding.lyricText.typeface = if (isActive || isPreview) {
                Typeface.create("sans-serif-medium", Typeface.NORMAL)
            } else {
                Typeface.SANS_SERIF
            }

            val mainColorRes = when {
                isActive -> R.color.cairn_text_primary
                isPreview -> R.color.cairn_secondary_text
                else -> R.color.cairn_text_secondary
            }
            binding.lyricText.setTextColor(ContextCompat.getColor(ctx, mainColorRes))
            binding.lyricText.alpha = when {
                isActive || isPreview -> 1.0f
                else -> 0.78f
            }

            val translation = line.translation?.takeIf { it.isNotBlank() }
            if (showTranslation && translation != null) {
                binding.lyricTranslation.visibility = View.VISIBLE
                binding.lyricTranslation.gravity = textGravity
                binding.lyricTranslation.text = translation
                binding.lyricTranslation.textSize = fontSize.translationSp
                binding.lyricTranslation.setTextColor(
                    ContextCompat.getColor(
                        ctx,
                        if (isActive) R.color.cairn_secondary_text else R.color.cairn_text_secondary
                    )
                )
                binding.lyricTranslation.alpha = if (isActive || isPreview) 0.96f else 0.72f
            } else {
                binding.lyricTranslation.visibility = View.GONE
            }

            binding.root.setOnClickListener { onLineClick(line) }
            binding.root.setOnLongClickListener {
                onLineLongClick(line)
                true
            }
        }
    }

    companion object {
        private const val PAYLOAD_STATE = "lyric_state"
    }
}
