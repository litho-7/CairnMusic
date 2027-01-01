package com.litho.cairn.ui.player

import android.graphics.Color
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.graphics.ColorUtils
import androidx.recyclerview.widget.RecyclerView
import com.litho.cairn.R
import com.litho.cairn.databinding.ItemLyricLineBinding
import com.litho.cairn.lyrics.LyricLine
import com.litho.cairn.player.LyricAlignment
import com.litho.cairn.player.LyricFontSize
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnTypography

class LyricsAdapter(
    private val onLineClick: (LyricLine) -> Unit,
    private val onLineLongClick: (LyricLine) -> Unit
) : RecyclerView.Adapter<LyricsAdapter.LyricViewHolder>() {

    private var lines: List<LyricLine> = emptyList()
    private var activeIndex: Int = -1
    private var previousActiveIndex: Int = -1
    private var previewIndex: Int = -1
    private var isManualScrolling: Boolean = false
    private var currentPositionMs: Long = 0L
    private var fontSize: LyricFontSize = LyricFontSize.MEDIUM
    private var alignment: LyricAlignment = LyricAlignment.LEFT
    private var depthEnabled = false
    private var karaokeLiftEnabled = true
    private var verbatimGradientEnabled = true
    private var showTranslation: Boolean = true

    fun submitLyrics(newLines: List<LyricLine>) {
        lines = newLines
        activeIndex = -1
        previousActiveIndex = -1
        previewIndex = -1
        isManualScrolling = false
        notifyDataSetChanged()
    }

    fun getLineAt(position: Int): LyricLine? = lines.getOrNull(position)

    fun setActiveIndex(index: Int): Boolean {
        if (index == activeIndex) return false
        val previous = activeIndex
        previousActiveIndex = previous
        activeIndex = index
        notifyFocusChanged(previous, index)
        return true
    }

    fun setPreviewIndex(index: Int) {
        if (index == previewIndex) return
        val previous = previewIndex
        previewIndex = index
        notifyFocusChanged(previous, index)
    }

    fun setManualScrolling(scrolling: Boolean) {
        if (isManualScrolling == scrolling) return
        isManualScrolling = scrolling
        if (lines.isNotEmpty()) {
            notifyItemRangeChanged(0, lines.size, PAYLOAD_STATE)
        }
    }

    private fun notifyFocusChanged(previous: Int, next: Int) {
        val radius = if (depthEnabled && !isManualScrolling) DEPTH_NOTIFY_RADIUS else 0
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
        if (targetIndex in lines.indices) {
            val holder = recyclerView?.findViewHolderForAdapterPosition(targetIndex) as? LyricViewHolder
            holder?.updateProgressOnly(positionMs)
        }
        val prevIndex = previousActiveIndex
        if (prevIndex != targetIndex && prevIndex in lines.indices) {
            val prevHolder = recyclerView?.findViewHolderForAdapterPosition(prevIndex) as? LyricViewHolder
            if (prevHolder?.isExitAnimating == true) {
                prevHolder.updateProgressOnly(positionMs)
            }
        }
    }

    fun updateDisplayOptions(
        fontSize: LyricFontSize,
        alignment: LyricAlignment,
        showTranslation: Boolean,
        depthEnabled: Boolean,
        karaokeLiftEnabled: Boolean,
        verbatimGradientEnabled: Boolean
    ) {
        val changed = this.fontSize != fontSize ||
            this.alignment != alignment ||
            this.showTranslation != showTranslation ||
            this.depthEnabled != depthEnabled ||
            this.karaokeLiftEnabled != karaokeLiftEnabled ||
            this.verbatimGradientEnabled != verbatimGradientEnabled
        if (!changed) return
        this.fontSize = fontSize
        this.alignment = alignment
        this.showTranslation = showTranslation
        this.depthEnabled = depthEnabled
        this.karaokeLiftEnabled = karaokeLiftEnabled
        this.verbatimGradientEnabled = verbatimGradientEnabled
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

    override fun onViewRecycled(holder: LyricViewHolder) {
        holder.clearAnimations()
        super.onViewRecycled(holder)
    }

    override fun getItemCount(): Int = lines.size

    inner class LyricViewHolder(
        private val binding: ItemLyricLineBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        private var boundLine: LyricLine? = null

        val isExitAnimating: Boolean
            get() = binding.lyricText.isExitAnimating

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

        fun clearAnimations() {
            binding.lyricText.cancelAnimations()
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
            val previewColor = CairnTheme.color(ctx, R.color.cairn_secondary_text)
            val isDarkSurface = ColorUtils.calculateLuminance(activeColor) > 0.45
            val baseInactiveScale = (fontSize.inactiveSp / fontSize.activeSp).coerceIn(0.68f, 0.92f)

            val depthState = KaraokeLyricMath.computeDepthState(
                position = position,
                activeIndex = activeIndex,
                previewIndex = previewIndex,
                depthEnabled = depthEnabled,
                isManualScrolling = isManualScrolling,
                isDarkSurface = isDarkSurface,
                inactiveScaleRatio = baseInactiveScale
            )

            val activeAlpha = Color.alpha(activeColor)
            val inactiveColor = ColorUtils.setAlphaComponent(
                activeColor,
                (activeAlpha * depthState.alpha).toInt().coerceIn(0, 255)
            )
            val activeUnlitColor = ColorUtils.setAlphaComponent(
                activeColor,
                (activeAlpha * KaraokeLyricMath.activeUnlitAlpha(isDarkSurface)).toInt().coerceIn(0, 255)
            )
            val translationColor = ColorUtils.setAlphaComponent(
                activeColor,
                (activeAlpha * depthState.translationAlpha).toInt().coerceIn(0, 255)
            )

            val speaker = if (line.isInterlude) null else line.speaker?.takeIf { it.isNotBlank() }
            if (speaker != null) {
                binding.lyricSpeaker.visibility = View.VISIBLE
                binding.lyricSpeaker.typeface = CairnTypography.sansMedium(ctx)
                binding.lyricSpeaker.gravity = textGravity
                binding.lyricSpeaker.text = speaker
                binding.lyricSpeaker.setTextColor(translationColor)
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
                inactiveScaleRatio = depthState.scale,
                textGravity = textGravity,
                isInterlude = line.isInterlude,
                targetActiveUnlitColor = activeUnlitColor,
                enableKaraokeLift = karaokeLiftEnabled,
                enableVerbatimGradient = verbatimGradientEnabled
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
                binding.lyricTranslation.setTextColor(translationColor)
                binding.lyricTranslation.alpha = 1f
            } else {
                binding.lyricTranslation.visibility = View.GONE
            }
        }
    }

    companion object {
        private const val PAYLOAD_STATE = "lyric_state"
        private const val DEPTH_NOTIFY_RADIUS = 6
    }
}
