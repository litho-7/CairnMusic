package com.litho.cairn.ui.player

import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Bundle
import android.view.Menu
import android.view.View
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.core.animation.doOnCancel
import androidx.core.animation.doOnEnd
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnPreDraw
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.Player
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.transition.TransitionManager
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import com.litho.cairn.R
import com.litho.cairn.artwork.CoverColorExtractor
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.data.model.MusicPlatform
import com.litho.cairn.databinding.ActivityPlayerBinding
import com.litho.cairn.lyrics.LyricLine
import com.litho.cairn.lyrics.ParsedLyrics
import com.litho.cairn.player.AudioWaveformBus
import com.litho.cairn.player.PlaybackUiState
import com.litho.cairn.ui.common.CairnFeedback
import com.litho.cairn.ui.common.CairnMotion
import com.litho.cairn.ui.common.SleepTimerDialog
import com.litho.cairn.ui.common.TrackActionsHelper
import com.litho.cairn.ui.common.enableSeamlessEdgeToEdge
import com.litho.cairn.ui.common.formatDurationMs
import com.litho.cairn.ui.settings.SettingsActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class PlayerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPlayerBinding
    private lateinit var locator: CairnServiceLocator
    private lateinit var lyricsAdapter: LyricsAdapter

    private var isSeeking = false
    private var showingLyrics = false
    private var isClosing = false
    private var originRect: Rect? = null

    private var heroAnimator: ValueAnimator? = null
    private var backgroundAnimator: ValueAnimator? = null
    private var lyricsToggleAnimator: ValueAnimator? = null
    private var colorExtractionJob: Job? = null
    private var lyricScrollResumeJob: Job? = null

    private var lastLoadedTrackId: String? = null
    private var lastRenderedLyrics: ParsedLyrics? = null
    private var lastFavoriteTrackId: String? = null
    private var lastIsFavorite: Boolean? = null
    private var extractedAccentColor: Int? = null

    private var isUserScrollingLyrics = false
    private var pendingSeekTimestampMs: Long? = null
    private var isWaveformAttached = false

    private val waveformListener = AudioWaveformBus.Listener { levels ->
        binding.waveformView.post {
            if (!isDestroyed && !isFinishing) {
                binding.waveformView.updateLevels(levels)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableSeamlessEdgeToEdge()
        CairnMotion.configureNoSystemClose(this)

        originRect = IntentCompat.getParcelableExtra(intent, CairnMotion.EXTRA_ORIGIN_RECT, Rect::class.java)

        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.playerContentContainer) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        locator = CairnServiceLocator.get(this)
        locator.playbackController.ensureConnected()
        locator.playbackController.ensureLyricsLoaded()

        setupTopBar()
        setupResponsiveCover()
        setupLyricsView()
        setupControls()
        renderPlaybackState(locator.playbackController.state.value)
        applyPreferences(locator.playerPreferences)
        observeState()

        if (savedInstanceState == null) {
            startEnterAnimation()
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (showingLyrics && !isClosing) {
                    toggleLyricsPanel()
                } else {
                    closePlayer()
                }
            }
        })
    }

    override fun onStart() {
        super.onStart()
        syncWaveformObserver()
    }

    override fun onStop() {
        detachWaveformObserver()
        super.onStop()
    }

    private fun setupTopBar() {
        binding.btnCollapsePlayer.setOnClickListener {
            closePlayer()
        }
        binding.headerLyricsMode.setOnClickListener {
            if (!isClosing && showingLyrics) {
                toggleLyricsPanel()
            }
        }
        binding.btnMore.setOnClickListener {
            showMoreMenu()
        }
    }

    private fun setupResponsiveCover() {
        binding.coverFrame.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            val availW = v.width - v.paddingLeft - v.paddingRight
            val availH = v.height - v.paddingTop - v.paddingBottom
            if (availW <= 0 || availH <= 0) return@addOnLayoutChangeListener
            val targetSide = minOf(availW, availH).coerceAtLeast((160 * resources.displayMetrics.density).toInt())
            val lp = binding.coverCard.layoutParams
            if (lp.width != targetSide || lp.height != targetSide) {
                lp.width = targetSide
                lp.height = targetSide
                binding.coverCard.layoutParams = lp
            }
        }
    }

    private fun setupLyricsView() {
        lyricsAdapter = LyricsAdapter(
            onLineClick = { line ->
                val lyrics = locator.playbackController.state.value.lyrics
                if (lyrics.isSynced) {
                    clearManualLyricScroll()
                    locator.playbackController.seekTo(line.timestampMs)
                }
            },
            onLineLongClick = { line ->
                showLyricLineActions(line)
            }
        )
        binding.lyricsRecyclerView.layoutManager = LinearLayoutManager(this)
        binding.lyricsRecyclerView.adapter = lyricsAdapter

        binding.lyricsRecyclerView.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            val halfPad = (v.height / 2 - (28 * resources.displayMetrics.density).toInt())
                .coerceAtLeast((48 * resources.displayMetrics.density).toInt())
            if (v.paddingTop != halfPad || v.paddingBottom != halfPad) {
                v.setPadding(v.paddingLeft, halfPad, v.paddingRight, halfPad)
            }
        }

        binding.lyricsRecyclerView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (!showingLyrics || lastRenderedLyrics?.isSynced != true) return
                when (newState) {
                    RecyclerView.SCROLL_STATE_DRAGGING -> {
                        enterManualLyricScroll()
                        updateCenterSeekPreview()
                    }
                    RecyclerView.SCROLL_STATE_IDLE -> {
                        if (isUserScrollingLyrics) {
                            scheduleManualScrollAutoResume()
                        }
                    }
                }
            }

            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (isUserScrollingLyrics) {
                    updateCenterSeekPreview()
                }
            }
        })

        binding.btnSeekLyricLine.setOnClickListener {
            val targetMs = pendingSeekTimestampMs ?: return@setOnClickListener
            if (lastRenderedLyrics?.isSynced == true) {
                locator.playbackController.seekTo(targetMs)
            }
            clearManualLyricScroll()
        }

        binding.btnToggleTranslation.setOnClickListener {
            val show = locator.playerPreferences.toggleShowTranslation()
            CairnFeedback.show(this, if (show) "已显示歌词译文" else "已隐藏歌词译文")
        }

        binding.btnLyricStyle.setOnClickListener {
            LyricStyleDialog.show(this, locator.playerPreferences)
        }

        binding.coverCard.setOnClickListener { if (!isClosing) toggleLyricsPanel() }
        binding.textCurrentLyricPreview.setOnClickListener { if (!isClosing) toggleLyricsPanel() }
        binding.btnToggleLyrics.setOnClickListener { if (!isClosing) toggleLyricsPanel() }
    }

    private fun enterManualLyricScroll() {
        lyricScrollResumeJob?.cancel()
        if (!isUserScrollingLyrics) {
            isUserScrollingLyrics = true
            CairnMotion.setAlphaVisible(binding.lyricSeekOverlay, visible = true, animate = true)
        }
    }

    private fun scheduleManualScrollAutoResume() {
        lyricScrollResumeJob?.cancel()
        lyricScrollResumeJob = lifecycleScope.launch {
            delay(MANUAL_SCROLL_RESUME_DELAY_MS)
            clearManualLyricScroll()
            val state = locator.playbackController.state.value
            val activeIndex = state.lyrics.findActiveIndex(state.positionMs)
            if (showingLyrics && activeIndex >= 0) {
                CairnMotion.smoothScrollToCenter(binding.lyricsRecyclerView, activeIndex)
            }
        }
    }

    private fun clearManualLyricScroll() {
        lyricScrollResumeJob?.cancel()
        lyricScrollResumeJob = null
        if (isUserScrollingLyrics) {
            isUserScrollingLyrics = false
            pendingSeekTimestampMs = null
            lyricsAdapter.setPreviewIndex(-1)
            CairnMotion.setAlphaVisible(binding.lyricSeekOverlay, visible = false, animate = true)
        }
    }

    private fun updateCenterSeekPreview() {
        val rv = binding.lyricsRecyclerView
        if (rv.childCount == 0) return
        val centerY = rv.height / 2f
        var closestPos = RecyclerView.NO_POSITION
        var minDistance = Float.MAX_VALUE
        for (i in 0 until rv.childCount) {
            val child = rv.getChildAt(i) ?: continue
            val childCenter = (child.top + child.bottom) / 2f
            val distance = kotlin.math.abs(childCenter - centerY)
            if (distance < minDistance) {
                minDistance = distance
                closestPos = rv.getChildAdapterPosition(child)
            }
        }
        val line = lyricsAdapter.getLineAt(closestPos) ?: return
        pendingSeekTimestampMs = line.timestampMs
        lyricsAdapter.setPreviewIndex(closestPos)
        binding.textSeekLyricTime.text = formatDurationMs(line.timestampMs)
    }

    private fun showLyricLineActions(line: LyricLine) {
        val showTrans = locator.playerPreferences.showTranslation.value
        val fullText = buildString {
            append(line.text)
            if (showTrans && !line.translation.isNullOrBlank()) {
                append('\n').append(line.translation)
            }
        }
        val options = arrayOf(
            getString(R.string.action_copy_lyric),
            getString(R.string.action_share_lyric)
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(line.text)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("lyric", fullText))
                        CairnFeedback.show(this, getString(R.string.player_lyric_copied))
                    }
                    1 -> {
                        val track = locator.playbackController.state.value.currentTrack
                        val shareBody = if (track != null) {
                            "$fullText\n\n—— ${track.title} · ${track.artist}"
                        } else {
                            fullText
                        }
                        val intent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, shareBody)
                        }
                        startActivity(Intent.createChooser(intent, getString(R.string.action_share_lyric)))
                    }
                }
            }
            .show()
    }

    private data class TextVisualSnapshot(
        val centerX: Float,
        val centerY: Float,
        val textSizePx: Float
    )

    private fun toggleLyricsPanel() {
        if (heroAnimator?.isRunning == true) {
            cancelPlayerAnimators()
            resetCoverPresentation()
        }
        cancelLyricsToggleAnimator()

        val goingToLyrics = !showingLyrics
        val animatorsEnabled = CairnMotion.areAnimatorsEnabled(this)

        // Capture source rects before mutating visibility
        val srcCoverRect = if (animatorsEnabled) {
            CairnMotion.captureScreenRect(if (goingToLyrics) binding.coverCard else binding.miniHeaderCover)
        } else null
        val srcTitleSnap = if (animatorsEnabled) {
            if (goingToLyrics) captureTextSnapshot(binding.playerTitle, centered = true)
            else captureTextSnapshot(binding.miniHeaderTitle, centered = false)
        } else null
        val srcArtistSnap = if (animatorsEnabled) {
            if (goingToLyrics) captureTextSnapshot(binding.playerArtist, centered = true)
            else captureTextSnapshot(binding.miniHeaderArtist, centered = false)
        } else null

        showingLyrics = goingToLyrics
        clearManualLyricScroll()

        val tintRes = if (showingLyrics) R.color.cairn_secondary else R.color.cairn_text_secondary
        binding.btnToggleLyrics.imageTintList = ContextCompat.getColorStateList(this, tintRes)
        syncWaveformObserver()

        if (!animatorsEnabled || srcCoverRect == null) {
            if (animatorsEnabled) {
                CairnMotion.beginFadeThrough(binding.topHeaderSlot)
                CairnMotion.beginFadeThrough(binding.centerStage)
            }
            applyModeRestState(showingLyrics)
            if (showingLyrics) scrollToCurrentLyric(immediate = !animatorsEnabled)
            return
        }

        if (showingLyrics) {
            animateCoverToLyrics(srcCoverRect, srcTitleSnap, srcArtistSnap)
        } else {
            animateLyricsToCover(srcCoverRect, srcTitleSnap, srcArtistSnap)
        }
    }

    private fun animateCoverToLyrics(
        srcCoverRect: Rect,
        srcTitleSnap: TextVisualSnapshot?,
        srcArtistSnap: TextVisualSnapshot?
    ) {
        val density = resources.displayMetrics.density
        binding.playerTopBar.translationZ = 16f * density

        // Hide the cover elements that are morphing into the top header while fading remaining cover UI
        binding.coverCard.visibility = View.INVISIBLE
        binding.playerTitle.visibility = View.INVISIBLE
        binding.playerArtist.visibility = View.INVISIBLE
        binding.coverPanel.visibility = View.VISIBLE
        binding.coverPanel.alpha = 1f

        binding.textSourceLabel.visibility = View.VISIBLE
        binding.textSourceLabel.alpha = 1f
        binding.headerLyricsMode.visibility = View.VISIBLE
        binding.headerLyricsMode.alpha = 1f

        binding.lyricsPanel.visibility = View.VISIBLE
        binding.lyricsPanel.alpha = 0f
        binding.lyricsPanel.translationY = 24f * density
        scrollToCurrentLyric(immediate = true)

        binding.headerLyricsMode.doOnPreDraw {
            if (isClosing || isFinishing || isDestroyed || !showingLyrics) return@doOnPreDraw

            val dstCover = binding.miniHeaderCover
            val dstW = dstCover.width.toFloat().coerceAtLeast(1f)
            val dstH = dstCover.height.toFloat().coerceAtLeast(1f)
            val dstLoc = IntArray(2)
            dstCover.getLocationOnScreen(dstLoc)
            val coverScaleX = (srcCoverRect.width().toFloat() / dstW).coerceIn(1f, 12f)
            val coverScaleY = (srcCoverRect.height().toFloat() / dstH).coerceIn(1f, 12f)
            val coverDeltaX = srcCoverRect.exactCenterX() - (dstLoc[0] + dstW / 2f)
            val coverDeltaY = srcCoverRect.exactCenterY() - (dstLoc[1] + dstH / 2f)
            dstCover.pivotX = dstW / 2f
            dstCover.pivotY = dstH / 2f

            val titleMorph = prepareTextMorph(binding.miniHeaderTitle, centered = false, srcTitleSnap)
            val artistMorph = prepareTextMorph(binding.miniHeaderArtist, centered = false, srcArtistSnap)
            val lyricsShiftY = 24f * density

            var cancelled = false
            fun applyCoverToLyricsFrame(t: Float) {
                val posT = 1f - (1f - t) * (1f - t)
                dstCover.translationX = lerp(coverDeltaX, 0f, posT)
                dstCover.translationY = lerp(coverDeltaY, 0f, t)
                dstCover.scaleX = lerp(coverScaleX, 1f, t)
                dstCover.scaleY = lerp(coverScaleY, 1f, t)

                titleMorph?.applyFraction(t, posT)
                artistMorph?.applyFraction(t, posT)

                val outAlpha = (1f - t * 2.2f).coerceIn(0f, 1f)
                binding.coverPanel.alpha = outAlpha
                binding.textSourceLabel.alpha = outAlpha

                val inAlpha = ((t - 0.15f) / 0.85f).coerceIn(0f, 1f)
                binding.lyricsPanel.alpha = inAlpha
                binding.lyricsPanel.translationY = lerp(lyricsShiftY, 0f, posT)
            }
            applyCoverToLyricsFrame(0f)

            lyricsToggleAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 280L
                interpolator = CairnMotion.standardInterpolator
                addUpdateListener { anim -> applyCoverToLyricsFrame(anim.animatedValue as Float) }
                doOnCancel { cancelled = true }
                doOnEnd {
                    if (!cancelled && !isFinishing && !isDestroyed) {
                        applyModeRestState(inLyricsMode = true)
                    }
                }
                start()
            }
        }
    }

    private fun animateLyricsToCover(
        srcCoverRect: Rect,
        srcTitleSnap: TextVisualSnapshot?,
        srcArtistSnap: TextVisualSnapshot?
    ) {
        val density = resources.displayMetrics.density
        val startRadiusPx = 4f * density
        val endRadiusPx = 8f * density
        val endElevationPx = 8f * density

        binding.headerLyricsMode.visibility = View.GONE
        binding.textSourceLabel.visibility = View.VISIBLE
        binding.textSourceLabel.alpha = 0f

        binding.lyricsPanel.visibility = View.VISIBLE
        binding.lyricsPanel.alpha = 1f
        binding.lyricsPanel.translationY = 0f

        binding.coverPanel.visibility = View.VISIBLE
        binding.coverPanel.alpha = 1f
        binding.coverCard.visibility = View.VISIBLE
        binding.playerTitle.visibility = View.VISIBLE
        binding.playerArtist.visibility = View.VISIBLE
        binding.textCurrentLyricPreview.alpha = 0f
        binding.playerOnlineBadge.alpha = 0f
        binding.waveformView.alpha = 0f

        binding.coverPanel.doOnPreDraw {
            if (isClosing || isFinishing || isDestroyed || showingLyrics) return@doOnPreDraw

            val dstCover = binding.coverCard
            val dstW = dstCover.width.toFloat().coerceAtLeast(1f)
            val dstH = dstCover.height.toFloat().coerceAtLeast(1f)
            val dstLoc = IntArray(2)
            dstCover.getLocationOnScreen(dstLoc)
            val coverScaleX = (srcCoverRect.width().toFloat() / dstW).coerceIn(0.05f, 1.5f)
            val coverScaleY = (srcCoverRect.height().toFloat() / dstH).coerceIn(0.05f, 1.5f)
            val coverDeltaX = srcCoverRect.exactCenterX() - (dstLoc[0] + dstW / 2f)
            val coverDeltaY = srcCoverRect.exactCenterY() - (dstLoc[1] + dstH / 2f)
            dstCover.pivotX = dstW / 2f
            dstCover.pivotY = dstH / 2f

            val titleMorph = prepareTextMorph(binding.playerTitle, centered = true, srcTitleSnap)
            val artistMorph = prepareTextMorph(binding.playerArtist, centered = true, srcArtistSnap)
            val lyricsShiftY = 24f * density

            var cancelled = false
            fun applyLyricsToCoverFrame(t: Float) {
                val posT = 1f - (1f - t) * (1f - t)
                val sx = lerp(coverScaleX, 1f, t)
                val sy = lerp(coverScaleY, 1f, t)
                dstCover.translationX = lerp(coverDeltaX, 0f, posT)
                dstCover.translationY = lerp(coverDeltaY, 0f, t)
                dstCover.scaleX = sx
                dstCover.scaleY = sy
                val visualStartRadius = (startRadiusPx / sx.coerceAtLeast(0.05f)).coerceAtMost(dstW / 2f)
                dstCover.radius = lerp(visualStartRadius, endRadiusPx, t)
                dstCover.cardElevation = lerp(0f, endElevationPx, t)

                titleMorph?.applyFraction(t, posT)
                artistMorph?.applyFraction(t, posT)

                val outAlpha = (1f - t * 2.2f).coerceIn(0f, 1f)
                binding.lyricsPanel.alpha = outAlpha
                binding.lyricsPanel.translationY = lerp(0f, lyricsShiftY, t)

                val inAlpha = ((t - 0.15f) / 0.85f).coerceIn(0f, 1f)
                binding.textSourceLabel.alpha = inAlpha
                binding.textCurrentLyricPreview.alpha = inAlpha
                binding.playerOnlineBadge.alpha = inAlpha
                binding.waveformView.alpha = inAlpha
            }
            applyLyricsToCoverFrame(0f)

            lyricsToggleAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 280L
                interpolator = CairnMotion.standardInterpolator
                addUpdateListener { anim -> applyLyricsToCoverFrame(anim.animatedValue as Float) }
                doOnCancel { cancelled = true }
                doOnEnd {
                    if (!cancelled && !isFinishing && !isDestroyed) {
                        applyModeRestState(inLyricsMode = false)
                    }
                }
                start()
            }
        }
    }

    private fun captureTextSnapshot(tv: android.widget.TextView, centered: Boolean): TextVisualSnapshot? {
        if (!tv.isShown || tv.width <= 0 || tv.height <= 0) return null
        val loc = IntArray(2)
        tv.getLocationOnScreen(loc)
        val contentW = (tv.width - tv.paddingLeft - tv.paddingRight).coerceAtLeast(0).toFloat()
        val measuredW = tv.paint.measureText(tv.text?.toString().orEmpty()).coerceAtMost(contentW)
        val cx = if (centered) {
            loc[0] + tv.paddingLeft + contentW / 2f
        } else {
            loc[0] + tv.paddingLeft + measuredW / 2f
        }
        val cy = loc[1] + tv.height / 2f
        return TextVisualSnapshot(cx, cy, tv.textSize)
    }

    private inner class TextMorphTarget(
        private val view: android.widget.TextView,
        private val deltaX: Float,
        private val deltaY: Float,
        private val startScale: Float
    ) {
        fun applyFraction(t: Float, posT: Float) {
            val s = lerp(startScale, 1f, t)
            view.translationX = lerp(deltaX, 0f, posT)
            view.translationY = lerp(deltaY, 0f, t)
            view.scaleX = s
            view.scaleY = s
        }
    }

    private fun prepareTextMorph(
        dst: android.widget.TextView,
        centered: Boolean,
        src: TextVisualSnapshot?
    ): TextMorphTarget? {
        if (src == null || dst.width <= 0 || dst.height <= 0) return null
        val loc = IntArray(2)
        dst.getLocationOnScreen(loc)
        val contentW = (dst.width - dst.paddingLeft - dst.paddingRight).coerceAtLeast(0).toFloat()
        val measuredW = dst.paint.measureText(dst.text?.toString().orEmpty()).coerceAtMost(contentW)
        val pivotX = if (centered) {
            dst.paddingLeft + contentW / 2f
        } else {
            dst.paddingLeft + measuredW / 2f
        }
        val pivotY = dst.height / 2f
        dst.pivotX = pivotX
        dst.pivotY = pivotY

        val startScale = (src.textSizePx / dst.textSize.coerceAtLeast(1f)).coerceIn(0.4f, 2.5f)
        val deltaX = src.centerX - (loc[0] + pivotX)
        val deltaY = src.centerY - (loc[1] + pivotY)
        return TextMorphTarget(dst, deltaX, deltaY, startScale)
    }

    private fun cancelLyricsToggleAnimator() {
        if (lyricsToggleAnimator != null) {
            lyricsToggleAnimator?.cancel()
            lyricsToggleAnimator = null
            applyModeRestState(showingLyrics)
        }
    }

    private fun applyModeRestState(inLyricsMode: Boolean) {
        val density = resources.displayMetrics.density
        lyricsToggleAnimator = null
        binding.playerTopBar.translationZ = 0f

        binding.textSourceLabel.visibility = if (inLyricsMode) View.GONE else View.VISIBLE
        binding.textSourceLabel.alpha = 1f
        binding.headerLyricsMode.visibility = if (inLyricsMode) View.VISIBLE else View.GONE
        binding.headerLyricsMode.alpha = 1f

        binding.coverPanel.visibility = if (inLyricsMode) View.GONE else View.VISIBLE
        binding.coverPanel.alpha = 1f

        binding.lyricsPanel.visibility = if (inLyricsMode) View.VISIBLE else View.GONE
        binding.lyricsPanel.alpha = 1f
        binding.lyricsPanel.translationY = 0f

        binding.coverCard.visibility = View.VISIBLE
        binding.coverCard.translationX = 0f
        binding.coverCard.translationY = 0f
        binding.coverCard.scaleX = 1f
        binding.coverCard.scaleY = 1f
        binding.coverCard.radius = 8f * density
        binding.coverCard.cardElevation = 8f * density

        binding.miniHeaderCover.translationX = 0f
        binding.miniHeaderCover.translationY = 0f
        binding.miniHeaderCover.scaleX = 1f
        binding.miniHeaderCover.scaleY = 1f

        resetTextViewTransform(binding.playerTitle)
        resetTextViewTransform(binding.playerArtist)
        resetTextViewTransform(binding.miniHeaderTitle)
        resetTextViewTransform(binding.miniHeaderArtist)

        binding.textCurrentLyricPreview.alpha = 1f
        binding.playerOnlineBadge.alpha = 1f
        binding.waveformView.alpha = 1f
    }

    private fun resetTextViewTransform(tv: android.widget.TextView) {
        tv.visibility = View.VISIBLE
        tv.translationX = 0f
        tv.translationY = 0f
        tv.scaleX = 1f
        tv.scaleY = 1f
        tv.alpha = 1f
    }

    private fun scrollToCurrentLyric(immediate: Boolean) {
        val state = locator.playbackController.state.value
        val activeIndex = state.lyrics.findActiveIndex(state.positionMs)
        if (activeIndex < 0) return
        binding.lyricsRecyclerView.post {
            if (isDestroyed || isFinishing || !showingLyrics) return@post
            if (immediate) {
                val lm = binding.lyricsRecyclerView.layoutManager as? LinearLayoutManager
                if (lm != null) {
                    lm.scrollToPositionWithOffset(activeIndex, 0)
                } else {
                    binding.lyricsRecyclerView.scrollToPosition(activeIndex)
                }
            } else {
                CairnMotion.smoothScrollToCenter(binding.lyricsRecyclerView, activeIndex)
            }
        }
    }

    private fun setupControls() {
        CairnMotion.attachPressScale(binding.fabPlayPause, 0.90f)
        CairnMotion.attachPressScale(binding.btnPrev, 0.90f)
        CairnMotion.attachPressScale(binding.btnNext, 0.90f)
        CairnMotion.attachPressScale(binding.btnFavorite, 0.90f)
        CairnMotion.attachPressScale(binding.btnToggleLyrics, 0.88f)
        CairnMotion.attachPressScale(binding.btnQueue, 0.90f)

        binding.fabPlayPause.setOnClickListener { locator.playbackController.togglePlayPause() }
        binding.btnNext.setOnClickListener { locator.playbackController.skipToNext() }
        binding.btnPrev.setOnClickListener { locator.playbackController.skipToPrevious() }
        binding.btnRepeat.setOnClickListener { locator.playbackController.cycleRepeatMode() }
        binding.btnShuffle.setOnClickListener { locator.playbackController.toggleShuffle() }

        binding.btnFavorite.setOnClickListener {
            val track = locator.playbackController.state.value.currentTrack ?: return@setOnClickListener
            lifecycleScope.launch {
                val nowFav = locator.repository.toggleFavorite(track)
                CairnFeedback.show(
                    context = this@PlayerActivity,
                    message = if (nowFav) "已加入我喜欢的音乐" else "已取消喜欢",
                    actionLabel = if (!nowFav) getString(R.string.action_undo) else null,
                    onAction = if (!nowFav) {
                        {
                            lifecycleScope.launch {
                                locator.repository.toggleFavorite(track)
                            }
                        }
                    } else null
                )
            }
        }

        binding.btnQueue.setOnClickListener {
            val queue = locator.playbackController.state.value.queue
            TrackActionsHelper.showTrackListSheet(
                context = this,
                scope = lifecycleScope,
                title = getString(R.string.title_queue),
                tracks = queue,
                onPlayAll = { _, index -> locator.playbackController.playQueueIndex(index) }
            )
        }

        binding.playerSeekBar.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {
                isSeeking = true
            }

            override fun onStopTrackingTouch(slider: Slider) {
                isSeeking = false
                locator.playbackController.seekTo(slider.value.toLong())
            }
        })
        binding.playerSeekBar.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                binding.textElapsed.text = formatDurationMs(value.toLong())
            }
        }
    }

    private fun showMoreMenu() {
        val track = locator.playbackController.state.value.currentTrack
        val prefs = locator.playerPreferences
        val statusLyricOn = locator.statusBarLyricController.isEnabled
        val dynamicBgOn = prefs.dynamicBackground.value
        val waveformOn = prefs.waveformEnabled.value
        val sleepMinutes = locator.playbackController.sleepTimerMinutesRemaining.value

        val popup = PopupMenu(this, binding.btnMore)
        popup.menu.add(Menu.NONE, ID_ADD_PLAYLIST, 1, R.string.action_add_to_playlist).isEnabled = track != null
        popup.menu.add(
            Menu.NONE,
            ID_SLEEP_TIMER,
            2,
            if (sleepMinutes > 0) "定时关闭（剩余 ${sleepMinutes} 分钟）" else getString(R.string.action_timer)
        )
        popup.menu.add(
            Menu.NONE,
            ID_STATUS_LYRIC,
            3,
            if (statusLyricOn) "状态栏歌词：开" else "状态栏歌词：关"
        )
        popup.menu.add(
            Menu.NONE,
            ID_DYNAMIC_BG,
            4,
            if (dynamicBgOn) "封面取色背景：开" else "封面取色背景：关"
        )
        popup.menu.add(
            Menu.NONE,
            ID_WAVEFORM,
            5,
            if (waveformOn) "音频音波图：开" else "音频音波图：关"
        )
        popup.menu.add(Menu.NONE, ID_LYRIC_STYLE, 6, R.string.player_lyric_style_title)
        popup.menu.add(Menu.NONE, ID_SETTINGS, 7, R.string.me_settings)

        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                ID_ADD_PLAYLIST -> {
                    track?.let { TrackActionsHelper.showAddToPlaylistDialog(this, lifecycleScope, it) }
                    true
                }
                ID_SLEEP_TIMER -> {
                    SleepTimerDialog.show(this, locator.playbackController)
                    true
                }
                ID_STATUS_LYRIC -> {
                    val enabled = locator.statusBarLyricController.toggle()
                    CairnFeedback.show(
                        this,
                        if (enabled) "已开启状态栏歌词（Flyme 协议）" else "已关闭状态栏歌词"
                    )
                    true
                }
                ID_DYNAMIC_BG -> {
                    val enabled = prefs.toggleDynamicBackground()
                    CairnFeedback.show(this, if (enabled) "已开启封面动态取色背景" else "已切换为纯净主题背景")
                    true
                }
                ID_WAVEFORM -> {
                    val enabled = prefs.toggleWaveformEnabled()
                    CairnFeedback.show(this, if (enabled) "已开启播放页音波图" else "已关闭播放页音波图")
                    true
                }
                ID_LYRIC_STYLE -> {
                    LyricStyleDialog.show(this, prefs)
                    true
                }
                ID_SETTINGS -> {
                    CairnMotion.startSharedAxisX(this, Intent(this, SettingsActivity::class.java))
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    private fun observeState() {
        val prefs = locator.playerPreferences
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    locator.playbackController.state.collect { state ->
                        renderPlaybackState(state)
                    }
                }
                launch {
                    locator.repository.favoriteIds.collect { favIds ->
                        updateFavoriteButton(locator.playbackController.state.value.currentTrack?.id, favIds)
                    }
                }
                launch {
                    prefs.dynamicBackground.collect {
                        updateAmbientBackground()
                    }
                }
                launch {
                    prefs.waveformEnabled.collect { enabled ->
                        binding.waveformView.visibility = if (enabled) View.VISIBLE else View.GONE
                        if (!enabled) {
                            binding.waveformView.reset()
                        }
                        syncWaveformObserver()
                    }
                }
                launch {
                    prefs.showTranslation.collect { show ->
                        applyPreferences(prefs)
                        val tintRes = if (show) R.color.cairn_secondary else R.color.cairn_text_secondary
                        binding.btnToggleTranslation.imageTintList = ContextCompat.getColorStateList(this@PlayerActivity, tintRes)
                    }
                }
                launch {
                    prefs.lyricFontSize.collect {
                        applyPreferences(prefs)
                    }
                }
                launch {
                    prefs.lyricAlignment.collect {
                        applyPreferences(prefs)
                    }
                }
            }
        }
    }

    private fun applyPreferences(prefs: com.litho.cairn.player.PlayerPreferences) {
        lyricsAdapter.updateDisplayOptions(
            fontSize = prefs.lyricFontSize.value,
            alignment = prefs.lyricAlignment.value,
            showTranslation = prefs.showTranslation.value
        )
        binding.waveformView.visibility = if (prefs.waveformEnabled.value) View.VISIBLE else View.GONE
        val transTint = if (prefs.showTranslation.value) R.color.cairn_secondary else R.color.cairn_text_secondary
        binding.btnToggleTranslation.imageTintList = ContextCompat.getColorStateList(this, transTint)
    }

    private fun renderPlaybackState(state: PlaybackUiState) {
        val track = state.currentTrack
        val titleText = track?.title ?: getString(R.string.not_playing)
        val artistText = track?.let {
            if (it.album.isNotBlank()) "${it.artist} · ${it.album}" else it.artist
        }.orEmpty()

        binding.playerTitle.text = titleText
        binding.playerArtist.text = artistText
        binding.miniHeaderTitle.text = titleText
        binding.miniHeaderArtist.text = artistText
        binding.playerOnlineBadge.visibility = if (track?.isOnline == true) View.VISIBLE else View.GONE
        binding.textSourceLabel.text = if (track?.isOnline == true) {
            "在线 · ${MusicPlatform.displayName(MusicPlatform.normalizeCode(track.platformCode, track.extraJson))}"
        } else {
            getString(R.string.player_now_playing)
        }

        if (track?.id != lastLoadedTrackId) {
            val animateCoverSwap = lastLoadedTrackId != null
            lastLoadedTrackId = track?.id
            extractedAccentColor = null
            locator.artworkLoader.loadInto(binding.miniHeaderCover, track, sizePx = 640)
            locator.artworkLoader.loadInto(
                imageView = binding.playerCover,
                track = track,
                sizePx = 640
            ) { bitmap ->
                extractColorForCover(track?.id, bitmap)
            }
            if (animateCoverSwap) {
                CairnMotion.pulseContentCrossfade(binding.playerCover)
                CairnMotion.pulseContentCrossfade(binding.miniHeaderCover)
            }
            updateFavoriteButton(track?.id, locator.repository.favoriteIds.value)
        }

        val isPlayingUi = state.isPlaying || state.isBuffering
        binding.fabPlayPause.setImageResource(
            if (isPlayingUi) R.drawable.ic_pause else R.drawable.ic_play
        )
        binding.waveformView.setPlaying(state.isPlaying)

        val duration = state.durationMs.coerceAtLeast(1L).toFloat()
        if (binding.playerSeekBar.valueTo != duration) {
            if (binding.playerSeekBar.value > duration) {
                binding.playerSeekBar.value = 0f
            }
            binding.playerSeekBar.valueTo = duration
        }
        binding.textDuration.text = formatDurationMs(state.durationMs)
        if (!isSeeking) {
            binding.playerSeekBar.value = state.positionMs.toFloat().coerceIn(0f, duration)
            binding.textElapsed.text = formatDurationMs(state.positionMs)
        }

        val repeatIcon = if (state.repeatMode == Player.REPEAT_MODE_ONE) {
            R.drawable.ic_repeat_one
        } else {
            R.drawable.ic_repeat
        }
        binding.btnRepeat.setImageResource(repeatIcon)
        binding.btnRepeat.imageTintList = ContextCompat.getColorStateList(
            this,
            if (state.repeatMode != Player.REPEAT_MODE_OFF) R.color.cairn_secondary else R.color.cairn_text_secondary
        )
        binding.btnShuffle.imageTintList = ContextCompat.getColorStateList(
            this,
            if (state.shuffleEnabled) R.color.cairn_secondary else R.color.cairn_text_secondary
        )

        if (state.lyrics != lastRenderedLyrics) {
            lastRenderedLyrics = state.lyrics
            lyricsAdapter.submitLyrics(state.lyrics.lines)
            binding.textNoLyrics.visibility = if (state.lyrics.isEmpty) View.VISIBLE else View.GONE
            val hasTranslation = state.lyrics.lines.any { !it.translation.isNullOrBlank() }
            binding.btnToggleTranslation.visibility = if (hasTranslation) View.VISIBLE else View.GONE
        }

        val activeIndex = state.lyrics.findActiveIndex(state.positionMs)
        val activeLine = state.lyrics.lines.getOrNull(activeIndex)
        binding.textCurrentLyricPreview.text = activeLine?.text ?: when {
            state.isBuffering && state.lyrics.isEmpty -> "正在缓冲…"
            state.lyrics.isEmpty -> "轻触封面查看歌词"
            else -> ""
        }

        if (lyricsAdapter.setActiveIndex(activeIndex) && showingLyrics && !isUserScrollingLyrics && activeIndex >= 0) {
            CairnMotion.smoothScrollToCenter(binding.lyricsRecyclerView, activeIndex)
        }

        state.lastError?.let { error ->
            CairnFeedback.show(this, error)
            locator.playbackController.clearError()
        }
    }

    private fun extractColorForCover(trackId: String?, bitmap: android.graphics.Bitmap?) {
        colorExtractionJob?.cancel()
        if (bitmap == null || bitmap.isRecycled) {
            extractedAccentColor = null
            updateAmbientBackground()
            return
        }
        val fallback = ContextCompat.getColor(this, R.color.cairn_primary)
        colorExtractionJob = lifecycleScope.launch {
            val color = withContext(Dispatchers.Default) {
                CoverColorExtractor.extractAccentColor(bitmap, fallback)
            }
            if (lastLoadedTrackId == trackId) {
                extractedAccentColor = color
                updateAmbientBackground()
            }
        }
    }

    private fun updateAmbientBackground() {
        val enabled = locator.playerPreferences.dynamicBackground.value
        val accent = extractedAccentColor
        if (!enabled || accent == null) {
            binding.dynamicBackgroundView.background = null
            CairnMotion.setAlphaVisible(binding.dynamicBackgroundView, visible = false, animate = true)
            binding.waveformView.setBarColor(ContextCompat.getColor(this, R.color.cairn_secondary))
            return
        }
        val baseBg = ContextCompat.getColor(this, R.color.cairn_background)
        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        binding.dynamicBackgroundView.background = CoverColorExtractor.createAmbientBackground(
            accentColor = accent,
            baseBackgroundColor = baseBg,
            isNightMode = isNight
        )
        CairnMotion.setAlphaVisible(binding.dynamicBackgroundView, visible = true, animate = true)
    }

    private fun syncWaveformObserver() {
        val shouldObserve = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) &&
            locator.playerPreferences.waveformEnabled.value &&
            !showingLyrics
        if (shouldObserve && !isWaveformAttached) {
            locator.waveformBus.addListener(waveformListener)
            isWaveformAttached = true
        } else if (!shouldObserve && isWaveformAttached) {
            detachWaveformObserver()
        }
    }

    private fun detachWaveformObserver() {
        if (isWaveformAttached) {
            locator.waveformBus.removeListener(waveformListener)
            isWaveformAttached = false
        }
    }

    private fun updateFavoriteButton(trackId: String?, favIds: Set<String>) {
        val isFav = trackId != null && favIds.contains(trackId)
        val shouldPop = trackId != null && trackId == lastFavoriteTrackId && lastIsFavorite == false && isFav
        lastFavoriteTrackId = trackId
        lastIsFavorite = isFav

        binding.btnFavorite.setImageResource(if (isFav) R.drawable.ic_favorite else R.drawable.ic_favorite_border)
        binding.btnFavorite.imageTintList = ContextCompat.getColorStateList(
            this,
            if (isFav) R.color.cairn_favorite_active else R.color.cairn_text_secondary
        )
        if (shouldPop) {
            CairnMotion.popFavorite(binding.btnFavorite)
        }
    }

    private fun startEnterAnimation() {
        if (!CairnMotion.areAnimatorsEnabled(this)) return
        val origin = originRect
        binding.playerRoot.doOnPreDraw {
            if (isClosing || isFinishing || isDestroyed) return@doOnPreDraw
            if (origin != null && !showingLyrics && binding.coverCard.width > 0 && binding.coverCard.height > 0) {
                animateHeroEnter(origin)
            } else {
                val startY = binding.playerRoot.height.toFloat()
                    .takeIf { it > 0f } ?: resources.displayMetrics.heightPixels.toFloat()
                binding.playerRoot.translationY = startY
                binding.playerRoot.animate()
                    .translationY(0f)
                    .setDuration(280L)
                    .setInterpolator(CairnMotion.standardInterpolator)
                    .start()
            }
        }
    }

    private fun animateHeroEnter(origin: Rect) {
        val density = resources.displayMetrics.density
        val startRadiusPx = 4f * density
        val endRadiusPx = 8f * density
        val endElevationPx = 8f * density

        val targetW = binding.coverCard.width.toFloat().coerceAtLeast(1f)
        val targetH = binding.coverCard.height.toFloat().coerceAtLeast(1f)
        val targetLoc = IntArray(2)
        binding.coverCard.getLocationOnScreen(targetLoc)
        val targetCenterX = targetLoc[0] + targetW / 2f
        val targetCenterY = targetLoc[1] + targetH / 2f

        val startScaleX = (origin.width().toFloat() / targetW).coerceIn(0.05f, 1.5f)
        val startScaleY = (origin.height().toFloat() / targetH).coerceIn(0.05f, 1.5f)
        val deltaX = origin.exactCenterX() - targetCenterX
        val deltaY = origin.exactCenterY() - targetCenterY

        val bgDrawable = binding.playerRoot.background?.mutate()?.also {
            binding.playerRoot.background = it
        }
        bgDrawable?.alpha = 0
        if (binding.dynamicBackgroundView.visibility == View.VISIBLE) {
            binding.dynamicBackgroundView.alpha = 0f
            binding.dynamicBackgroundView.animate()
                .alpha(1f)
                .setDuration(240L)
                .setInterpolator(CairnMotion.standardInterpolator)
                .start()
        }
        backgroundAnimator?.cancel()
        backgroundAnimator = ValueAnimator.ofInt(0, 255).apply {
            duration = 240L
            interpolator = CairnMotion.standardInterpolator
            addUpdateListener { bgDrawable?.alpha = it.animatedValue as Int }
            doOnEnd { bgDrawable?.alpha = 255 }
            start()
        }

        val toolbarOffset = -12f * density
        val sectionOffset = 44f * density
        for (child in chromeTransitionViews()) {
            child.animate().cancel()
            child.alpha = 0f
            child.translationY = if (child.id == R.id.playerTopBar) toolbarOffset else sectionOffset
            child.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(260L)
                .setInterpolator(CairnMotion.decelerateInterpolator)
                .start()
        }

        binding.coverCard.pivotX = targetW / 2f
        binding.coverCard.pivotY = targetH / 2f
        binding.coverCard.translationX = deltaX
        binding.coverCard.translationY = deltaY
        binding.coverCard.scaleX = startScaleX
        binding.coverCard.scaleY = startScaleY
        binding.coverCard.radius = (startRadiusPx / startScaleX).coerceAtMost(targetW / 2f)
        binding.coverCard.cardElevation = 0f

        heroAnimator?.cancel()
        var cancelled = false
        heroAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 300L
            interpolator = CairnMotion.standardInterpolator
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                val xProgress = 1f - (1f - t) * (1f - t)
                val sx = lerp(startScaleX, 1f, t)
                val sy = lerp(startScaleY, 1f, t)
                binding.coverCard.translationX = lerp(deltaX, 0f, xProgress)
                binding.coverCard.translationY = lerp(deltaY, 0f, t)
                binding.coverCard.scaleX = sx
                binding.coverCard.scaleY = sy
                val visualStartRadius = (startRadiusPx / sx.coerceAtLeast(0.05f)).coerceAtMost(targetW / 2f)
                binding.coverCard.radius = lerp(visualStartRadius, endRadiusPx, t)
                binding.coverCard.cardElevation = lerp(0f, endElevationPx, t)
            }
            doOnCancel { cancelled = true }
            doOnEnd {
                if (!cancelled) {
                    resetCoverPresentation()
                }
            }
            start()
        }
    }

    private fun closePlayer() {
        if (isClosing) return
        isClosing = true

        cancelPlayerAnimators()

        if (!CairnMotion.areAnimatorsEnabled(this)) {
            finish()
            return
        }

        // Lyrics mode hides the big cover, so its header thumbnail flies back instead.
        val heroCover = if (showingLyrics) binding.miniHeaderCover else binding.coverCard
        val miniCoverRect = if (heroCover.visibility == View.VISIBLE &&
            heroCover.width > 0 &&
            heroCover.height > 0
        ) {
            CairnMotion.captureReturnMiniCoverRect()
        } else {
            null
        }

        if (miniCoverRect != null) {
            animateHeroExit(heroCover, miniCoverRect)
        } else {
            val endY = binding.playerRoot.height.toFloat()
                .takeIf { it > 0f } ?: resources.displayMetrics.heightPixels.toFloat()
            binding.playerRoot.animate()
                .translationY(endY)
                .setDuration(240L)
                .setInterpolator(CairnMotion.accelerateInterpolator)
                .withEndAction {
                    if (!isFinishing && !isDestroyed) finish()
                }
                .start()
        }
    }

    private fun animateHeroExit(heroCover: View, origin: Rect) {
        val density = resources.displayMetrics.density
        val startRadiusPx = 4f * density
        val endRadiusPx = 8f * density
        val endElevationPx = 8f * density
        // Only the big cover card carries a shadow and a radius that must settle onto the mini cover.
        val coverCard = heroCover as? MaterialCardView

        if (heroCover === binding.miniHeaderCover) {
            // Keep the header cover above the content it flies over on its way down.
            binding.playerTopBar.translationZ = 16f * density
        }

        heroCover.translationX = 0f
        heroCover.translationY = 0f
        heroCover.scaleX = 1f
        heroCover.scaleY = 1f

        val targetW = heroCover.width.toFloat().coerceAtLeast(1f)
        val targetH = heroCover.height.toFloat().coerceAtLeast(1f)
        val targetLoc = IntArray(2)
        heroCover.getLocationOnScreen(targetLoc)
        val targetCenterX = targetLoc[0] + targetW / 2f
        val targetCenterY = targetLoc[1] + targetH / 2f

        val endScaleX = (origin.width().toFloat() / targetW).coerceIn(0.05f, 1.5f)
        val endScaleY = (origin.height().toFloat() / targetH).coerceIn(0.05f, 1.5f)
        val deltaX = origin.exactCenterX() - targetCenterX
        val deltaY = origin.exactCenterY() - targetCenterY

        val bgDrawable = binding.playerRoot.background?.mutate()?.also {
            binding.playerRoot.background = it
        }
        val startAlpha = bgDrawable?.alpha ?: 255
        backgroundAnimator = ValueAnimator.ofInt(startAlpha, 0).apply {
            duration = 230L
            interpolator = CairnMotion.standardInterpolator
            addUpdateListener { bgDrawable?.alpha = it.animatedValue as Int }
            start()
        }

        if (binding.dynamicBackgroundView.visibility == View.VISIBLE) {
            binding.dynamicBackgroundView.animate()
                .alpha(0f)
                .setDuration(180L)
                .setInterpolator(CairnMotion.accelerateInterpolator)
                .start()
        }

        val toolbarOffset = -12f * density
        val sectionOffset = 36f * density
        for (child in chromeTransitionViews()) {
            child.animate()
                .alpha(0f)
                .translationY(if (child.id == R.id.playerTopBar) toolbarOffset else sectionOffset)
                .setDuration(180L)
                .setInterpolator(CairnMotion.accelerateInterpolator)
                .start()
        }

        heroCover.pivotX = targetW / 2f
        heroCover.pivotY = targetH / 2f
        var cancelled = false
        heroAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 250L
            interpolator = CairnMotion.standardInterpolator
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                val xProgress = t * t
                val sx = lerp(1f, endScaleX, t)
                val sy = lerp(1f, endScaleY, t)
                heroCover.translationX = lerp(0f, deltaX, xProgress)
                heroCover.translationY = lerp(0f, deltaY, t)
                heroCover.scaleX = sx
                heroCover.scaleY = sy
                if (coverCard != null) {
                    val visualEndRadius = (startRadiusPx / sx.coerceAtLeast(0.05f)).coerceAtMost(targetW / 2f)
                    coverCard.radius = lerp(endRadiusPx, visualEndRadius, t)
                    coverCard.cardElevation = lerp(endElevationPx, 0f, t)
                }
            }
            doOnCancel { cancelled = true }
            doOnEnd {
                if (!cancelled && !isFinishing && !isDestroyed) {
                    finish()
                }
            }
            start()
        }
    }

    private fun resetCoverPresentation() {
        val density = resources.displayMetrics.density
        binding.coverCard.translationX = 0f
        binding.coverCard.translationY = 0f
        binding.coverCard.scaleX = 1f
        binding.coverCard.scaleY = 1f
        binding.coverCard.radius = 8f * density
        binding.coverCard.cardElevation = 8f * density
        binding.playerRoot.background?.alpha = 255
        if (binding.dynamicBackgroundView.visibility == View.VISIBLE) {
            binding.dynamicBackgroundView.alpha = 1f
        }
        for (child in chromeTransitionViews(includeHiddenCoverDetails = true)) {
            child.alpha = 1f
            child.translationY = 0f
        }
    }

    private fun cancelPlayerAnimators() {
        heroAnimator?.cancel()
        heroAnimator = null
        backgroundAnimator?.cancel()
        backgroundAnimator = null
        cancelLyricsToggleAnimator()
        binding.playerRoot.animate().cancel()
        binding.dynamicBackgroundView.animate().cancel()
        for (child in chromeTransitionViews(includeHiddenCoverDetails = true)) {
            child.animate().cancel()
        }
    }

    private fun chromeTransitionViews(includeHiddenCoverDetails: Boolean = false): List<View> {
        val views = ArrayList<View>(binding.playerContentContainer.childCount + 4)
        for (i in 0 until binding.playerContentContainer.childCount) {
            val child = binding.playerContentContainer.getChildAt(i)
            if (child.id == R.id.centerStage) {
                if (showingLyrics) {
                    views.add(binding.lyricsPanel)
                }
                if (includeHiddenCoverDetails || binding.coverPanel.visibility == View.VISIBLE) {
                    views.add(binding.coverMetaGroup)
                    if (includeHiddenCoverDetails || binding.waveformView.visibility == View.VISIBLE) {
                        views.add(binding.waveformView)
                    }
                }
            } else if (showingLyrics && child.id == R.id.playerTopBar) {
                // The header cover is the exit hero, so it stays out of the chrome that fades away.
                views.add(binding.btnCollapsePlayer)
                views.add(binding.btnMore)
                views.add(binding.miniHeaderTitle)
                views.add(binding.miniHeaderArtist)
            } else {
                views.add(child)
            }
        }
        return views
    }

    private fun lerp(start: Float, end: Float, fraction: Float): Float =
        start + (end - start) * fraction

    override fun finish() {
        super.finish()
        CairnMotion.finishNoSystemClose(this)
    }

    override fun onDestroy() {
        if (isFinishing) {
            CairnMotion.clearReturnMiniCoverTarget()
        }
        detachWaveformObserver()
        colorExtractionJob?.cancel()
        lyricScrollResumeJob?.cancel()
        cancelPlayerAnimators()
        TransitionManager.endTransitions(binding.topHeaderSlot)
        TransitionManager.endTransitions(binding.centerStage)
        binding.playerCover.animate().cancel()
        binding.miniHeaderCover.animate().cancel()
        binding.lyricSeekOverlay.animate().cancel()
        binding.fabPlayPause.animate().cancel()
        binding.btnPrev.animate().cancel()
        binding.btnNext.animate().cancel()
        binding.btnFavorite.animate().cancel()
        binding.btnToggleLyrics.animate().cancel()
        binding.btnQueue.animate().cancel()
        super.onDestroy()
    }

    companion object {
        private const val MANUAL_SCROLL_RESUME_DELAY_MS = 3500L
        private const val ID_ADD_PLAYLIST = 1
        private const val ID_SLEEP_TIMER = 2
        private const val ID_STATUS_LYRIC = 3
        private const val ID_DYNAMIC_BG = 4
        private const val ID_WAVEFORM = 5
        private const val ID_LYRIC_STYLE = 6
        private const val ID_SETTINGS = 7
    }
}
