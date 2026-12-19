package com.litho.cairn.ui.player

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.drawable.GradientDrawable
import android.view.View
import androidx.core.graphics.ColorUtils
import com.litho.cairn.R
import com.litho.cairn.artwork.CoverColorExtractor
import com.litho.cairn.databinding.ActivityPlayerBinding
import com.litho.cairn.player.PlayerPreferences
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.ui.common.CairnMotion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Manages cover accent color extraction, ambient gradient background transitions,
 * and waveform bar tinting for [PlayerActivity].
 */
internal class PlayerAmbientController(
    private val context: Context,
    private val binding: ActivityPlayerBinding,
    private val playerPreferences: PlayerPreferences,
    private val scope: CoroutineScope,
    private val currentTrackId: () -> String?
) {

    private var colorExtractionJob: Job? = null
    private var ambientColorAnimator: ValueAnimator? = null
    private var extractedAccentColor: Int? = null
    private var displayedAmbientAccentColor: Int? = null
    private var ambientGradientDrawable: GradientDrawable? = null

    fun clearExtractedAccent() {
        extractedAccentColor = null
    }

    fun extractColorForCover(trackId: String?, bitmap: Bitmap?) {
        CairnTheme.onCoverBitmap(bitmap, trackId = trackId, fromPlayer = true)
        colorExtractionJob?.cancel()
        if (bitmap == null || bitmap.isRecycled) {
            extractedAccentColor = null
            updateAmbientBackground(animate = true)
            return
        }
        val fallback = CairnTheme.color(context, R.color.cairn_primary)
        colorExtractionJob = scope.launch {
            val color = withContext(Dispatchers.Default) {
                CoverColorExtractor.extractAccentColor(bitmap, fallback)
            }
            if (currentTrackId() == trackId) {
                extractedAccentColor = color
                updateAmbientBackground(animate = true)
            }
        }
    }

    fun updateAmbientBackground(animate: Boolean = false) {
        val enabled = playerPreferences.dynamicBackground.value
        val accent = extractedAccentColor
        val themePrimary = CairnTheme.color(context, R.color.cairn_primary)

        if (!enabled || accent == null) {
            ambientColorAnimator?.cancel()
            ambientColorAnimator = null
            displayedAmbientAccentColor = null
            ambientGradientDrawable = null
            binding.waveformView.setBarColor(themePrimary)
            binding.dynamicBackgroundView.background = null
            binding.dynamicBackgroundView.visibility = View.GONE
            return
        }
        binding.waveformView.setBarColor(accent)
        val baseBg = CairnTheme.color(context, R.color.cairn_background)
        val isNight = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

        val previousAccent = displayedAmbientAccentColor
        if (!animate || previousAccent == null || previousAccent == accent || !CairnMotion.areAnimatorsEnabled(context)) {
            ambientColorAnimator?.cancel()
            ambientColorAnimator = null
            applyAmbientGradientAccent(accent, baseBg, isNight)
            return
        }

        ambientColorAnimator?.cancel()
        ambientColorAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = COLOR_TRANSITION_DURATION_MS
            interpolator = CairnMotion.standardInterpolator
            addUpdateListener { anim ->
                val blended = ColorUtils.blendARGB(previousAccent, accent, anim.animatedValue as Float)
                applyAmbientGradientAccent(blended, baseBg, isNight)
            }
            start()
        }
    }

    private fun applyAmbientGradientAccent(
        accentColor: Int,
        baseBackgroundColor: Int,
        isNightMode: Boolean
    ) {
        displayedAmbientAccentColor = accentColor
        val colors = CoverColorExtractor.computeAmbientGradientColors(
            accentColor = accentColor,
            baseBackgroundColor = baseBackgroundColor,
            isNightMode = isNightMode
        )
        val drawable = ambientGradientDrawable?.also { it.colors = colors }
            ?: GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, colors).also {
                ambientGradientDrawable = it
            }
        if (binding.dynamicBackgroundView.background !== drawable) {
            binding.dynamicBackgroundView.background = drawable
        }
        if (binding.dynamicBackgroundView.visibility != View.VISIBLE) {
            binding.dynamicBackgroundView.visibility = View.VISIBLE
        }
    }

    fun cancelAnimator() {
        ambientColorAnimator?.cancel()
        ambientColorAnimator = null
    }

    fun cancel() {
        colorExtractionJob?.cancel()
        colorExtractionJob = null
        cancelAnimator()
    }

    companion object {
        private const val COLOR_TRANSITION_DURATION_MS = 280L
    }
}
