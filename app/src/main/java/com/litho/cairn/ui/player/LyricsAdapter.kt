package com.litho.cairn.ui.player

import android.graphics.Color
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.graphics.ColorUtils
import androidx.recyclerview.widget.RecyclerView
import com.litho.cairn.R
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnTypography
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
    private var currentPositionMs: Long = 0L
    private var fontSize: LyricFontSize = LyricFontSize.MEDIUM
    private var alignment: LyricAlignment = LyricAlignment.LEFT
    private var depthEnabled = false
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
        notifyFocusChanged(previous, index)
        return true
    }

    fun setPreviewIndex(index: Int) {
        if (index == previewIndex) return
        val previous = previewIndex
        previewIndex = index
        notifyFocusChanged(previous, index)
        if (depthEnabled && (previous < 0 || index < 0)) notifyFocusChanged(activeIndex, -1)
    }

    private fun notifyFocusChanged(previous: Int, next: Int) {
        // Only the two rows on either side change scale. Keep long seeks independent of song length.
        val radius = if (depthEnabled) 2 else 0
        for (center in intArrayOf(previous, next)) {
            if (center !in lines.indices) continue
            val first = maxOf(0, center - radius)
            val last = minOf(lines.lastIndex, center + radius)
            notifyItemRangeChanged(first, last - first + 1, PAYLOAD_STATE)
        }
    }

    fun updateVerbatimPosition(positionMs: Long, recyclerView: RecyclerView? = null) {
        currentPositionMs = positionMs
        val targetIndex = activeIndex
        if (targetIndex !in lines.indices) return
        val holder = recyclerView?.findViewHolderForAdapterPosition(targetIndex) as? LyricViewHolder
        holder?.updateProgressOnly(positionMs)
    }

    fun updateDisplayOptions(
        fontSize: LyricFontSize,
        alignment: LyricAlignment,
        showTranslation: Boolean,
        depthEnabled: Boolean
    ) {
        val changed = this.fontSize != fontSize ||
            this.alignment != alignment ||
            this.showTranslation != showTranslation || this.depthEnabled != depthEnabled
        if (!changed) return
        this.fontSize = fontSize
        this.alignment = alignment
        this.showTranslation = showTranslation
        this.depthEnabled = depthEnabled
        if (lines.isNotEmpty()) {
            notifyItemRangeChanged(0, lines.size)
        }
    }

    fun refreshTypography() {
        if (lines.isNotEmpty()) {
            notifyDataSetChanged()
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): LyricViewHolder {
        val binding = ItemLyricLineBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return LyricViewHolder(binding)
    }

    override fun onBindViewHolder(holder: LyricViewHolder, position: Int) {
        holder.bind(
            line = lines[position],
            position = position,
            isActive = position == activeIndex,
            isPreview = position == previewIndex,
            animateTransition = false
        )
    }

    override fun onBindViewHolder(holder: LyricViewHolder, position: Int, payloads: MutableList<Any>) {
        val animate = payloads.any { it == PAYLOAD_STATE }
        holder.bind(
            line = lines[position],
            position = position,
            isActive = position == activeIndex,
            isPreview = position == previewIndex,
            animateTransition = animate
        )
    }

    override fun getItemCount(): Int = lines.size

    inner class LyricViewHolder(
        private val binding: ItemLyricLineBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        private var boundLine: LyricLine? = null

        init {
            CairnTypography.markRole(binding.lyricSpeaker, CairnTypography.Role.SANS_MEDIUM)
            CairnTypography.markRole(binding.lyricTranslation, CairnTypography.Role.SANS_REGULAR)
            binding.root.setOnClickListener {
                boundLine?.let(onLineClick)
            }
            binding.root.setOnLongClickListener {
                boundLine?.let(onLineLongClick)
                true
            }
        }

        fun updateProgressOnly(positionMs: Long) {
            binding.lyricText.updateVerbatimPosition(positionMs)
        }

        fun bind(
            line: LyricLine,
            position: Int,
            isActive: Boolean,
            isPreview: Boolean,
            animateTransition: Boolean
        ) {
            boundLine = line
            val ctx = binding.root.context
            val textGravity = if (alignment == LyricAlignment.CENTER) {
                Gravity.CENTER_HORIZONTAL
            } else {
                Gravity.START
            }

            val activeColor = CairnTheme.color(ctx, R.color.cairn_text_primary)
            val baseSecondary = CairnTheme.color(ctx, R.color.cairn_text_secondary)
            val focus = if (previewIndex >= 0) previewIndex else activeIndex
            val distance = if (depthEnabled && focus >= 0) kotlin.math.abs(position - focus) else Int.MAX_VALUE
            val proximity = when (distance) {
                1 -> 0.48f
                2 -> 0.24f
                else -> 0f
            }
            val inactiveColor = ColorUtils.blendARGB(baseSecondary, activeColor, proximity)
            val previewColor = CairnTheme.color(ctx, R.color.cairn_secondary_text)
            val inactiveScaleRatio = (fontSize.inactiveSp / fontSize.activeSp).coerceIn(0.68f, 0.92f)

            val speaker = if (line.isInterlude) null else line.speaker?.takeIf { it.isNotBlank() }
            if (speaker != null) {
                binding.lyricSpeaker.visibility = View.VISIBLE
                binding.lyricSpeaker.typeface = CairnTypography.sansMedium(ctx)
                binding.lyricSpeaker.gravity = textGravity
                binding.lyricSpeaker.text = speaker
                binding.lyricSpeaker.setTextColor(baseSecondary)
                binding.lyricSpeaker.alpha = 1f
            } else {
                binding.lyricSpeaker.visibility = View.GONE
            }

            binding.lyricText.bindStyle(
                lineText = line.text,
                lineWords = line.words,
                isActive = isActive,
                isPreview = isPreview,
                animateTransition = animateTransition,
                targetActiveColor = activeColor,
                targetInactiveColor = if (line.isInterlude) Color.TRANSPARENT else inactiveColor,
                targetPreviewColor = previewColor,
                layoutTextSizeSp = fontSize.activeSp,
                inactiveScaleRatio = inactiveScaleRatio + (1f - inactiveScaleRatio) * proximity,
                textGravity = textGravity,
                isInterlude = line.isInterlude
            )
            if (isActive) {
                binding.lyricText.updateVerbatimPosition(currentPositionMs)
            }

            val translation = if (line.isInterlude) null else line.translation?.takeIf { it.isNotBlank() }
            if (showTranslation && translation != null) {
                binding.lyricTranslation.visibility = View.VISIBLE
                binding.lyricTranslation.typeface = CairnTypography.sansRegular(ctx)
                binding.lyricTranslation.gravity = textGravity
                binding.lyricTranslation.text = translation
                binding.lyricTranslation.textSize = fontSize.translationSp
                binding.lyricTranslation.setTextColor(
                    if (isActive) {
                        ColorUtils.setAlphaComponent(activeColor, (255 * 0.86f).toInt())
                    } else {
                        baseSecondary
                    }
                )
                binding.lyricTranslation.alpha = 1f
            } else {
                binding.lyricTranslation.visibility = View.GONE
            }
        }
    }

    companion object {
        private const val PAYLOAD_STATE = "lyric_state"
    }
}
