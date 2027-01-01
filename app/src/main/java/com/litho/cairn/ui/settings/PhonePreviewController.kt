package com.litho.cairn.ui.settings

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.core.graphics.ColorUtils
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import com.litho.cairn.R
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.databinding.ActivityPersonalizeSettingsBinding
import com.litho.cairn.player.LyricAlignment
import com.litho.cairn.player.LyricFontSize
import com.litho.cairn.theme.CairnPalette
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnTypography
import com.litho.cairn.theme.Role
import com.litho.cairn.ui.common.CairnMotion

/**
 * Drives the non-interactive sticky phone wireframe preview inside [PersonalizeSettingsActivity]:
 * - Uses clean neutral wireframe placeholder bars instead of real track/lyric data.
 * - Replicates Cairn's modal Player slide-up/down and Cover <-> Lyrics transitions on tab changes.
 * - Keeps full-phone overview for global theme/background changes, and briefly zooms into small
 *   localized controls before smoothly returning to overview.
 */
internal class PhonePreviewController(
    private val activity: PersonalizeSettingsActivity,
    private val binding: ActivityPersonalizeSettingsBinding,
    private val locator: CairnServiceLocator
) {
    enum class Mode { HOME, PLAYER_COVER, PLAYER_LYRICS }

    enum class FocusTarget(
        val focusXdp: Float,
        val focusYdp: Float,
        val zoom: Float,
        val autoReset: Boolean
    ) {
        OVERVIEW(180f, 320f, 1.0f, autoReset = false),
        PLAYER_WAVEFORM(180f, 580f, 1.9f, autoReset = true),
        PLAYER_PULL(180f, 40f, 2.2f, autoReset = true),
        PLAYER_COMPACT(180f, 570f, 1.65f, autoReset = true),
        LYRIC_STYLE(180f, 270f, 1.55f, autoReset = true),
        LYRIC_STATUS_BAR(180f, 14f, 2.4f, autoReset = true)
    }

    private val handler = Handler(Looper.getMainLooper())
    private val resetFocusRunnable = Runnable {
        applyFocus(FocusTarget.OVERVIEW, animate = true)
    }
    private val morphInterpolator = FastOutSlowInInterpolator()

    private var activeMode: Mode = Mode.HOME
    private var playerTransitionGen = 0
    private var lyricsTransitionGen = 0
    private var waveformAllowedByLifecycle = false

    private val home get() = binding.screenHome
    private val player get() = binding.screenPlayer
    private val virtualHeightPx: Float
        get() = PhoneViewportFrameLayout.VIRTUAL_HEIGHT_DP * activity.resources.displayMetrics.density

    fun init() {
        markSkipRetintRecursive(binding.phoneViewport)
        CairnTypography.markRole(home.phoneHomeToolbarTitle, CairnTypography.Role.SERIF_DISPLAY)
        renderTheme()
        renderPlayerAndLyrics()
        setModeImmediate(Mode.HOME)
    }

    fun onTabChanged(tabIndex: Int, animate: Boolean = true) {
        val target = when (tabIndex) {
            PersonalizeSettingsActivity.TAB_PLAYER -> Mode.PLAYER_COVER
            PersonalizeSettingsActivity.TAB_LYRICS -> Mode.PLAYER_LYRICS
            else -> Mode.HOME
        }
        cancelScheduledReset()
        binding.phoneViewport.applyCamera(180f, 320f, 1.0f, animate = animate)
        if (!animate) {
            setModeImmediate(target)
        } else {
            transitionToMode(target)
        }
    }

    fun focusTemporarily(target: FocusTarget, modeOverride: Mode? = null) {
        if (modeOverride != null && activeMode != modeOverride) {
            transitionToMode(modeOverride)
        }
        cancelScheduledReset()
        applyFocus(target, animate = true)
        if (target.autoReset) {
            handler.postDelayed(resetFocusRunnable, 1900L)
        }
    }

    fun resetToOverview() {
        cancelScheduledReset()
        applyFocus(FocusTarget.OVERVIEW, animate = true)
    }

    fun onThemeChanged() {
        renderTheme()
        renderPlayerAndLyrics()
    }

    fun onTypographyChanged() {
        CairnTypography.applyToHierarchy(binding.phoneViewport)
    }

    fun onPlayerOrLyricChanged() {
        renderPlayerAndLyrics()
    }

    fun setAnimationsAllowed(allowed: Boolean) {
        waveformAllowedByLifecycle = allowed
        updateWaveformAnimation()
    }

    fun release() {
        cancelScheduledReset()
        waveformAllowedByLifecycle = false
        player.phonePlayerRoot.animate().cancel()
        binding.phonePlayerScrim.animate().cancel()
        player.phoneCoverPanel.animate().cancel()
        player.phoneLyricsPanel.animate().cancel()
        player.phoneHeaderCoverLabel.animate().cancel()
        player.phoneHeaderLyrics.animate().cancel()
        player.phonePlayerWaveform.setAnimating(false)
    }

    private fun cancelScheduledReset() {
        handler.removeCallbacks(resetFocusRunnable)
    }

    private fun applyFocus(target: FocusTarget, animate: Boolean) {
        binding.phoneViewport.applyCamera(target.focusXdp, target.focusYdp, target.zoom, animate)
    }

    private fun setModeImmediate(target: Mode) {
        activeMode = target
        player.phonePlayerRoot.animate().cancel()
        binding.phonePlayerScrim.animate().cancel()
        val showPlayer = target != Mode.HOME
        if (showPlayer) {
            player.phonePlayerRoot.visibility = View.VISIBLE
            player.phonePlayerRoot.translationY = 0f
            binding.phonePlayerScrim.alpha = 0.28f
            setLyricsModeImmediate(target == Mode.PLAYER_LYRICS)
        } else {
            player.phonePlayerRoot.visibility = View.GONE
            player.phonePlayerRoot.translationY = virtualHeightPx
            binding.phonePlayerScrim.alpha = 0f
            setLyricsModeImmediate(false)
        }
        updateWaveformAnimation()
    }

    private fun transitionToMode(target: Mode) {
        val prev = activeMode
        if (prev == target) return
        activeMode = target

        val wasHome = prev == Mode.HOME
        val nowHome = target == Mode.HOME

        if (wasHome && !nowHome) {
            // Slide Player modal UP from bottom (matching real MiniPlayer -> PlayerActivity launch).
            setLyricsModeImmediate(target == Mode.PLAYER_LYRICS)
            val gen = ++playerTransitionGen
            player.phonePlayerRoot.animate().cancel()
            binding.phonePlayerScrim.animate().cancel()

            player.phonePlayerRoot.visibility = View.VISIBLE
            player.phonePlayerRoot.translationY = virtualHeightPx
            binding.phonePlayerScrim.alpha = 0f

            player.phonePlayerRoot.animate()
                .translationY(0f)
                .setDuration(CairnMotion.DURATION_PLAYER_ENTER)
                .setInterpolator(CairnMotion.pageInterpolator)
                .start()
            binding.phonePlayerScrim.animate()
                .alpha(0.28f)
                .setDuration(CairnMotion.DURATION_PLAYER_ENTER)
                .setInterpolator(CairnMotion.pageInterpolator)
                .withEndAction {
                    if (gen == playerTransitionGen && activeMode == Mode.HOME) {
                        player.phonePlayerRoot.visibility = View.GONE
                    }
                }
                .start()
            updateWaveformAnimation()
        } else if (!wasHome && nowHome) {
            // Slide Player modal DOWN off bottom (matching real PlayerActivity collapse).
            val gen = ++playerTransitionGen
            player.phonePlayerRoot.animate().cancel()
            binding.phonePlayerScrim.animate().cancel()

            player.phonePlayerRoot.visibility = View.VISIBLE
            player.phonePlayerRoot.animate()
                .translationY(virtualHeightPx)
                .setDuration(CairnMotion.DURATION_PLAYER_EXIT)
                .setInterpolator(CairnMotion.playerExitInterpolator)
                .withEndAction {
                    if (gen == playerTransitionGen && activeMode == Mode.HOME) {
                        player.phonePlayerRoot.visibility = View.GONE
                    }
                }
                .start()
            binding.phonePlayerScrim.animate()
                .alpha(0f)
                .setDuration(CairnMotion.DURATION_PLAYER_EXIT)
                .setInterpolator(CairnMotion.playerExitInterpolator)
                .start()
            updateWaveformAnimation()
        } else {
            // Morph Cover <-> Lyrics inside the already open Player modal.
            animateLyricsMode(target == Mode.PLAYER_LYRICS)
        }
    }

    private fun setLyricsModeImmediate(showingLyrics: Boolean) {
        player.phoneCoverPanel.animate().cancel()
        player.phoneLyricsPanel.animate().cancel()
        player.phoneHeaderCoverLabel.animate().cancel()
        player.phoneHeaderLyrics.animate().cancel()

        player.phoneCoverPanel.visibility = if (showingLyrics) View.GONE else View.VISIBLE
        player.phoneCoverPanel.alpha = if (showingLyrics) 0f else 1f
        player.phoneCoverPanel.translationY = 0f

        player.phoneLyricsPanel.visibility = if (showingLyrics) View.VISIBLE else View.GONE
        player.phoneLyricsPanel.alpha = if (showingLyrics) 1f else 0f
        player.phoneLyricsPanel.translationY = 0f

        player.phoneHeaderCoverLabel.visibility = if (showingLyrics) View.GONE else View.VISIBLE
        player.phoneHeaderCoverLabel.alpha = if (showingLyrics) 0f else 1f

        player.phoneHeaderLyrics.visibility = if (showingLyrics) View.VISIBLE else View.GONE
        player.phoneHeaderLyrics.alpha = if (showingLyrics) 1f else 0f
        player.phoneHeaderLyrics.translationY = 0f
    }

    private fun animateLyricsMode(showingLyrics: Boolean) {
        val gen = ++lyricsTransitionGen
        val density = activity.resources.displayMetrics.density
        val slideOffset = 20f * density
        val duration = 260L

        player.phoneCoverPanel.animate().cancel()
        player.phoneLyricsPanel.animate().cancel()
        player.phoneHeaderCoverLabel.animate().cancel()
        player.phoneHeaderLyrics.animate().cancel()

        if (showingLyrics) {
            player.phoneLyricsPanel.visibility = View.VISIBLE
            player.phoneLyricsPanel.alpha = 0f
            player.phoneLyricsPanel.translationY = slideOffset
            player.phoneLyricsPanel.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(duration)
                .setInterpolator(morphInterpolator)
                .start()

            player.phoneCoverPanel.animate()
                .alpha(0f)
                .translationY(-slideOffset)
                .setDuration(duration)
                .setInterpolator(morphInterpolator)
                .withEndAction {
                    if (gen == lyricsTransitionGen && activeMode == Mode.PLAYER_LYRICS) {
                        player.phoneCoverPanel.visibility = View.GONE
                    }
                }
                .start()

            player.phoneHeaderLyrics.visibility = View.VISIBLE
            player.phoneHeaderLyrics.alpha = 0f
            player.phoneHeaderLyrics.translationY = 12f * density
            player.phoneHeaderLyrics.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(duration)
                .setInterpolator(morphInterpolator)
                .start()

            player.phoneHeaderCoverLabel.animate()
                .alpha(0f)
                .setDuration(180L)
                .withEndAction {
                    if (gen == lyricsTransitionGen && activeMode == Mode.PLAYER_LYRICS) {
                        player.phoneHeaderCoverLabel.visibility = View.GONE
                    }
                }
                .start()
        } else {
            player.phoneCoverPanel.visibility = View.VISIBLE
            player.phoneCoverPanel.alpha = 0f
            player.phoneCoverPanel.translationY = -slideOffset
            player.phoneCoverPanel.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(duration)
                .setInterpolator(morphInterpolator)
                .start()

            player.phoneLyricsPanel.animate()
                .alpha(0f)
                .translationY(slideOffset)
                .setDuration(duration)
                .setInterpolator(morphInterpolator)
                .withEndAction {
                    if (gen == lyricsTransitionGen && activeMode == Mode.PLAYER_COVER) {
                        player.phoneLyricsPanel.visibility = View.GONE
                    }
                }
                .start()

            player.phoneHeaderCoverLabel.visibility = View.VISIBLE
            player.phoneHeaderCoverLabel.alpha = 0f
            player.phoneHeaderCoverLabel.animate()
                .alpha(1f)
                .setDuration(duration)
                .setInterpolator(morphInterpolator)
                .start()

            player.phoneHeaderLyrics.animate()
                .alpha(0f)
                .translationY(12f * density)
                .setDuration(180L)
                .withEndAction {
                    if (gen == lyricsTransitionGen && activeMode == Mode.PLAYER_COVER) {
                        player.phoneHeaderLyrics.visibility = View.GONE
                    }
                }
                .start()
        }
        updateWaveformAnimation()
    }

    private fun renderTheme() {
        val palette = CairnTheme.palette(activity)
        val bg = palette[Role.BACKGROUND]
        val surface = palette[Role.SURFACE_ELEVATED]
        val primary = palette[Role.PRIMARY]
        val secondary = palette[Role.SECONDARY]
        val secondaryText = palette[Role.SECONDARY_TEXT]
        val textPrimary = palette[Role.TEXT_PRIMARY]
        val textSecondary = palette[Role.TEXT_SECONDARY]
        val divider = palette[Role.DIVIDER]

        val (barStrong, barSoft, coverBlock) = placeholderColors(bg, textSecondary, divider)

        home.phoneHomeRoot.setBackgroundColor(bg)
        home.phoneHomeStatusBar.setBackgroundColor(surface)
        home.phoneHomeClockBar.background = rounded(barStrong, 3f)
        home.phoneHomeSignalBar.background = rounded(barSoft, 3f)
        home.phoneHomeToolbar.setBackgroundColor(surface)
        home.phoneHomeToolbarTitle.setTextColor(textPrimary)
        home.phoneHomeTimerIcon.setColorFilter(textPrimary)
        home.phoneHomeSearchIcon.setColorFilter(textPrimary)

        home.phoneHomeGreetingBar.background = rounded(barStrong, 4f)
        home.phoneHomeBtnFavorites.background = outlined(divider, 4f)
        home.phoneHomeFavIcon.setColorFilter(palette[Role.FAVORITE_ACTIVE])
        home.phoneHomeFavLabelBar.background = rounded(barStrong, 3f)

        home.phoneHomeBtnShuffle.background = outlined(divider, 4f)
        home.phoneHomeShuffleIcon.setColorFilter(primary)
        home.phoneHomeShuffleLabelBar.background = rounded(barStrong, 3f)

        home.phoneHomeSectionBar.background = rounded(barStrong, 3f)
        home.phoneHomeRefreshBar.background = rounded(secondaryText, 3f)

        listOf(
            Triple(home.phoneHomeCover1, home.phoneHomeTitle1, home.phoneHomeArtist1),
            Triple(home.phoneHomeCover2, home.phoneHomeTitle2, home.phoneHomeArtist2),
            Triple(home.phoneHomeCover3, home.phoneHomeTitle3, home.phoneHomeArtist3),
            Triple(home.phoneHomeCover4, home.phoneHomeTitle4, home.phoneHomeArtist4)
        ).forEach { (cov, title, artist) ->
            cov.background = rounded(coverBlock, 4f)
            title.background = rounded(barStrong, 3f)
            artist.background = rounded(barSoft, 3f)
        }
        listOf(home.phoneHomeMore1, home.phoneHomeMore2, home.phoneHomeMore3, home.phoneHomeMore4).forEach {
            it.setColorFilter(textSecondary)
        }

        home.phoneHomeMiniPlayer.setBackgroundColor(surface)
        home.phoneHomeMiniCover.background = rounded(coverBlock, 4f)
        home.phoneHomeMiniTitle.background = rounded(barStrong, 3f)
        home.phoneHomeMiniArtist.background = rounded(barSoft, 3f)
        home.phoneHomeMiniPlay.setColorFilter(textPrimary)
        home.phoneHomeMiniNext.setColorFilter(textPrimary)
        home.phoneHomeMiniProgress.setBackgroundColor(secondary)
        home.phoneHomeBottomDivider.setBackgroundColor(divider)

        home.phoneHomeBottomNav.setBackgroundColor(surface)
        home.phoneNavHomeIcon.setColorFilter(secondaryText)
        home.phoneNavHomeText.setTextColor(secondaryText)
        home.phoneNavLibraryIcon.setColorFilter(textSecondary)
        home.phoneNavLibraryText.setTextColor(textSecondary)
        home.phoneNavMeIcon.setColorFilter(textSecondary)
        home.phoneNavMeText.setTextColor(textSecondary)
    }

    private fun renderPlayerAndLyrics() {
        val prefs = locator.playerPreferences
        val palette: CairnPalette = CairnTheme.palette(activity)
        val bg = palette[Role.BACKGROUND]
        val primary = palette[Role.PRIMARY]
        val secondary = palette[Role.SECONDARY]
        val onSecondary = palette[Role.ON_SECONDARY]
        val textPrimary = palette[Role.TEXT_PRIMARY]
        val textSecondary = palette[Role.TEXT_SECONDARY]
        val divider = palette[Role.DIVIDER]

        val (barStrong, barSoft, coverBlock) = placeholderColors(bg, textSecondary, divider)

        val dynamicBgOn = prefs.dynamicBackground.value
        val pullOn = prefs.pullToDismissEnabled.value
        val compactOn = prefs.lyricsCompactControls.value
        val fontSize = prefs.lyricFontSize.value
        val align = prefs.lyricAlignment.value
        val showTrans = prefs.showTranslation.value
        val statusLyricOn = locator.statusBarLyricController.isEnabled

        player.phonePlayerBackdrop.setBackgroundColor(bg)
        val topTint = blendColor(bg, secondary, 0.34f)
        val bottomTint = blendColor(bg, secondary, 0.08f)
        player.phonePlayerDynamicBg.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(topTint, bottomTint)
        )
        player.phonePlayerDynamicBg.animate().alpha(if (dynamicBgOn) 1f else 0f).setDuration(180L).start()
        player.phonePlayerPullHandle.animate().alpha(if (pullOn) 0.9f else 0f).setDuration(160L).start()

        player.phonePlayerClockBar.background = rounded(barStrong, 3f)
        player.phonePlayerSignalBar.background = rounded(barSoft, 3f)
        player.phonePlayerStatusTicker.visibility = if (statusLyricOn) View.VISIBLE else View.GONE
        player.phonePlayerStatusSpacer.visibility = if (statusLyricOn) View.GONE else View.VISIBLE
        player.phonePlayerStatusTickerIcon.setColorFilter(primary)
        player.phonePlayerStatusTickerBar.background = rounded(primary, 3f)

        player.phonePlayerCollapseIcon.setColorFilter(textPrimary)
        player.phoneHeaderCoverLabel.setTextColor(textSecondary)
        player.phoneHeaderMiniCover.background = rounded(coverBlock, 4f)
        player.phoneHeaderTitleBar.background = rounded(barStrong, 3f)
        player.phoneHeaderArtistBar.background = rounded(barSoft, 3f)

        player.phoneBigCover.background = rounded(coverBlock, 8f)
        player.phoneMetaTitleBar.background = rounded(barStrong, 4f)
        player.phoneMetaArtistBar.background = rounded(barSoft, 3f)
        player.phoneMetaFavIcon.setColorFilter(textSecondary)
        player.phoneMetaLyricsIcon.setColorFilter(textSecondary)

        val density = activity.resources.displayMetrics.density
        val activeHeightDp = when (fontSize) {
            LyricFontSize.SMALL -> 12f
            LyricFontSize.MEDIUM -> 16f
            LyricFontSize.LARGE -> 20f
        }
        val inactiveHeightDp = when (fontSize) {
            LyricFontSize.SMALL -> 8f
            LyricFontSize.MEDIUM -> 10f
            LyricFontSize.LARGE -> 12f
        }
        val gravity = if (align == LyricAlignment.CENTER) Gravity.CENTER_HORIZONTAL else Gravity.START
        player.phoneLyricsLinesArea.gravity = Gravity.CENTER_VERTICAL or gravity

        val depth = prefs.lyricDepth.value
        val karaokeLift = prefs.lyricKaraokeLift.value
        val verbatimGradient = prefs.lyricVerbatimGradient.value
        val nearHeight = if (depth) inactiveHeightDp * 0.94f else inactiveHeightDp
        val farHeight = if (depth) inactiveHeightDp * 0.82f else inactiveHeightDp
        setBarHeight(player.phoneLyricBarPrev2, farHeight, density)
        setBarHeight(player.phoneLyricBarPrev1, nearHeight, density)
        setBarHeight(player.phoneLyricBarActive, activeHeightDp, density)
        setBarHeight(player.phoneLyricBarTrans, (inactiveHeightDp * 0.85f), density)
        setBarHeight(player.phoneLyricBarNext1, nearHeight, density)
        setBarHeight(player.phoneLyricBarNext2, farHeight, density)

        player.phoneLyricBarPrev2.background = rounded(barSoft, 4f)
        player.phoneLyricBarPrev1.background = rounded(barSoft, 4f)
        player.phoneLyricBarActive.background = if (verbatimGradient) {
            GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(
                    primary,
                    primary,
                    ColorUtils.setAlphaComponent(primary, (255 * 0.42f).toInt())
                )
            ).apply { cornerRadius = 4f * density }
        } else {
            rounded(primary, 4f)
        }
        player.phoneLyricBarActive.translationY = if (karaokeLift) -2f * density else 0f
        player.phoneLyricBarTrans.background = rounded(barStrong, 3f)
        player.phoneLyricBarTrans.visibility = if (showTrans) View.VISIBLE else View.GONE
        player.phoneLyricBarNext1.background = rounded(barSoft, 4f)
        player.phoneLyricBarNext2.background = rounded(barSoft, 4f)

        player.phoneLyricBarActive.alpha = 1f
        player.phoneLyricBarTrans.alpha = 0.85f
        player.phoneLyricBarPrev1.alpha = if (depth) 0.56f else 0.72f
        player.phoneLyricBarNext1.alpha = if (depth) 0.64f else 0.72f
        player.phoneLyricBarPrev2.alpha = if (depth) 0.28f else 0.72f
        player.phoneLyricBarNext2.alpha = if (depth) 0.34f else 0.72f

        player.phoneLyricExpandIcon.setImageResource(
            if (compactOn) R.drawable.ic_unfold_more else R.drawable.ic_unfold_less
        )
        player.phoneLyricExpandIcon.setColorFilter(textSecondary)
        player.phoneLyricMoreIcon.setColorFilter(textSecondary)

        player.phoneSeekTrackBg.background = rounded(divider, 2f)
        player.phoneSeekTrackActive.background = rounded(secondary, 2f)
        player.phoneSeekThumb.background = circle(secondary)
        player.phoneTimeStartBar.background = rounded(barSoft, 3f)
        player.phoneTimeEndBar.background = rounded(barSoft, 3f)

        player.phoneBtnPlayMode.setColorFilter(textSecondary)
        player.phoneBtnPrev.setColorFilter(textPrimary)
        player.phoneFabPlayPause.background = circle(secondary)
        player.phoneFabPlayIcon.setColorFilter(onSecondary)
        player.phoneBtnNext.setColorFilter(textPrimary)
        player.phoneBtnQueue.setColorFilter(textSecondary)

        player.phoneActionDevice.setColorFilter(textSecondary)
        player.phoneActionInfo.setColorFilter(textSecondary)
        player.phoneActionTimer.setColorFilter(textSecondary)
        player.phoneActionMore.setColorFilter(textSecondary)

        val compactLyrics = activeMode == Mode.PLAYER_LYRICS && compactOn
        player.phoneSeekSection.visibility = if (compactLyrics) View.GONE else View.VISIBLE
        player.phoneBottomActionBar.visibility = if (compactLyrics) View.GONE else View.VISIBLE
        player.phoneTransportSection.visibility = if (compactLyrics) View.GONE else View.VISIBLE

        player.phonePlayerWaveform.setBarColor(if (dynamicBgOn) secondary else primary)
        updateWaveformAnimation()
    }

    private fun updateWaveformAnimation() {
        val inLyrics = activeMode == Mode.PLAYER_LYRICS
        val inPlayer = activeMode != Mode.HOME
        val visible = inPlayer && locator.playerPreferences.waveformDisplayMode.value.isVisibleIn(inLyrics)
        player.phonePlayerWaveform.visibility = if (visible) View.VISIBLE else View.GONE
        player.phonePlayerWaveform.setAnimating(waveformAllowedByLifecycle && visible)
    }

    private fun setBarHeight(view: View, heightDp: Float, density: Float) {
        val lp = view.layoutParams as? LinearLayout.LayoutParams ?: return
        val h = (heightDp * density).toInt()
        if (lp.height != h) {
            lp.height = h
            view.layoutParams = lp
        }
    }

    private fun markSkipRetintRecursive(view: View) {
        view.setTag(R.id.cairn_theme_skip, true)
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                markSkipRetintRecursive(view.getChildAt(i))
            }
        }
    }

    private fun circle(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    private fun rounded(color: Int, radiusDp: Float): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = radiusDp * activity.resources.displayMetrics.density
        setColor(color)
    }

    private fun outlined(strokeColor: Int, radiusDp: Float): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = radiusDp * activity.resources.displayMetrics.density
        setColor(Color.TRANSPARENT)
        setStroke((activity.resources.displayMetrics.density * 1f).toInt().coerceAtLeast(1), strokeColor)
    }

    private fun placeholderColors(bg: Int, textSecondary: Int, divider: Int): Triple<Int, Int, Int> {
        val isLight = ColorUtils.calculateLuminance(bg) > 0.5
        return if (isLight) {
            Triple(
                blendColor(bg, divider, 0.90f),
                blendColor(bg, divider, 0.50f),
                blendColor(bg, divider, 0.72f)
            )
        } else {
            Triple(
                blendColor(bg, textSecondary, 0.34f),
                blendColor(bg, textSecondary, 0.18f),
                blendColor(bg, textSecondary, 0.22f)
            )
        }
    }

    private fun blendColor(base: Int, overlay: Int, ratio: Float): Int {
        val inv = 1f - ratio
        return Color.rgb(
            (Color.red(base) * inv + Color.red(overlay) * ratio).toInt().coerceIn(0, 255),
            (Color.green(base) * inv + Color.green(overlay) * ratio).toInt().coerceIn(0, 255),
            (Color.blue(base) * inv + Color.blue(overlay) * ratio).toInt().coerceIn(0, 255)
        )
    }
}
