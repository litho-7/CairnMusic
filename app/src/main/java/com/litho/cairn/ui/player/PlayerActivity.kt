package com.litho.cairn.ui.player

import com.litho.cairn.theme.CairnAlertDialogBuilder

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Choreographer
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.animation.doOnCancel
import androidx.core.animation.doOnEnd
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnPreDraw
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.Player
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.shape.ShapeAppearanceModel
import com.google.android.material.slider.Slider
import com.litho.cairn.R
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.artwork.CoverColorExtractor
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.data.local.AudioTechnicalInfo
import com.litho.cairn.data.local.CairnTrackMetadataTag
import com.litho.cairn.data.model.MusicPlatform
import com.litho.cairn.data.model.Track
import com.litho.cairn.databinding.ActivityPlayerBinding
import com.litho.cairn.flavor.OnlineSourceEngine
import com.litho.cairn.lyrics.LyricLine
import com.litho.cairn.lyrics.ParsedLyrics
import com.litho.cairn.player.AudioWaveformBus
import com.litho.cairn.player.PlaybackAudioFormat
import com.litho.cairn.player.PlaybackUiState
import com.litho.cairn.player.PlayerPreferences
import com.litho.cairn.player.WaveformDisplayMode
import com.litho.cairn.ui.common.CairnFeedback
import com.litho.cairn.ui.common.CairnMotion
import com.litho.cairn.ui.common.HeroCoverTransitionMath
import com.litho.cairn.ui.common.HeroCoverTransitionMath.HeroFrame
import com.litho.cairn.ui.common.HeroCoverTransitionMath.HeroRect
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
import java.io.File
import java.util.Locale
import kotlin.math.abs

class PlayerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPlayerBinding
    private lateinit var locator: CairnServiceLocator
    private lateinit var lyricsAdapter: LyricsAdapter

    private var isSeeking = false
    private var showingLyrics = false
    private var isClosing = false
    private var isDownloadingTrack = false
    private var originRect: Rect? = null
    private var originCardRect: Rect? = null

    private var heroAnimator: ValueAnimator? = null
    private var lyricsToggleAnimator: ValueAnimator? = null
    private var compactControlsAnimator: ValueAnimator? = null
    private var coverPlayStateAnimator: ValueAnimator? = null
    private var pullResetAnimator: ValueAnimator? = null
    private var ambientColorAnimator: ValueAnimator? = null
    private var colorExtractionJob: Job? = null
    private var lyricScrollResumeJob: Job? = null

    private var lastLoadedTrackId: String? = null
    private var loadedTechInfoTrackId: String? = null
    private var loadedTechInfo: AudioTechnicalInfo? = null
    private var techInfoJob: Job? = null
    private var lastRenderedAudioBadgeKey: String? = null
    private var lastRenderedLyrics: ParsedLyrics? = null
    private var displayLyrics: ParsedLyrics = ParsedLyrics()
    private var pendingImportTrackId: String? = null

    private val importLyricLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        val trackId = pendingImportTrackId ?: locator.playbackController.state.value.currentTrack?.id
        pendingImportTrackId = null
        if (uri == null || trackId.isNullOrBlank()) return@registerForActivityResult
        lifecycleScope.launch {
            val fileName = withContext(Dispatchers.IO) {
                locator.localLyricStorage.importLyricForTrack(trackId, uri)
            }
            if (fileName != null) {
                locator.playbackController.reloadLyrics()
                CairnFeedback.show(this@PlayerActivity, "已导入歌词：$fileName")
            } else {
                CairnFeedback.show(this@PlayerActivity, "无法读取所选歌词文件")
            }
        }
    }

    private val authorizeLyricFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        val ok = locator.localLyricStorage.addAuthorizedTreeUri(uri)
        if (ok) {
            locator.playbackController.reloadLyrics()
            val dirName = locator.localLyricStorage.describeAuthorizedTree(uri)
            CairnFeedback.show(this, "已授权歌词目录：$dirName")
        } else {
            CairnFeedback.show(this, "未能获取目录读取权限")
        }
    }
    private var extractedAccentColor: Int? = null
    private var displayedAmbientAccentColor: Int? = null
    private var ambientGradientDrawable: GradientDrawable? = null

    private var isUserScrollingLyrics = false
    private var pendingSeekTimestampMs: Long? = null
    private var isWaveformAttached = false
    private var isVerbatimFrameLoopRunning = false
    private var currentCompactFraction = 0f
    private var playPauseCoverScale = PLAYING_COVER_SCALE
    private var lastAppliedActiveIndex = -1

    // Cover <-> Lyrics morph & interruptible upward drag state
    private var lyricsTransitionProgress = 0f
    private var lyricsToggleSession: CoverLyricsTransitionSession? = null
    private var pendingLyricsSessionCallback: ((CoverLyricsTransitionSession) -> Unit)? = null
    private var lyricsTogglePreDrawListener: ViewTreeObserver.OnPreDrawListener? = null
    private var isDraggingLyricsToggle = false
    private var canStartLyricsDragOnMove = false
    private var lyricsDragStartX = 0f
    private var lyricsDragStartY = 0f
    private var lyricsDragBaseProgress = 0f
    private var lyricsDragVelocityTracker: VelocityTracker? = null
    private var cachedRestCoverUnscaledRect: HeroRect? = null
    private var cachedRestTitleAnchor: TextAnchor? = null
    private var cachedRestArtistAnchor: TextAnchor? = null
    private var lastRenderedBadgeSpec: Triple<String, String, Boolean>? = null

    // State diffing caches to avoid redundant UI work during 350ms progress ticks
    private var lastRenderedTrackId: String? = null
    private var lastRenderedIsPlayingUi: Boolean? = null
    private var lastRenderedPlayModeKey: Int = Int.MIN_VALUE
    private var lastRenderedDurationMs: Long = -1L
    private var lastRenderedElapsedSec: Long = -1L

    // 3-card cover carousel & critically-damped spring state
    private var isCoverDragging = false
    private var isCoverSettling = false
    private var coverSwipeOffsetPx = 0f
    private var pendingSwipeDirection = 0 // -1: next, +1: prev, 0: snap-back
    private var pendingSwipeTargetTrackId: String? = null
    private var boundPrevTrackId: String? = null
    private var boundNextTrackId: String? = null
    private var activeCoverSpring: CoverSwipePhysics.CriticallyDampedSpring? = null
    private var coverSpringStartNanos = 0L
    private var swipeVelocityTracker: VelocityTracker? = null
    private var swipeDownX = 0f
    private var swipeDownY = 0f
    private var dragAnchorX = 0f
    private var dragAnchorOffsetPx = 0f
    private var hasMovedSinceDown = false
    private var caughtSettlingOnDown = false

    private val coverSpringFrameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            val spring = activeCoverSpring ?: return
            if (isDestroyed || isFinishing) {
                activeCoverSpring = null
                isCoverSettling = false
                return
            }
            val elapsedSec = ((frameTimeNanos - coverSpringStartNanos).coerceAtLeast(0L)) / 1_000_000_000f
            val sample = spring.sample(elapsedSec)
            coverSwipeOffsetPx = sample.position
            applyCarouselTransforms(sample.position)

            if (sample.settled) {
                activeCoverSpring = null
                isCoverSettling = false
                completeCoverSwipeSettle()
            } else {
                Choreographer.getInstance().postFrameCallback(this)
            }
        }
    }

    private val heroOutlineProvider = DynamicRoundRectOutlineProvider()
    private val sheetOutlineProvider = SheetRectOutlineProvider()
    private var activeHeroRect: HeroRect? = null
    private var activeHeroVisualRadiusPx: Float = 0f
    private var activeHeroElevationPx: Float = 0f
    private var enterPreDrawListener: ViewTreeObserver.OnPreDrawListener? = null
    private var pullDismissSession: CollapseTransitionSession? = null
    private var pullDismissProgress: Float = 0f

    private inner class CollapseTransitionSession(
        val heroView: View,
        val fromCoverRect: HeroRect,
        val toCoverRect: HeroRect,
        val baseW: Float,
        val baseH: Float,
        val fromRadiusPx: Float,
        val toRadiusPx: Float,
        val fromElevationPx: Float,
        val startSheetRect: HeroRect,
        val endSheetRect: HeroRect,
        val startBadgeAlpha: Float,
        val showAudioBadge: Boolean,
        val maxElevationPx: Float
    )

    private class DynamicRoundRectOutlineProvider(
        var cornerRadiusPx: Float = 0f
    ) : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            val w = view.width
            val h = view.height
            if (w <= 0 || h <= 0) return
            val clamped = cornerRadiusPx.coerceIn(0f, minOf(w, h) / 2f)
            outline.setRoundRect(0, 0, w, h, clamped)
            outline.alpha = 1f
        }
    }

    private class SheetRectOutlineProvider : ViewOutlineProvider() {
        var isCustomClip: Boolean = false
        var leftPx: Float = 0f
        var topPx: Float = 0f
        var rightPx: Float = 0f
        var bottomPx: Float = 0f
        var cornerRadiusPx: Float = 0f

        override fun getOutline(view: View, outline: Outline) {
            val w = view.width
            val h = view.height
            if (w <= 0 || h <= 0) return
            if (!isCustomClip) {
                outline.setRect(0, 0, w, h)
                outline.alpha = 1f
                return
            }
            val l = leftPx.toInt().coerceIn(0, w - 1)
            val t = kotlin.math.round(topPx).toInt().coerceIn(0, h - 1)
            val r = kotlin.math.ceil(rightPx.toDouble()).toInt().coerceIn(l + 1, w)
            val b = kotlin.math.ceil(bottomPx.toDouble()).toInt().coerceIn(t + 1, h)
            val rad = cornerRadiusPx.coerceIn(0f, minOf(r - l, b - t) / 2f)
            if (rad <= 0.5f) {
                outline.setRect(l, t, r, b)
            } else {
                outline.setRoundRect(l, t, r, b, rad)
            }
            outline.alpha = 1f
        }
    }

    private data class InterruptedHeroSnapshot(
        val rect: HeroRect,
        val visualRadiusPx: Float,
        val elevationPx: Float,
        val drawable: Drawable?
    )

    // Touch gesture helpers
    private var touchSlop = 0
    private var pullDownStartX = 0f
    private var pullDownStartY = 0f
    private var isDraggingDismiss = false
    private var pullVelocityTracker: VelocityTracker? = null

    private val waveformListener = AudioWaveformBus.Listener { levels ->
        binding.waveformView.post {
            if (!isDestroyed && !isFinishing) {
                binding.waveformView.updateLevels(levels)
            }
        }
    }

    private val verbatimFrameRunnable = object : Runnable {
        override fun run() {
            if (isDestroyed || isFinishing || !showingLyrics) {
                isVerbatimFrameLoopRunning = false
                return
            }
            val state = locator.playbackController.state.value
            val offsetMs = locator.playerPreferences.lyricOffsetMs.value
            val effectivePos = (locator.playbackController.currentPositionExactMs() + offsetMs).coerceAtLeast(0L)
            val activeLyrics = if (state.lyrics === lastRenderedLyrics || state.lyrics == lastRenderedLyrics) {
                displayLyrics
            } else {
                state.lyrics.withInterludes()
            }
            syncLyricHighlight(activeLyrics, effectivePos, state.isPlaying)
            if (state.isPlaying && activeLyrics.hasAnimatedContent) {
                lyricsAdapter.updateVerbatimPosition(effectivePos, binding.lyricsRecyclerView)
            }
            if (state.isPlaying) {
                binding.lyricsRecyclerView.postOnAnimation(this)
            } else {
                isVerbatimFrameLoopRunning = false
            }
        }
    }

    private val themeListener = CairnTheme.Listener {
        updateAmbientBackground(animate = false)
        val currentState = locator.playbackController.state.value
        updateTimerOrDownloadButton(currentState.currentTrack, locator.playbackController.sleepTimerMinutesRemaining.value)
        updatePlayModeButton(currentState)
        updateQualityIndicator(currentState.currentTrack)
        lastRenderedAudioBadgeKey = null
        updateCoverAudioBadge(currentState)
        updateFavoriteButton(currentState.currentTrack?.id, locator.repository.favoriteIds.value)
        val lyricsTintRes = if (showingLyrics) R.color.cairn_secondary else R.color.cairn_text_secondary
        binding.btnToggleLyrics.imageTintList = CairnTheme.colorStateList(this, lyricsTintRes)
        binding.btnAuthorizeLyrics.setTextColor(CairnTheme.color(this, R.color.cairn_primary))
        if (::lyricsAdapter.isInitialized) lyricsAdapter.notifyDataSetChanged()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableSeamlessEdgeToEdge()
        CairnMotion.configureNoSystemPlayerTransitions(this)
        CairnTheme.addListener(themeListener)

        touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        originRect = IntentCompat.getParcelableExtra(intent, CairnMotion.EXTRA_ORIGIN_RECT, Rect::class.java)
        originCardRect = IntentCompat.getParcelableExtra(intent, CairnMotion.EXTRA_ORIGIN_CARD_RECT, Rect::class.java)

        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.heroTransitionCard.outlineProvider = heroOutlineProvider
        binding.heroTransitionCard.clipToOutline = true
        binding.heroTransitionLayer.translationZ = 16f * resources.displayMetrics.density
        binding.playerSheet.outlineProvider = sheetOutlineProvider
        binding.playerSheet.clipToOutline = true
        binding.coverAudioBadge.setTag(R.id.cairn_theme_skip, true)
        binding.heroTransitionAudioBadge.setTag(R.id.cairn_theme_skip, true)
        binding.coverCard.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            captureRestCoverGeometryIfAtRest()
        }

        ViewCompat.setOnApplyWindowInsetsListener(binding.playerContentContainer) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        locator = CairnServiceLocator.get(this)
        locator.playbackController.ensureConnected()
        locator.playbackController.ensureLyricsLoaded()

        setupTopBar()
        setupResponsiveWaveformHeight()
        setupCoverGestures()
        setupLyricsView()
        setupControls()
        renderPlaybackState(locator.playbackController.state.value)
        applyPreferences(locator.playerPreferences)
        applyBottomCompactState(
            compact = showingLyrics && locator.playerPreferences.lyricsCompactControls.value,
            animate = false
        )
        observeState()

        if (savedInstanceState == null) {
            startEnterAnimation()
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if ((showingLyrics || lyricsToggleAnimator?.isRunning == true || lyricsToggleSession != null) && !isClosing) {
                    if (showingLyrics || lyricsTransitionProgress > 0.5f) {
                        showingLyrics = true
                        toggleLyricsPanel()
                    } else {
                        closePlayer()
                    }
                } else {
                    closePlayer()
                }
            }
        })
    }

    override fun onStart() {
        super.onStart()
        CairnTheme.setPlayerForeground(this, true)
        syncWaveformObserver()
        syncVerbatimFrameLoop()
        if (pendingSwipeDirection == 0 && !isCoverDragging && !isCoverSettling) {
            syncAdjacentCovers(locator.playbackController.state.value)
        }
        val state = locator.playbackController.state.value
        if (state.currentTrack?.isLocal == true && state.lyrics.isEmpty) {
            updateEmptyLyricsPrompt(state)
            if (locator.localLyricStorage.hasAnySidecarAccess()) {
                locator.playbackController.reloadLyrics()
            }
        }
    }

    override fun onStop() {
        CairnTheme.setPlayerForeground(this, false)
        finishCoverSwipeImmediately()
        CairnTheme.setCoverTransitionsDeferred(false)
        clearAdjacentCoverViews()
        stopVerbatimFrameLoop()
        detachWaveformObserver()
        super.onStop()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (handlePullToDismissTouch(ev)) {
            return true
        }
        if (handleCoverLyricsDragTouch(ev)) {
            return true
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun handlePullToDismissTouch(ev: MotionEvent): Boolean {
        if (!locator.playerPreferences.pullToDismissEnabled.value ||
            isClosing ||
            isCoverDragging ||
            isCoverSettling ||
            isDraggingLyricsToggle ||
            heroAnimator?.isRunning == true ||
            lyricsToggleAnimator?.isRunning == true ||
            lyricsToggleSession != null
        ) {
            return false
        }

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pullResetAnimator?.cancel()
                pullResetAnimator = null
                pullDownStartX = ev.rawX
                pullDownStartY = ev.rawY
                if (pullDismissSession != null) {
                    isDraggingDismiss = true
                    val density = resources.displayMetrics.density
                    val rootH = binding.playerRoot.height.toFloat().coerceAtLeast(1f)
                    val dragDistance = (rootH * 0.56f).coerceIn(240f * density, 440f * density)
                    pullDownStartY = ev.rawY - touchSlop - pullDismissProgress * dragDistance
                } else {
                    isDraggingDismiss = false
                }
                pullVelocityTracker?.recycle()
                pullVelocityTracker = VelocityTracker.obtain().apply { addMovement(ev) }
            }
            MotionEvent.ACTION_MOVE -> {
                pullVelocityTracker?.addMovement(ev)
                val dx = ev.rawX - pullDownStartX
                val dy = ev.rawY - pullDownStartY
                if (!isDraggingDismiss) {
                    if (dy > touchSlop * 1.4f &&
                        dy > abs(dx) * 1.35f &&
                        !isTouchInsideSeekBar(ev.rawX, ev.rawY) &&
                        (!showingLyrics || !binding.lyricsRecyclerView.canScrollVertically(-1) || isTouchOnTopBar(ev.rawY))
                    ) {
                        isDraggingDismiss = true
                        pullDownStartY = ev.rawY - touchSlop
                        val cancelEvent = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                        super.dispatchTouchEvent(cancelEvent)
                        cancelEvent.recycle()
                        if (pullDismissSession == null) {
                            pullDismissSession = beginInteractivePullDismissSession()
                        }
                    }
                }
                if (isDraggingDismiss) {
                    val density = resources.displayMetrics.density
                    val rootH = binding.playerRoot.height.toFloat().coerceAtLeast(1f)
                    val dragDistance = (rootH * 0.56f).coerceIn(240f * density, 440f * density)
                    val shift = (ev.rawY - pullDownStartY - touchSlop).coerceAtLeast(0f)
                    val session = pullDismissSession
                    if (session != null) {
                        pullDismissProgress = (shift / dragDistance).coerceIn(0f, 1f)
                        applyCollapseFrame(session, pullDismissProgress)
                    } else {
                        applyPullTranslation(shift)
                    }
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (isDraggingDismiss) {
                    pullVelocityTracker?.addMovement(ev)
                    pullVelocityTracker?.computeCurrentVelocity(1000)
                    val velocityY = pullVelocityTracker?.yVelocity ?: 0f
                    isDraggingDismiss = false
                    pullVelocityTracker?.recycle()
                    pullVelocityTracker = null

                    val session = pullDismissSession
                    if (session != null) {
                        val shouldDismiss = ev.actionMasked == MotionEvent.ACTION_UP &&
                            (pullDismissProgress >= 0.22f || velocityY > 850f)
                        if (shouldDismiss) {
                            isClosing = true
                            animateCollapseDismiss(session, startProgress = pullDismissProgress, velocityY = velocityY)
                        } else {
                            animatePullReset(pullDismissProgress)
                        }
                    } else {
                        val currentShift = binding.playerContentContainer.translationY
                        val thresholdPx = 120f * resources.displayMetrics.density
                        if (ev.actionMasked == MotionEvent.ACTION_UP &&
                            (currentShift > thresholdPx || velocityY > 1100f)
                        ) {
                            closePlayer()
                        } else {
                            animatePullReset(currentShift)
                        }
                    }
                    return true
                }
                pullVelocityTracker?.recycle()
                pullVelocityTracker = null
            }
        }
        return false
    }

    private fun isTouchInsideSeekBar(rawX: Float, rawY: Float): Boolean {
        val loc = IntArray(2)
        binding.playerSeekBar.getLocationOnScreen(loc)
        return rawX >= loc[0] && rawX <= loc[0] + binding.playerSeekBar.width &&
            rawY >= loc[1] && rawY <= loc[1] + binding.playerSeekBar.height
    }

    private fun isTouchOnTopBar(rawY: Float): Boolean {
        val loc = IntArray(2)
        binding.playerTopBar.getLocationOnScreen(loc)
        return rawY <= loc[1] + binding.playerTopBar.height
    }

    private fun isTouchInsideView(view: View, rawX: Float, rawY: Float): Boolean {
        if (!view.isShown || view.width <= 0 || view.height <= 0) return false
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        return rawX >= loc[0] && rawX <= loc[0] + view.width &&
            rawY >= loc[1] && rawY <= loc[1] + view.height
    }

    private fun handleCoverLyricsDragTouch(ev: MotionEvent): Boolean {
        if (isClosing ||
            isCoverDragging ||
            isCoverSettling ||
            isDraggingDismiss ||
            heroAnimator?.isRunning == true
        ) {
            if (isDraggingLyricsToggle) {
                resetLyricsDragTracking()
            }
            return false
        }

        val hasActiveTransition = lyricsToggleAnimator?.isRunning == true || lyricsToggleSession != null
        if (showingLyrics && !hasActiveTransition && !isDraggingLyricsToggle) {
            return false
        }

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lyricsDragStartX = ev.rawX
                lyricsDragStartY = ev.rawY
                isDraggingLyricsToggle = false
                canStartLyricsDragOnMove = !isTouchInsideSeekBar(ev.rawX, ev.rawY) &&
                    !isTouchInsideView(binding.bottomActionBar, ev.rawX, ev.rawY) &&
                    !isTouchOnTopBar(ev.rawY) &&
                    (!showingLyrics || hasActiveTransition)
                lyricsDragVelocityTracker?.recycle()
                lyricsDragVelocityTracker = if (canStartLyricsDragOnMove) {
                    VelocityTracker.obtain().apply { addMovement(ev) }
                } else {
                    null
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (!canStartLyricsDragOnMove && !isDraggingLyricsToggle) return false
                lyricsDragVelocityTracker?.addMovement(ev)
                val dx = ev.rawX - lyricsDragStartX
                val dy = ev.rawY - lyricsDragStartY
                if (!isDraggingLyricsToggle) {
                    val threshold = if (hasActiveTransition) touchSlop * 1.1f else touchSlop * 1.25f
                    val verticalEnough = if (hasActiveTransition) abs(dy) > threshold else dy < -threshold
                    if (verticalEnough && abs(dy) > abs(dx) * 1.25f && CairnMotion.areAnimatorsEnabled(this)) {
                        isDraggingLyricsToggle = true
                        lyricsToggleAnimator?.cancel()
                        lyricsToggleAnimator = null
                        compactControlsAnimator?.cancel()
                        compactControlsAnimator = null
                        pendingLyricsSessionCallback = null
                        lyricsDragBaseProgress = lyricsTransitionProgress
                        lyricsDragStartY = ev.rawY

                        val cancelEvent = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                        super.dispatchTouchEvent(cancelEvent)
                        cancelEvent.recycle()

                        ensureCoverLyricsSession { session ->
                            if (isDraggingLyricsToggle) {
                                applyCoverLyricsTransitionFrame(session, lyricsTransitionProgress)
                            }
                        }
                    }
                }
                if (isDraggingLyricsToggle) {
                    val dragDistancePx = (220f * resources.displayMetrics.density).coerceAtLeast(160f)
                    val targetProgress = (lyricsDragBaseProgress + (lyricsDragStartY - ev.rawY) / dragDistancePx)
                        .coerceIn(0f, 1f)
                    lyricsTransitionProgress = targetProgress
                    lyricsToggleSession?.let { session ->
                        applyCoverLyricsTransitionFrame(session, targetProgress)
                    }
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (isDraggingLyricsToggle) {
                    lyricsDragVelocityTracker?.addMovement(ev)
                    lyricsDragVelocityTracker?.computeCurrentVelocity(1000)
                    val velocityY = lyricsDragVelocityTracker?.yVelocity ?: 0f
                    resetLyricsDragTracking()

                    val density = resources.displayMetrics.density
                    val flingUpThreshold = -520f * density
                    val flingDownThreshold = 520f * density
                    val goToLyrics = when {
                        ev.actionMasked == MotionEvent.ACTION_CANCEL -> showingLyrics
                        velocityY < flingUpThreshold -> true
                        velocityY > flingDownThreshold -> false
                        else -> lyricsTransitionProgress >= 0.36f
                    }
                    animateLyricsTransitionTo(targetLyricsMode = goToLyrics, velocityY = velocityY)
                    return true
                }
                canStartLyricsDragOnMove = false
                lyricsDragVelocityTracker?.recycle()
                lyricsDragVelocityTracker = null
            }
        }
        return false
    }

    private fun resetLyricsDragTracking() {
        isDraggingLyricsToggle = false
        canStartLyricsDragOnMove = false
        lyricsDragVelocityTracker?.recycle()
        lyricsDragVelocityTracker = null
    }

    private fun applyPullTranslation(shiftY: Float) {
        binding.playerSheet.translationY = shiftY
    }

    private fun animatePullReset(startProgressOrY: Float) {
        pullResetAnimator?.cancel()
        val session = pullDismissSession
        if (session != null) {
            val startP = startProgressOrY.coerceIn(0f, 1f)
            var cancelled = false
            pullResetAnimator = ValueAnimator.ofFloat(startP, 0f).apply {
                duration = (240L * startP.coerceAtLeast(0.35f)).toLong().coerceIn(130L, 240L)
                interpolator = CairnMotion.decelerateInterpolator
                addUpdateListener { anim ->
                    pullDismissProgress = anim.animatedValue as Float
                    applyCollapseFrame(session, pullDismissProgress)
                }
                doOnCancel { cancelled = true }
                doOnEnd {
                    if (!cancelled) {
                        pullDismissProgress = 0f
                        pullDismissSession = null
                        CairnMotion.isPlayerTransitionRunning = false
                        CairnMotion.resetHostChrome()
                        CairnMotion.revealHeroReturnTarget()
                        resetCoverPresentation()
                        applyModeRestState(showingLyrics)
                    }
                }
                start()
            }
            return
        }

        pullResetAnimator = ValueAnimator.ofFloat(startProgressOrY, 0f).apply {
            duration = 220L
            interpolator = CairnMotion.standardInterpolator
            addUpdateListener { anim ->
                applyPullTranslation(anim.animatedValue as Float)
            }
            start()
        }
    }

    private fun setupTopBar() {
        binding.btnCollapsePlayer.setOnClickListener {
            closePlayer()
        }
        binding.headerLyricsMode.setOnClickListener {
            if (!isClosing && !isDraggingLyricsToggle &&
                (showingLyrics || lyricsToggleAnimator?.isRunning == true || lyricsToggleSession != null)
            ) {
                toggleLyricsPanel()
            }
        }
    }

    private fun setupResponsiveWaveformHeight() {
        val density = resources.displayMetrics.density
        val minHeight = (180 * density).toInt()
        val initialHeight = (resources.displayMetrics.heightPixels * 0.42f).toInt().coerceAtLeast(minHeight)
        val initialLp = binding.waveformView.layoutParams
        if (initialLp.height != initialHeight) {
            initialLp.height = initialHeight
        }
        binding.playerRoot.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            if (v.height <= 0) return@addOnLayoutChangeListener
            val targetH = (v.height * 0.42f).toInt().coerceAtLeast(minHeight)
            val lp = binding.waveformView.layoutParams
            if (lp.height != targetH) {
                lp.height = targetH
                binding.waveformView.layoutParams = lp
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupCoverGestures() {
        val flingVelocityThreshold = 360f * resources.displayMetrics.density

        binding.coverFrame.onInterceptTouch = onIntercept@{ ev ->
            if (!canHandleCoverGesture()) return@onIntercept false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    swipeDownX = ev.rawX
                    swipeDownY = ev.rawY
                    hasMovedSinceDown = false
                    caughtSettlingOnDown = false
                    swipeVelocityTracker?.recycle()
                    swipeVelocityTracker = VelocityTracker.obtain().apply { addMovement(ev) }

                    if (isCoverSettling) {
                        catchRunningCoverSpringOnDown()
                        caughtSettlingOnDown = true
                        return@onIntercept true
                    }
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    swipeVelocityTracker?.addMovement(ev)
                    val dx = ev.rawX - swipeDownX
                    val dy = ev.rawY - swipeDownY
                    if (!isCoverDragging && abs(dx) > touchSlop && abs(dx) > abs(dy) * 1.15f) {
                        beginCoverHorizontalDrag(ev.rawX)
                        return@onIntercept true
                    }
                    isCoverDragging
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!isCoverDragging && !caughtSettlingOnDown) {
                        recycleSwipeVelocityTracker()
                    }
                    false
                }
                else -> false
            }
        }

        binding.coverFrame.onTouch = onTouch@{ ev ->
            if (!canHandleCoverGesture() && !isCoverDragging) return@onTouch false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> true
                MotionEvent.ACTION_MOVE -> {
                    swipeVelocityTracker?.addMovement(ev)
                    val dxFromDown = ev.rawX - swipeDownX
                    val dyFromDown = ev.rawY - swipeDownY
                    if (abs(dxFromDown) > touchSlop || abs(dyFromDown) > touchSlop) {
                        hasMovedSinceDown = true
                    }
                    if (!isCoverDragging) {
                        if (abs(dxFromDown) > touchSlop && abs(dxFromDown) > abs(dyFromDown) * 1.15f) {
                            beginCoverHorizontalDrag(ev.rawX)
                        } else {
                            return@onTouch caughtSettlingOnDown
                        }
                    }
                    val rawOffset = dragAnchorOffsetPx + (ev.rawX - dragAnchorX)
                    coverSwipeOffsetPx = applyCarouselResistanceIfNeeded(rawOffset)
                    applyCarouselTransforms(coverSwipeOffsetPx)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    swipeVelocityTracker?.addMovement(ev)
                    swipeVelocityTracker?.computeCurrentVelocity(1000)
                    val vx = swipeVelocityTracker?.xVelocity ?: 0f
                    recycleSwipeVelocityTracker()

                    val wasDragging = isCoverDragging
                    val wasCaught = caughtSettlingOnDown
                    isCoverDragging = false
                    caughtSettlingOnDown = false

                    if (!wasDragging && !wasCaught) return@onTouch false

                    if (ev.actionMasked == MotionEvent.ACTION_CANCEL || (wasCaught && !hasMovedSinceDown)) {
                        settleCoverSpring(targetDirection = 0, velocityPxPerSec = 0f, isProgrammatic = false)
                        return@onTouch true
                    }

                    val stride = computeCoverStridePx()
                    val state = locator.playbackController.state.value
                    val direction = CoverSwipePhysics.decideTargetDirection(
                        offsetPx = coverSwipeOffsetPx,
                        velocityPxPerSec = vx,
                        stridePx = stride,
                        flingVelocityThresholdPxPerSec = flingVelocityThreshold,
                        canGoPrev = state.previousTrack != null,
                        canGoNext = state.nextTrack != null
                    )
                    settleCoverSpring(
                        targetDirection = direction,
                        velocityPxPerSec = vx,
                        isProgrammatic = false
                    )
                    true
                }
                else -> false
            }
        }

        binding.coverCard.setOnClickListener {
            if (!isClosing && !showingLyrics && !isCoverDragging && !isCoverSettling &&
                !isDraggingLyricsToggle && heroAnimator?.isRunning != true
            ) {
                toggleLyricsPanel()
            }
        }
    }

    private fun canHandleCoverGesture(): Boolean {
        return !isClosing &&
            !showingLyrics &&
            !isDraggingDismiss &&
            !isDraggingLyricsToggle &&
            lyricsToggleSession == null &&
            heroAnimator?.isRunning != true &&
            lyricsToggleAnimator?.isRunning != true
    }

    private fun recycleSwipeVelocityTracker() {
        swipeVelocityTracker?.recycle()
        swipeVelocityTracker = null
    }

    private fun beginCoverHorizontalDrag(pointerRawX: Float) {
        isCoverDragging = true
        hasMovedSinceDown = true
        dragAnchorX = pointerRawX
        dragAnchorOffsetPx = coverSwipeOffsetPx
        binding.coverFrame.parent?.requestDisallowInterceptTouchEvent(true)
        CairnTheme.setCoverTransitionsDeferred(true)
        syncAdjacentCovers(locator.playbackController.state.value)
    }

    private fun catchRunningCoverSpringOnDown() {
        Choreographer.getInstance().removeFrameCallback(coverSpringFrameCallback)
        activeCoverSpring = null
        isCoverSettling = false

        if (pendingSwipeDirection != 0) {
            val stride = computeCoverStridePx()
            val promotedOffset = CoverSwipePhysics.promotedOffsetAfterSwap(
                currentOffsetPx = coverSwipeOffsetPx,
                committedDirection = pendingSwipeDirection,
                stridePx = stride
            )
            promoteIncomingCoverAtRestOrInterrupt(direction = pendingSwipeDirection, moveCurrentToOpposite = true)
            coverSwipeOffsetPx = promotedOffset
            pendingSwipeDirection = 0
            pendingSwipeTargetTrackId = null
            val state = locator.playbackController.state.value
            syncAdjacentCovers(state)
            applyCarouselTransforms(coverSwipeOffsetPx)
        }

        isCoverDragging = true
        dragAnchorX = swipeDownX
        dragAnchorOffsetPx = coverSwipeOffsetPx
        binding.coverFrame.parent?.requestDisallowInterceptTouchEvent(true)
        CairnTheme.setCoverTransitionsDeferred(true)
    }

    private fun computeCoverStridePx(): Float {
        val containerW = binding.coverFrame.width.toFloat()
            .takeIf { it > 0f }
            ?: binding.playerRoot.width.toFloat()
            .takeIf { it > 0f }
            ?: resources.displayMetrics.widthPixels.toFloat()
        val coverW = binding.coverCard.width.toFloat()
            .takeIf { it > 0f }
            ?: (280f * resources.displayMetrics.density)
        val shadowMargin = 16f * resources.displayMetrics.density
        return CoverSwipePhysics.computeStridePx(containerW, coverW, shadowMargin)
    }

    private fun applyCarouselResistanceIfNeeded(rawOffsetPx: Float): Float {
        val state = locator.playbackController.state.value
        val maxOverscroll = binding.coverCard.width.toFloat()
            .takeIf { it > 0f }
            ?.times(0.32f)
            ?: (96f * resources.displayMetrics.density)
        return when {
            rawOffsetPx < 0f && state.nextTrack == null ->
                CoverSwipePhysics.applyBoundaryResistance(rawOffsetPx, maxOverscroll)
            rawOffsetPx > 0f && state.previousTrack == null ->
                CoverSwipePhysics.applyBoundaryResistance(rawOffsetPx, maxOverscroll)
            else -> rawOffsetPx
        }
    }

    private fun applyCarouselTransforms(offsetPx: Float) {
        val state = locator.playbackController.state.value
        val hasPrev = state.previousTrack != null || (pendingSwipeDirection == 1 && offsetPx > 0f)
        val hasNext = state.nextTrack != null || (pendingSwipeDirection == -1 && offsetPx < 0f)
        val frame = CoverSwipePhysics.evaluateCarousel(
            offsetPx = offsetPx,
            stridePx = computeCoverStridePx(),
            hasPrev = hasPrev,
            hasNext = hasNext
        )
        applyCardTransform(binding.coverCard, frame.current)
        applyCardTransform(binding.coverPrevCard, frame.prev)
        applyCardTransform(binding.coverNextCard, frame.next)
    }

    private fun applyCardTransform(card: MaterialCardView, transform: CoverSwipePhysics.CardTransform) {
        val targetVis = if (transform.visible) View.VISIBLE else View.INVISIBLE
        if (card.visibility != targetVis) {
            card.visibility = targetVis
        }
        val combinedScale = transform.scale * playPauseCoverScale
        if (transform.visible) {
            card.translationX = transform.translationX
            card.scaleX = combinedScale
            card.scaleY = combinedScale
            card.alpha = transform.alpha
        } else {
            card.translationX = 0f
            card.scaleX = playPauseCoverScale
            card.scaleY = playPauseCoverScale
            card.alpha = 1f
        }
    }

    private fun settleCoverSpring(
        targetDirection: Int,
        velocityPxPerSec: Float,
        isProgrammatic: Boolean
    ) {
        Choreographer.getInstance().removeFrameCallback(coverSpringFrameCallback)
        val stride = computeCoverStridePx()
        val state = locator.playbackController.state.value
        val targetOffset = when (targetDirection) {
            -1 -> -stride
            1 -> stride
            else -> 0f
        }

        if (targetDirection != 0) {
            val targetTrack = if (targetDirection == -1) state.nextTrack else state.previousTrack
            if (targetTrack == null) {
                settleCoverSpring(0, velocityPxPerSec, isProgrammatic = false)
                return
            }
            pendingSwipeDirection = targetDirection
            pendingSwipeTargetTrackId = targetTrack.id
            CairnTheme.setCoverTransitionsDeferred(true)
            if (targetDirection == -1) {
                locator.playbackController.skipToNext()
            } else {
                locator.playbackController.skipToPreviousTrack()
            }
        } else {
            pendingSwipeDirection = 0
            pendingSwipeTargetTrackId = null
        }

        if (!CairnMotion.areAnimatorsEnabled(this)) {
            coverSwipeOffsetPx = targetOffset
            activeCoverSpring = null
            isCoverSettling = false
            completeCoverSwipeSettle()
            return
        }

        val omega = when {
            isProgrammatic -> CoverSwipePhysics.PROGRAMMATIC_OMEGA
            targetDirection == 0 -> CoverSwipePhysics.SNAP_BACK_OMEGA
            else -> CoverSwipePhysics.SETTLE_OMEGA
        }
        activeCoverSpring = CoverSwipePhysics.CriticallyDampedSpring(
            startX = coverSwipeOffsetPx,
            targetX = targetOffset,
            initialVelocityPxPerSec = velocityPxPerSec,
            baseAngularFrequency = omega
        )
        coverSpringStartNanos = System.nanoTime()
        isCoverSettling = true
        Choreographer.getInstance().postFrameCallback(coverSpringFrameCallback)
    }

    private fun triggerProgrammaticCoverSwipe(goNext: Boolean) {
        val state = locator.playbackController.state.value
        val targetTrack = if (goNext) state.nextTrack else state.previousTrack
        if (!canHandleCoverGesture() || targetTrack == null || !CairnMotion.areAnimatorsEnabled(this)) {
            if (goNext) {
                locator.playbackController.skipToNext()
            } else {
                locator.playbackController.skipToPrevious()
            }
            return
        }
        if (isCoverDragging) return
        if (isCoverSettling) {
            finishCoverSwipeImmediately()
        }
        syncAdjacentCovers(locator.playbackController.state.value)
        coverSwipeOffsetPx = 0f
        settleCoverSpring(
            targetDirection = if (goNext) -1 else 1,
            velocityPxPerSec = 0f,
            isProgrammatic = true
        )
    }

    private fun completeCoverSwipeSettle() {
        val direction = pendingSwipeDirection
        pendingSwipeDirection = 0
        pendingSwipeTargetTrackId = null
        coverSwipeOffsetPx = 0f

        if (direction != 0) {
            promoteIncomingCoverAtRestOrInterrupt(direction = direction, moveCurrentToOpposite = false)
        }
        resetCarouselToRest()

        val state = locator.playbackController.state.value
        val currentTrack = state.currentTrack
        lastLoadedTrackId = currentTrack?.id
        locator.artworkLoader.cancelLoad(binding.miniHeaderCover)
        locator.artworkLoader.loadInto(
            imageView = binding.playerCover,
            track = currentTrack,
            sizePx = COVER_ARTWORK_SIZE_PX,
            clearOnPendingLoad = false
        ) { bitmap ->
            if (lastLoadedTrackId == currentTrack?.id) {
                applyMiniHeaderCover(bitmap)
            }
            extractColorForCover(currentTrack?.id, bitmap)
        }
        syncAdjacentCovers(state)
        CairnTheme.setCoverTransitionsDeferred(false)
    }

    private fun promoteIncomingCoverAtRestOrInterrupt(direction: Int, moveCurrentToOpposite: Boolean) {
        val incomingView = if (direction == -1) binding.playerCoverNext else binding.playerCoverPrev
        val oppositeView = if (direction == -1) binding.playerCoverPrev else binding.playerCoverNext
        val currentDrawable = binding.playerCover.drawable
        val incomingDrawable = incomingView.drawable

        locator.artworkLoader.cancelLoad(binding.playerCover)
        if (incomingDrawable != null) {
            binding.playerCover.setImageDrawable(incomingDrawable)
        }
        if (moveCurrentToOpposite && currentDrawable != null) {
            locator.artworkLoader.cancelLoad(oppositeView)
            oppositeView.setImageDrawable(currentDrawable)
            if (direction == -1) {
                boundPrevTrackId = lastLoadedTrackId
            } else {
                boundNextTrackId = lastLoadedTrackId
            }
        }
        lastLoadedTrackId = pendingSwipeTargetTrackId ?: locator.playbackController.state.value.currentTrack?.id
    }

    private fun resetCarouselToRest() {
        binding.coverCard.visibility = View.VISIBLE
        binding.coverCard.translationX = 0f
        binding.coverCard.scaleX = playPauseCoverScale
        binding.coverCard.scaleY = playPauseCoverScale
        binding.coverCard.cardElevation = currentRestCoverElevationPx()
        binding.coverCard.alpha = 1f

        binding.coverPrevCard.visibility = View.INVISIBLE
        binding.coverPrevCard.translationX = 0f
        binding.coverPrevCard.scaleX = playPauseCoverScale
        binding.coverPrevCard.scaleY = playPauseCoverScale
        binding.coverPrevCard.alpha = 1f

        binding.coverNextCard.visibility = View.INVISIBLE
        binding.coverNextCard.translationX = 0f
        binding.coverNextCard.scaleX = playPauseCoverScale
        binding.coverNextCard.scaleY = playPauseCoverScale
        binding.coverNextCard.alpha = 1f
    }

    private fun finishCoverSwipeImmediately() {
        Choreographer.getInstance().removeFrameCallback(coverSpringFrameCallback)
        activeCoverSpring = null
        recycleSwipeVelocityTracker()
        val wasActive = isCoverDragging || isCoverSettling || pendingSwipeDirection != 0 || coverSwipeOffsetPx != 0f
        isCoverDragging = false
        isCoverSettling = false
        caughtSettlingOnDown = false
        hasMovedSinceDown = false
        if (!wasActive) {
            CairnTheme.setCoverTransitionsDeferred(false)
            return
        }
        val direction = pendingSwipeDirection
        pendingSwipeDirection = 0
        pendingSwipeTargetTrackId = null
        coverSwipeOffsetPx = 0f

        if (direction != 0) {
            promoteIncomingCoverAtRestOrInterrupt(direction = direction, moveCurrentToOpposite = false)
        }
        resetCarouselToRest()
        val state = locator.playbackController.state.value
        val currentTrack = state.currentTrack
        lastLoadedTrackId = currentTrack?.id
        locator.artworkLoader.cancelLoad(binding.miniHeaderCover)
        locator.artworkLoader.loadInto(
            imageView = binding.playerCover,
            track = currentTrack,
            sizePx = COVER_ARTWORK_SIZE_PX,
            clearOnPendingLoad = false
        ) { bitmap ->
            if (lastLoadedTrackId == currentTrack?.id) {
                applyMiniHeaderCover(bitmap)
            }
            extractColorForCover(currentTrack?.id, bitmap)
        }
        syncAdjacentCovers(state)
        CairnTheme.setCoverTransitionsDeferred(false)
    }

    private fun syncAdjacentCovers(state: PlaybackUiState) {
        if (pendingSwipeDirection != 0) {
            state.previousTrack?.let { locator.artworkLoader.preload(it, COVER_ARTWORK_SIZE_PX) }
            state.nextTrack?.let { locator.artworkLoader.preload(it, COVER_ARTWORK_SIZE_PX) }
            return
        }
        val prevTrack = state.previousTrack
        val nextTrack = state.nextTrack
        if (prevTrack?.id != boundPrevTrackId) {
            boundPrevTrackId = prevTrack?.id
            bindNeighborCover(binding.playerCoverPrev, prevTrack)
        }
        if (nextTrack?.id != boundNextTrackId) {
            boundNextTrackId = nextTrack?.id
            bindNeighborCover(binding.playerCoverNext, nextTrack)
        }
        prevTrack?.let { locator.artworkLoader.preload(it, COVER_ARTWORK_SIZE_PX) }
        nextTrack?.let { locator.artworkLoader.preload(it, COVER_ARTWORK_SIZE_PX) }
    }

    private fun bindNeighborCover(imageView: ImageView, track: Track?) {
        if (track == null) {
            locator.artworkLoader.cancelLoad(imageView)
            imageView.setImageDrawable(null)
            return
        }
        locator.artworkLoader.loadInto(
            imageView = imageView,
            track = track,
            sizePx = COVER_ARTWORK_SIZE_PX
        )
    }

    private fun clearAdjacentCoverViews() {
        boundPrevTrackId = null
        boundNextTrackId = null
        locator.artworkLoader.cancelLoad(binding.playerCoverPrev)
        locator.artworkLoader.cancelLoad(binding.playerCoverNext)
        binding.playerCoverPrev.setImageDrawable(null)
        binding.playerCoverNext.setImageDrawable(null)
    }

    private fun setupLyricsView() {
        lyricsAdapter = LyricsAdapter(
            onLineClick = { line ->
                if (isClosing) return@LyricsAdapter
                if (locator.playerPreferences.tapLyricToSeek.value) {
                    if (displayLyrics.isSynced) {
                        val offset = locator.playerPreferences.lyricOffsetMs.value
                        clearManualLyricScroll()
                        locator.playbackController.seekTo((line.timestampMs - offset).coerceAtLeast(0L))
                    }
                } else {
                    toggleLyricsPanel()
                }
            },
            onLineLongClick = { line ->
                if (!line.isInterlude) {
                    showLyricLineActions(line)
                }
            }
        )
        binding.lyricsRecyclerView.layoutManager = LinearLayoutManager(this)
        binding.lyricsRecyclerView.itemAnimator = null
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

        binding.textNoLyrics.setOnClickListener {
            if (!isClosing && showingLyrics) toggleLyricsPanel()
        }
        binding.btnAuthorizeLyrics.setOnClickListener {
            showLocalLyricAccessDialog()
        }

        binding.btnSeekLyricLine.setOnClickListener {
            val targetMs = pendingSeekTimestampMs ?: return@setOnClickListener
            if (lastRenderedLyrics?.isSynced == true) {
                val offset = locator.playerPreferences.lyricOffsetMs.value
                locator.playbackController.seekTo((targetMs - offset).coerceAtLeast(0L))
            }
            clearManualLyricScroll()
        }

        binding.btnReturnCurrentLyric.setOnClickListener {
            clearManualLyricScroll()
            scrollToCurrentLyric(immediate = false)
        }

        binding.btnToggleLyricsExpand.setOnClickListener {
            val compact = locator.playerPreferences.toggleLyricsCompactControls()
            applyBottomCompactState(compact = showingLyrics && compact, animate = true)
        }

        binding.btnLyricsMore.setOnClickListener {
            showLyricsMoreMenu()
        }

        binding.btnToggleLyrics.setOnClickListener {
            if (!isClosing) toggleLyricsPanel()
        }
    }

    private fun enterManualLyricScroll() {
        lyricScrollResumeJob?.cancel()
        if (!isUserScrollingLyrics) {
            isUserScrollingLyrics = true
            binding.lyricSeekOverlay.visibility = View.VISIBLE
            binding.btnReturnCurrentLyric.visibility = View.VISIBLE
        }
    }

    private fun scheduleManualScrollAutoResume() {
        lyricScrollResumeJob?.cancel()
        lyricScrollResumeJob = lifecycleScope.launch {
            delay(MANUAL_SCROLL_RESUME_DELAY_MS)
            clearManualLyricScroll()
            scrollToCurrentLyric(immediate = false)
        }
    }

    private fun clearManualLyricScroll() {
        lyricScrollResumeJob?.cancel()
        lyricScrollResumeJob = null
        if (isUserScrollingLyrics) {
            isUserScrollingLyrics = false
            pendingSeekTimestampMs = null
            lyricsAdapter.setPreviewIndex(-1)
            binding.lyricSeekOverlay.visibility = View.GONE
            binding.btnReturnCurrentLyric.visibility = View.GONE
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
            val distance = abs(childCenter - centerY)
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
        CairnAlertDialogBuilder(this)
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

    private fun applyBottomCompactState(compact: Boolean, animate: Boolean) {
        val iconRes = if (compact) R.drawable.ic_unfold_more else R.drawable.ic_unfold_less
        binding.btnToggleLyricsExpand.setImageResource(iconRes)
        val tintRes = if (compact) R.color.cairn_secondary else R.color.cairn_text_secondary
        binding.btnToggleLyricsExpand.imageTintList = CairnTheme.colorStateList(this, tintRes)

        val targetFraction = if (compact) 1f else 0f
        if (!animate || !CairnMotion.areAnimatorsEnabled(this)) {
            compactControlsAnimator?.cancel()
            compactControlsAnimator = null
            applyCompactFraction(targetFraction)
            return
        }

        if (abs(currentCompactFraction - targetFraction) < 0.01f) {
            applyCompactFraction(targetFraction)
            return
        }
        compactControlsAnimator?.cancel()
        val startFraction = currentCompactFraction
        compactControlsAnimator = ValueAnimator.ofFloat(startFraction, targetFraction).apply {
            duration = 260L
            interpolator = CairnMotion.standardInterpolator
            addUpdateListener { anim ->
                applyCompactFraction(anim.animatedValue as Float)
            }
            start()
        }
    }

    private fun applyCompactFraction(fraction: Float) {
        currentCompactFraction = fraction.coerceIn(0f, 1f)
        val density = resources.displayMetrics.density

        val barFullHeight = (60f * density).toInt()
        val barHeight = (barFullHeight * (1f - currentCompactFraction)).toInt()
        val barLp = binding.bottomActionBar.layoutParams
        if (barLp.height != barHeight) {
            barLp.height = barHeight
            binding.bottomActionBar.layoutParams = barLp
        }
        binding.bottomActionBar.alpha = (1f - currentCompactFraction * 1.4f).coerceIn(0f, 1f)
        binding.bottomActionBar.visibility = if (barHeight <= 1) View.GONE else View.VISIBLE

        val seekPadTop = lerp(4f * density, 0f, currentCompactFraction).toInt()
        binding.seekSection.setPadding(
            binding.seekSection.paddingLeft,
            seekPadTop,
            binding.seekSection.paddingRight,
            0
        )
        val transportPadTop = lerp(4f * density, 0f, currentCompactFraction).toInt()
        val transportPadBottom = lerp(8f * density, 4f * density, currentCompactFraction).toInt()
        binding.transportSection.setPadding(
            binding.transportSection.paddingLeft,
            transportPadTop,
            binding.transportSection.paddingRight,
            transportPadBottom
        )
        val fabScale = lerp(1f, 0.88f, currentCompactFraction)
        binding.fabPlayPause.scaleX = fabScale
        binding.fabPlayPause.scaleY = fabScale
    }

    private data class TextAnchor(
        val centerX: Float,
        val centerY: Float,
        val textSizePx: Float
    )

    private inner class CoverLyricsTransitionSession(
        val fromCoverRect: HeroRect,
        val toCoverRect: HeroRect,
        val baseW: Float,
        val baseH: Float,
        val fromRadiusPx: Float,
        val toRadiusPx: Float,
        val fromElevationPx: Float,
        val titleFrom: TextAnchor?,
        val titleTo: TextAnchor?,
        val artistFrom: TextAnchor?,
        val artistTo: TextAnchor?,
        val compactControlsEnabled: Boolean
    )

    private fun currentRestCoverElevationPx(): Float {
        val density = resources.displayMetrics.density
        val fraction = ((playPauseCoverScale - PAUSED_COVER_SCALE) /
            (PLAYING_COVER_SCALE - PAUSED_COVER_SCALE)).coerceIn(0f, 1f)
        return lerp(PAUSED_COVER_ELEVATION_DP, PLAYING_COVER_ELEVATION_DP, fraction) * density
    }

    private fun unscaledLayoutRectInRoot(view: View): HeroRect? {
        if (view.width <= 0 || view.height <= 0 || !view.isAttachedToWindow) return null
        var left = 0f
        var top = 0f
        var current: View? = view
        while (current != null && current !== binding.playerRoot) {
            left += current.left.toFloat()
            top += current.top.toFloat()
            current = current.parent as? View
        }
        if (current !== binding.playerRoot) return null
        return HeroRect(left, top, left + view.width.toFloat(), top + view.height.toFloat())
    }

    private fun scaledRectAroundCenter(rect: HeroRect, scale: Float): HeroRect {
        val cx = rect.centerX
        val cy = rect.centerY
        val halfW = (rect.width * scale) / 2f
        val halfH = (rect.height * scale) / 2f
        return HeroRect(cx - halfW, cy - halfH, cx + halfW, cy + halfH)
    }

    private fun captureRestCoverGeometryIfAtRest() {
        if (showingLyrics ||
            currentCompactFraction >= 0.01f ||
            isCoverDragging ||
            isCoverSettling ||
            isDraggingLyricsToggle ||
            lyricsToggleSession != null ||
            lyricsToggleAnimator?.isRunning == true ||
            heroAnimator?.isRunning == true ||
            isClosing ||
            binding.coverPanel.visibility != View.VISIBLE
        ) {
            return
        }
        unscaledLayoutRectInRoot(binding.coverCard)?.let {
            cachedRestCoverUnscaledRect = it
        }
        captureTextAnchor(binding.playerTitle)?.let { cachedRestTitleAnchor = it }
        captureTextAnchor(binding.playerArtist)?.let { cachedRestArtistAnchor = it }
    }

    private fun restingCoverUnscaledRectInRoot(): HeroRect {
        if (binding.coverPanel.visibility != View.GONE && currentCompactFraction < 0.01f) {
            unscaledLayoutRectInRoot(binding.coverCard)?.let {
                cachedRestCoverUnscaledRect = it
                return it
            }
        }
        cachedRestCoverUnscaledRect?.let { return it }
        return unscaledLayoutRectInRoot(binding.coverCard) ?: viewRectInRoot(binding.coverCard)
    }

    private fun restingCoverRectInRoot(scale: Float = playPauseCoverScale): HeroRect {
        return scaledRectAroundCenter(restingCoverUnscaledRectInRoot(), scale)
    }

    private fun updateCoverPlayStateScale(isPlayingUi: Boolean, animate: Boolean) {
        val targetScale = if (isPlayingUi) PLAYING_COVER_SCALE else PAUSED_COVER_SCALE
        coverPlayStateAnimator?.cancel()
        coverPlayStateAnimator = null

        val canApplyDirect = {
            !isCoverDragging &&
                !isCoverSettling &&
                !isDraggingLyricsToggle &&
                lyricsToggleSession == null &&
                lyricsToggleAnimator?.isRunning != true &&
                heroAnimator?.isRunning != true &&
                !isClosing
        }

        if (!animate || !CairnMotion.areAnimatorsEnabled(this)) {
            playPauseCoverScale = targetScale
            if (canApplyDirect()) {
                binding.coverCard.scaleX = playPauseCoverScale
                binding.coverCard.scaleY = playPauseCoverScale
                binding.coverCard.cardElevation = currentRestCoverElevationPx()
            }
            return
        }

        val startScale = playPauseCoverScale
        if (kotlin.math.abs(startScale - targetScale) < 0.001f) {
            playPauseCoverScale = targetScale
            if (canApplyDirect()) {
                binding.coverCard.scaleX = targetScale
                binding.coverCard.scaleY = targetScale
                binding.coverCard.cardElevation = currentRestCoverElevationPx()
            }
            return
        }

        coverPlayStateAnimator = ValueAnimator.ofFloat(startScale, targetScale).apply {
            duration = 240L
            interpolator = CairnMotion.standardInterpolator
            addUpdateListener { anim ->
                playPauseCoverScale = anim.animatedValue as Float
                if (canApplyDirect()) {
                    binding.coverCard.scaleX = playPauseCoverScale
                    binding.coverCard.scaleY = playPauseCoverScale
                    binding.coverCard.cardElevation = currentRestCoverElevationPx()
                }
            }
            start()
        }
    }

    private fun toggleLyricsPanel() {
        finishCoverSwipeImmediately()
        if (heroAnimator?.isRunning == true) {
            cancelPlayerAnimators()
            resetCoverPresentation()
        }
        resetLyricsDragTracking()

        animateLyricsTransitionTo(targetLyricsMode = !showingLyrics, velocityY = 0f)
    }

    private fun animateLyricsTransitionTo(targetLyricsMode: Boolean, velocityY: Float = 0f) {
        lyricsToggleAnimator?.cancel()
        lyricsToggleAnimator = null
        compactControlsAnimator?.cancel()
        compactControlsAnimator = null

        showingLyrics = targetLyricsMode
        clearManualLyricScroll()

        val tintRes = if (showingLyrics) R.color.cairn_secondary else R.color.cairn_text_secondary
        binding.btnToggleLyrics.imageTintList = CairnTheme.colorStateList(this, tintRes)
        syncWaveformVisibilityAndObserver()
        syncVerbatimFrameLoop()

        if (!CairnMotion.areAnimatorsEnabled(this) ||
            binding.coverCard.width <= 0 ||
            binding.coverCard.height <= 0
        ) {
            finishCoverLyricsTransition(targetLyricsMode)
            if (targetLyricsMode) scrollToCurrentLyric(immediate = true)
            return
        }

        ensureCoverLyricsSession { session ->
            if (isClosing || isFinishing || isDestroyed || isDraggingLyricsToggle) return@ensureCoverLyricsSession
            val startP = lyricsTransitionProgress.coerceIn(0f, 1f)
            val endP = if (targetLyricsMode) 1f else 0f
            val distance = kotlin.math.abs(endP - startP)
            if (distance < 0.005f) {
                finishCoverLyricsTransition(targetLyricsMode)
                return@ensureCoverLyricsSession
            }

            val baseDuration = 320f * distance
            val speedFactor = (1f - (kotlin.math.abs(velocityY) / (3600f * resources.displayMetrics.density)))
                .coerceIn(0.65f, 1f)
            val animDuration = (baseDuration * speedFactor).toLong().coerceIn(130L, 320L)

            var cancelled = false
            lyricsToggleAnimator = ValueAnimator.ofFloat(startP, endP).apply {
                duration = animDuration
                interpolator = CairnMotion.standardInterpolator
                addUpdateListener { anim ->
                    applyCoverLyricsTransitionFrame(session, anim.animatedValue as Float)
                }
                doOnCancel { cancelled = true }
                doOnEnd {
                    if (!cancelled && !isFinishing && !isDestroyed && !isDraggingLyricsToggle) {
                        finishCoverLyricsTransition(targetLyricsMode)
                    }
                }
                start()
            }
        }
    }

    private fun ensureCoverLyricsSession(onReady: (CoverLyricsTransitionSession) -> Unit) {
        lyricsToggleSession?.let {
            onReady(it)
            return
        }
        pendingLyricsSessionCallback = onReady
        if (lyricsTogglePreDrawListener != null) return

        val density = resources.displayMetrics.density
        val initialP = lyricsTransitionProgress.coerceIn(0f, 1f)

        binding.coverPanel.visibility = View.VISIBLE
        binding.coverPanel.alpha = (1f - initialP * 2.4f).coerceIn(0f, 1f)
        binding.coverPanel.translationY = -18f * density * initialP

        binding.coverCard.visibility = View.VISIBLE
        binding.coverCard.translationX = 0f
        binding.coverCard.translationY = 0f
        binding.coverCard.scaleX = playPauseCoverScale
        binding.coverCard.scaleY = playPauseCoverScale

        binding.textSourceLabel.visibility = View.VISIBLE
        binding.textSourceLabel.alpha = (1f - initialP * 2.6f).coerceIn(0f, 1f)

        binding.headerLyricsMode.visibility = View.VISIBLE
        binding.headerLyricsMode.alpha = ((initialP - 0.06f) / 0.48f).coerceIn(0f, 1f)
        binding.miniHeaderCover.visibility = View.VISIBLE
        binding.miniHeaderCover.translationX = 0f
        binding.miniHeaderCover.translationY = 0f
        binding.miniHeaderCover.scaleX = 1f
        binding.miniHeaderCover.scaleY = 1f
        resetTextViewTransform(binding.miniHeaderTitle)
        resetTextViewTransform(binding.miniHeaderArtist)
        resetTextViewTransform(binding.playerTitle)
        resetTextViewTransform(binding.playerArtist)

        binding.lyricsPanel.visibility = View.VISIBLE
        binding.lyricsPanel.alpha = ((initialP - 0.16f) / 0.84f).coerceIn(0f, 1f)
        binding.lyricsPanel.translationY = lerp(32f * density, 0f, initialP)

        val listener = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (isClosing || isFinishing || isDestroyed) {
                    clearLyricsTogglePreDrawListener()
                    return true
                }
                val pendingLayout = binding.playerRoot.isLayoutRequested ||
                    binding.coverPanel.isLayoutRequested ||
                    binding.coverCard.isLayoutRequested ||
                    binding.headerLyricsMode.isLayoutRequested ||
                    binding.miniHeaderCover.isLayoutRequested
                if (pendingLayout ||
                    binding.headerLyricsMode.width <= 0 ||
                    binding.miniHeaderCover.width <= 0 ||
                    binding.coverCard.width <= 0
                ) {
                    return false
                }
                clearLyricsTogglePreDrawListener()

                if (initialP <= 0.01f) {
                    scrollLyricsToActiveSync()
                }

                val unscaledCoverRect = restingCoverUnscaledRectInRoot()
                val fromCoverRect = scaledRectAroundCenter(unscaledCoverRect, playPauseCoverScale)
                val toCoverRect = unscaledLayoutRectInRoot(binding.miniHeaderCover)
                    ?: viewRectInRoot(binding.miniHeaderCover)
                val baseW = unscaledCoverRect.width.coerceAtLeast(1f)
                val baseH = unscaledCoverRect.height.coerceAtLeast(1f)

                val titleFrom = cachedRestTitleAnchor?.takeIf { initialP > 0.05f }
                    ?: captureTextAnchor(binding.playerTitle)
                val titleTo = captureTextAnchor(binding.miniHeaderTitle)
                val artistFrom = cachedRestArtistAnchor?.takeIf { initialP > 0.05f }
                    ?: captureTextAnchor(binding.playerArtist)
                val artistTo = captureTextAnchor(binding.miniHeaderArtist)
                configureLeftPivot(binding.miniHeaderTitle)
                configureLeftPivot(binding.miniHeaderArtist)

                val coverDrawable = binding.playerCover.drawable ?: binding.miniHeaderCover.drawable
                binding.heroTransitionImage.setImageDrawable(coverDrawable)
                syncHeroAudioBadge(visible = true)
                prepareHeroCard(baseW, baseH)
                binding.coverCard.visibility = View.INVISIBLE
                binding.miniHeaderCover.visibility = View.INVISIBLE
                binding.heroTransitionLayer.visibility = View.VISIBLE

                val session = CoverLyricsTransitionSession(
                    fromCoverRect = fromCoverRect,
                    toCoverRect = toCoverRect,
                    baseW = baseW,
                    baseH = baseH,
                    fromRadiusPx = 8f * density * playPauseCoverScale,
                    toRadiusPx = 4f * density,
                    fromElevationPx = currentRestCoverElevationPx(),
                    titleFrom = titleFrom,
                    titleTo = titleTo,
                    artistFrom = artistFrom,
                    artistTo = artistTo,
                    compactControlsEnabled = locator.playerPreferences.lyricsCompactControls.value
                )
                lyricsToggleSession = session
                applyCoverLyricsTransitionFrame(session, lyricsTransitionProgress)
                val callback = pendingLyricsSessionCallback
                pendingLyricsSessionCallback = null
                callback?.invoke(session)
                return true
            }
        }
        lyricsTogglePreDrawListener = listener
        binding.playerRoot.viewTreeObserver.addOnPreDrawListener(listener)
    }

    private fun clearLyricsTogglePreDrawListener() {
        val listener = lyricsTogglePreDrawListener ?: return
        lyricsTogglePreDrawListener = null
        val vto = binding.playerRoot.viewTreeObserver
        if (vto.isAlive) {
            vto.removeOnPreDrawListener(listener)
        }
    }

    private fun applyCoverLyricsTransitionFrame(session: CoverLyricsTransitionSession, progress: Float) {
        val p = progress.coerceIn(0f, 1f)
        lyricsTransitionProgress = p
        val density = resources.displayMetrics.density
        binding.playerTopBar.translationZ = if (p > 0f) 16f * density else 0f

        val frame = HeroCoverTransitionMath.evaluateArcFrame(
            from = session.fromCoverRect,
            to = session.toCoverRect,
            baseWidth = session.baseW,
            baseHeight = session.baseH,
            fromRadiusPx = session.fromRadiusPx,
            toRadiusPx = session.toRadiusPx,
            t = p
        )
        val elevation = HeroCoverTransitionMath.exitElevation(session.fromElevationPx, 0f, p)
        applyHeroFrame(frame, elevation, PLAYING_COVER_ELEVATION_DP * density)
        binding.heroTransitionAudioBadge.alpha = (1f - p * 2.3f).coerceIn(0f, 1f)

        applyTextMorphArc(binding.miniHeaderTitle, session.titleFrom, session.titleTo, p)
        applyTextMorphArc(binding.miniHeaderArtist, session.artistFrom, session.artistTo, p)

        val outAlpha = (1f - p * 2.4f).coerceIn(0f, 1f)
        binding.coverPanel.alpha = outAlpha
        binding.coverPanel.translationY = -18f * density * p
        binding.textSourceLabel.alpha = (1f - p * 2.6f).coerceIn(0f, 1f)

        binding.headerLyricsMode.alpha = ((p - 0.06f) / 0.48f).coerceIn(0f, 1f)

        binding.lyricsPanel.alpha = ((p - 0.16f) / 0.84f).coerceIn(0f, 1f)
        binding.lyricsPanel.translationY = lerp(32f * density, 0f, p)

        if (session.compactControlsEnabled) {
            applyCompactFraction(p)
        }
    }

    private fun applyTextMorphArc(
        target: android.widget.TextView,
        from: TextAnchor?,
        to: TextAnchor?,
        t: Float
    ) {
        if (from == null || to == null) return
        val point = HeroCoverTransitionMath.evaluateQuadBezier(
            fromX = from.centerX,
            fromY = from.centerY,
            toX = to.centerX,
            toY = to.centerY,
            t = t
        )
        val startScale = (from.textSizePx / to.textSizePx.coerceAtLeast(1f)).coerceIn(0.4f, 2.5f)
        val scale = lerp(startScale, 1f, t)
        target.translationX = point.x - to.centerX
        target.translationY = point.y - to.centerY
        target.scaleX = scale
        target.scaleY = scale
    }

    private fun configureLeftPivot(tv: android.widget.TextView) {
        val contentW = (tv.width - tv.paddingLeft - tv.paddingRight).coerceAtLeast(0).toFloat()
        val measuredW = tv.paint.measureText(tv.text?.toString().orEmpty()).coerceAtMost(contentW)
        tv.pivotX = tv.paddingLeft + measuredW / 2f
        tv.pivotY = tv.height / 2f
    }

    private fun captureTextAnchor(tv: android.widget.TextView): TextAnchor? {
        val layoutRect = unscaledLayoutRectInRoot(tv) ?: return null
        val contentW = (tv.width - tv.paddingLeft - tv.paddingRight).coerceAtLeast(0).toFloat()
        val measuredW = tv.paint.measureText(tv.text?.toString().orEmpty()).coerceAtMost(contentW)
        val cx = layoutRect.left + tv.paddingLeft + measuredW / 2f
        val cy = layoutRect.centerY
        return TextAnchor(cx, cy, tv.textSize)
    }

    private fun scrollLyricsToActiveSync() {
        val state = locator.playbackController.state.value
        val activeLyrics = if (state.lyrics == lastRenderedLyrics) displayLyrics else state.lyrics.withInterludes()
        val effectivePos = (locator.playbackController.currentPositionExactMs() + locator.playerPreferences.lyricOffsetMs.value).coerceAtLeast(0L)
        val activeIndex = activeLyrics.findActiveIndexWithLead(effectivePos, LYRIC_TRANSITION_LEAD_MS)
        if (activeIndex < 0) return
        val lm = binding.lyricsRecyclerView.layoutManager as? LinearLayoutManager
        if (lm != null) {
            lm.scrollToPositionWithOffset(activeIndex, 0)
        } else {
            binding.lyricsRecyclerView.scrollToPosition(activeIndex)
        }
    }

    private fun finishCoverLyricsTransition(inLyricsMode: Boolean) {
        clearLyricsTogglePreDrawListener()
        pendingLyricsSessionCallback = null
        lyricsToggleSession = null
        lyricsToggleAnimator = null
        applyModeRestState(inLyricsMode)
        applyBottomCompactState(
            compact = inLyricsMode && locator.playerPreferences.lyricsCompactControls.value,
            animate = false
        )
    }

    private fun cancelLyricsToggleAnimator(resetState: Boolean = true) {
        clearLyricsTogglePreDrawListener()
        pendingLyricsSessionCallback = null
        lyricsToggleAnimator?.cancel()
        lyricsToggleAnimator = null
        resetLyricsDragTracking()
        lyricsToggleSession = null
        if (resetState) {
            applyModeRestState(showingLyrics)
        }
    }

    private fun applyModeRestState(inLyricsMode: Boolean) {
        val density = resources.displayMetrics.density
        lyricsToggleAnimator = null
        lyricsToggleSession = null
        lyricsTransitionProgress = if (inLyricsMode) 1f else 0f
        binding.playerTopBar.translationZ = 0f

        binding.heroTransitionLayer.visibility = View.INVISIBLE
        binding.heroTransitionImage.setImageDrawable(null)
        binding.heroTransitionAudioBadge.visibility = View.GONE
        binding.heroTransitionAudioBadge.alpha = 1f
        activeHeroRect = null
        activeHeroVisualRadiusPx = 0f
        activeHeroElevationPx = 0f

        binding.textSourceLabel.visibility = if (inLyricsMode) View.GONE else View.VISIBLE
        binding.textSourceLabel.alpha = 1f
        binding.headerLyricsMode.visibility = if (inLyricsMode) View.VISIBLE else View.GONE
        binding.headerLyricsMode.alpha = 1f

        binding.coverPanel.visibility = if (inLyricsMode) View.GONE else View.VISIBLE
        binding.coverPanel.alpha = 1f
        binding.coverPanel.translationY = 0f

        binding.lyricsPanel.visibility = if (inLyricsMode) View.VISIBLE else View.GONE
        binding.lyricsPanel.alpha = 1f
        binding.lyricsPanel.translationY = 0f

        binding.coverCard.visibility = View.VISIBLE
        binding.coverCard.translationX = 0f
        binding.coverCard.translationY = 0f
        binding.coverCard.scaleX = playPauseCoverScale
        binding.coverCard.scaleY = playPauseCoverScale
        binding.coverCard.translationZ = 0f
        binding.coverCard.radius = 8f * density
        binding.coverCard.cardElevation = currentRestCoverElevationPx()
        resetShadowColors(binding.coverCard)

        binding.miniHeaderCover.visibility = View.VISIBLE
        binding.miniHeaderCover.translationX = 0f
        binding.miniHeaderCover.translationY = 0f
        binding.miniHeaderCover.scaleX = 1f
        binding.miniHeaderCover.scaleY = 1f
        binding.miniHeaderCover.translationZ = 0f
        binding.miniHeaderCover.elevation = 0f
        resetShadowColors(binding.miniHeaderCover)

        resetTextViewTransform(binding.playerTitle)
        resetTextViewTransform(binding.playerArtist)
        resetTextViewTransform(binding.miniHeaderTitle)
        resetTextViewTransform(binding.miniHeaderArtist)

        binding.playerOnlineBadge.alpha = 1f
        binding.btnFavorite.alpha = 1f
        binding.btnToggleLyrics.alpha = 1f
        if (!inLyricsMode) {
            binding.coverCard.post { captureRestCoverGeometryIfAtRest() }
        }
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
        val activeLyrics = if (state.lyrics == lastRenderedLyrics) displayLyrics else state.lyrics.withInterludes()
        val effectivePos = (locator.playbackController.currentPositionExactMs() + locator.playerPreferences.lyricOffsetMs.value).coerceAtLeast(0L)
        val activeIndex = activeLyrics.findActiveIndexWithLead(effectivePos, LYRIC_TRANSITION_LEAD_MS)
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
        binding.fabPlayPause.setOnClickListener { locator.playbackController.togglePlayPause() }
        binding.btnNext.setOnClickListener { triggerProgrammaticCoverSwipe(goNext = true) }
        binding.btnPrev.setOnClickListener {
            if (!showingLyrics && locator.playbackController.currentPositionExactMs() <= 3_500L) {
                triggerProgrammaticCoverSwipe(goNext = false)
            } else {
                locator.playbackController.skipToPrevious()
            }
        }
        binding.btnPlayMode.setOnClickListener { locator.playbackController.cyclePlayMode() }
        binding.btnPlayMode.setOnLongClickListener {
            if (locator.playbackController.state.value.shuffleEnabled) {
                ShufflePreferenceDialog.show(
                    context = this,
                    prefs = locator.playerPreferences,
                    playbackController = locator.playbackController
                )
            } else {
                CairnFeedback.show(this, getString(R.string.shuffle_long_press_hint))
            }
            true
        }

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

        binding.textQualitySwitch.setOnClickListener {
            showQualitySwitchDialog()
        }

        binding.btnAudioDevice.setOnClickListener {
            AudioDeviceDialog.show(this)
        }

        binding.btnTrackInfo.setOnClickListener {
            val track = locator.playbackController.state.value.currentTrack ?: return@setOnClickListener
            TrackInfoDialog.show(
                context = this,
                scope = lifecycleScope,
                track = track,
                preferredQuality = locator.flavorCapabilities.onlineSourceEngine.getPreferredQuality()
            )
        }

        binding.btnTimerOrDownload.setOnClickListener {
            val track = locator.playbackController.state.value.currentTrack
            if (track != null && track.isOnline && locator.flavorCapabilities.isOnlineEnabled) {
                handleDownloadTrack(track)
            } else {
                SleepTimerDialog.show(this, locator.playbackController)
            }
        }

        binding.btnMore.setOnClickListener {
            showMainMoreMenu()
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

    private fun handleDownloadTrack(track: Track) {
        if (isDownloadingTrack) {
            CairnFeedback.show(this, "正在下载中，请稍候…")
            return
        }
        val matchedLocal = locator.repository.findMatchedLocalTrack(track)
        if (matchedLocal != null) {
            CairnFeedback.show(this, "该歌曲已下载并配对本地曲库")
            return
        }
        isDownloadingTrack = true
        val quality = locator.flavorCapabilities.onlineSourceEngine.getPreferredQuality()
        CairnFeedback.show(this, "开始下载「${track.title}」（${TrackInfoDialog.qualityDisplayName(quality)}）")
        lifecycleScope.launch {
            try {
                val res = locator.flavorCapabilities.onlineSourceEngine.downloadTrack(track, quality)
                res.onSuccess { result ->
                    if (result.alreadyExists) {
                        CairnFeedback.show(this@PlayerActivity, "文件已存在于 Music/Cairn")
                    } else {
                        locator.repository.scanLocalLibrary()
                        updateTimerOrDownloadButton(track, locator.playbackController.sleepTimerMinutesRemaining.value)
                        CairnFeedback.show(this@PlayerActivity, "已保存至 Music/Cairn 并写入在线配对备注")
                    }
                }.onFailure { err ->
                    CairnFeedback.show(this@PlayerActivity, err.message ?: "下载失败")
                }
            } finally {
                isDownloadingTrack = false
            }
        }
    }

    private fun showQualitySwitchDialog() {
        val qualities = listOf(
            OnlineSourceEngine.QUALITY_LOW,
            OnlineSourceEngine.QUALITY_STANDARD,
            OnlineSourceEngine.QUALITY_HIGH,
            OnlineSourceEngine.QUALITY_SUPER
        )
        val labels = qualities.map { TrackInfoDialog.qualityDisplayName(it) }.toTypedArray()
        val current = locator.flavorCapabilities.onlineSourceEngine.getPreferredQuality()
        val checkedIndex = qualities.indexOf(current).coerceAtLeast(1)

        CairnAlertDialogBuilder(this)
            .setTitle(R.string.title_select_quality)
            .setSingleChoiceItems(labels, checkedIndex) { dialog, which ->
                val chosen = qualities[which]
                dialog.dismiss()
                locator.playbackController.switchOnlineQuality(chosen) { switched ->
                    updateQualityIndicator(locator.playbackController.state.value.currentTrack)
                    if (switched) {
                        CairnFeedback.show(this, "已切换为${TrackInfoDialog.qualityDisplayName(chosen)}")
                    }
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showMainMoreMenu() {
        val track = locator.playbackController.state.value.currentTrack
        val prefs = locator.playerPreferences
        val statusLyricOn = locator.statusBarLyricController.isEnabled
        val dynamicBgOn = prefs.dynamicBackground.value
        val waveformMode = prefs.waveformDisplayMode.value
        val pullToDismissOn = prefs.pullToDismissEnabled.value
        val sleepMinutes = locator.playbackController.sleepTimerMinutesRemaining.value
        val isOnlineTrack = track?.isOnline == true && locator.flavorCapabilities.isOnlineEnabled

        val menu = TrackActionsHelper.createOverflowMenu(this, binding.btnMore)
        menu.addItem(R.string.action_add_to_playlist, enabled = track != null) {
            track?.let { TrackActionsHelper.showAddToPlaylistDialog(this, lifecycleScope, it) }
        }
        if (isOnlineTrack) {
            menu.addItem(
                if (sleepMinutes > 0) "定时关闭（剩余 ${sleepMinutes} 分钟）" else getString(R.string.action_timer)
            ) {
                SleepTimerDialog.show(this, locator.playbackController)
            }
        }
        menu.addItem(if (statusLyricOn) "状态栏歌词：开" else "状态栏歌词：关") {
            val enabled = locator.statusBarLyricController.toggle()
            CairnFeedback.show(
                this,
                if (enabled) "已开启状态栏歌词（Flyme 协议）" else "已关闭状态栏歌词"
            )
        }
        menu.addItem(if (dynamicBgOn) "背景封面取色：开" else "背景封面取色：关") {
            val enabled = prefs.toggleDynamicBackground()
            CairnFeedback.show(this, if (enabled) "已开启背景封面取色" else "已关闭背景封面取色")
        }
        menu.addItem("底部频谱图：${waveformMode.label}") {
            showWaveformModeDialog(prefs)
        }
        menu.addItem(if (pullToDismissOn) "下拉关闭播放页：开" else "下拉关闭播放页：关") {
            val enabled = prefs.togglePullToDismissEnabled()
            CairnFeedback.show(this, if (enabled) "已开启下拉关闭播放页" else "已关闭下拉关闭播放页")
        }
        menu.addItem(R.string.me_settings) {
            CairnMotion.startSlidePage(this, Intent(this, SettingsActivity::class.java))
        }
        menu.show()
    }

    private fun showLyricsMoreMenu() {
        val prefs = locator.playerPreferences
        val showTrans = prefs.showTranslation.value
        val dynamicBgOn = prefs.dynamicBackground.value
        val tapToSeek = prefs.tapLyricToSeek.value
        val offsetMs = prefs.lyricOffsetMs.value
        val offsetLabel = when {
            offsetMs == 0L -> "标准"
            offsetMs > 0L -> "+${String.format("%.1f", offsetMs / 1000f)}s"
            else -> "${String.format("%.1f", offsetMs / 1000f)}s"
        }

        val menu = TrackActionsHelper.createOverflowMenu(this, binding.btnLyricsMore)
        menu.addItem(if (showTrans) "歌词译文：开" else "歌词译文：关") {
            val show = prefs.toggleShowTranslation()
            CairnFeedback.show(this, if (show) "已显示歌词译文" else "已隐藏歌词译文")
        }
        menu.addItem(R.string.player_lyric_style_title) {
            LyricStyleDialog.show(this, prefs)
        }
        menu.addItem("歌词提前 0.5s（当前 $offsetLabel）") {
            val next = prefs.adjustLyricOffsetMs(500L)
            CairnFeedback.show(this, "歌词已提前（总偏移 ${formatOffsetLabel(next)}）")
        }
        menu.addItem("歌词延后 0.5s（当前 $offsetLabel）") {
            val next = prefs.adjustLyricOffsetMs(-500L)
            CairnFeedback.show(this, "歌词已延后（总偏移 ${formatOffsetLabel(next)}）")
        }
        if (offsetMs != 0L) {
            menu.addItem("重置歌词时间偏移") {
                prefs.setLyricOffsetMs(0L)
                CairnFeedback.show(this, "已重置歌词时间偏移")
            }
        }
        menu.addItem(if (tapToSeek) "单击歌词跳转进度：开" else "单击歌词跳转进度：关") {
            val enabled = prefs.toggleTapLyricToSeek()
            CairnFeedback.show(
                this,
                if (enabled) "单击歌词将跳转进度" else "单击歌词将返回封面"
            )
        }
        menu.addItem(if (dynamicBgOn) "背景封面取色：开" else "背景封面取色：关") {
            val enabled = prefs.toggleDynamicBackground()
            CairnFeedback.show(this, if (enabled) "已开启背景封面取色" else "已关闭背景封面取色")
        }
        menu.addItem("底部频谱图：${prefs.waveformDisplayMode.value.label}") {
            showWaveformModeDialog(prefs)
        }
        val currentTrack = locator.playbackController.state.value.currentTrack
        if (currentTrack != null && currentTrack.isLocal) {
            menu.addItem("导入本地歌词 (.yrc / .lrc)") {
                pendingImportTrackId = currentTrack.id
                importLyricLauncher.launch(arrayOf("*/*"))
            }
            if (locator.localLyricStorage.hasImportedLyric(currentTrack.id)) {
                menu.addItem("移除已导入歌词") {
                    locator.localLyricStorage.clearImportedLyric(currentTrack.id)
                    locator.playbackController.reloadLyrics()
                    CairnFeedback.show(this, "已恢复自动匹配歌词")
                }
            }
            menu.addItem("授权本地歌词目录") {
                authorizeLyricFolderLauncher.launch(
                    locator.localLyricStorage.buildInitialTreeUriForTrack(currentTrack)
                )
            }
        }
        menu.show()
    }

    private fun formatOffsetLabel(offsetMs: Long): String = when {
        offsetMs == 0L -> "0.0s"
        offsetMs > 0L -> "+${String.format("%.1f", offsetMs / 1000f)}s"
        else -> "${String.format("%.1f", offsetMs / 1000f)}s"
    }

    private fun showWaveformModeDialog(prefs: PlayerPreferences) {
        val modes = WaveformDisplayMode.entries
        val labels = modes.map { it.label }.toTypedArray()
        val currentIdx = modes.indexOf(prefs.waveformDisplayMode.value).coerceAtLeast(0)
        CairnAlertDialogBuilder(this)
            .setTitle(R.string.player_waveform_title)
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                prefs.setWaveformDisplayMode(modes[which])
                dialog.dismiss()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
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
                    locator.playbackController.sleepTimerMinutesRemaining.collect { minutes ->
                        updateTimerOrDownloadButton(locator.playbackController.state.value.currentTrack, minutes)
                    }
                }
                launch {
                    prefs.dynamicBackground.collect {
                        updateAmbientBackground()
                    }
                }
                launch {
                    prefs.waveformDisplayMode.collect {
                        syncWaveformVisibilityAndObserver()
                    }
                }
                launch {
                    prefs.showTranslation.collect {
                        applyPreferences(prefs)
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
                launch {
                    prefs.lyricOffsetMs.collect {
                        val state = locator.playbackController.state.value
                        val rawPos = if (state.isPlaying) {
                            locator.playbackController.currentPositionExactMs()
                        } else {
                            state.positionMs
                        }
                        val activeLyrics = if (state.lyrics === lastRenderedLyrics || state.lyrics == lastRenderedLyrics) {
                displayLyrics
            } else {
                state.lyrics.withInterludes()
            }
                        val effectivePos = (rawPos + it).coerceAtLeast(0L)
                        syncLyricHighlight(activeLyrics, effectivePos, state.isPlaying)
                        if (activeLyrics.hasAnimatedContent && showingLyrics) {
                            lyricsAdapter.updateVerbatimPosition(effectivePos, binding.lyricsRecyclerView)
                        }
                    }
                }
            }
        }
    }

    private fun applyPreferences(prefs: PlayerPreferences) {
        lyricsAdapter.updateDisplayOptions(
            fontSize = prefs.lyricFontSize.value,
            alignment = prefs.lyricAlignment.value,
            showTranslation = prefs.showTranslation.value
        )
        syncWaveformVisibilityAndObserver()
    }

    private fun renderPlaybackState(state: PlaybackUiState) {
        val track = state.currentTrack
        val trackId = track?.id
        val isPendingTarget = pendingSwipeDirection != 0 && trackId != null && trackId == pendingSwipeTargetTrackId
        if (pendingSwipeDirection != 0 && trackId != null && trackId != pendingSwipeTargetTrackId) {
            finishCoverSwipeImmediately()
        }

        if (trackId != lastRenderedTrackId) {
            lastRenderedTrackId = trackId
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

            updateQualityIndicator(track)
            updateTimerOrDownloadButton(track, locator.playbackController.sleepTimerMinutesRemaining.value)
            updateFavoriteButton(trackId, locator.repository.favoriteIds.value)
            loadTrackTechnicalInfo(track)
        }
        updateCoverAudioBadge(state)

        if (trackId != lastLoadedTrackId) {
            lastAppliedActiveIndex = -1
            if (isPendingTarget) {
                locator.artworkLoader.loadInto(
                    imageView = binding.miniHeaderCover,
                    track = track,
                    sizePx = COVER_ARTWORK_SIZE_PX,
                    clearOnPendingLoad = false
                )
                val previewView = if (pendingSwipeDirection == -1) binding.playerCoverNext else binding.playerCoverPrev
                if (previewView.drawable == null) {
                    locator.artworkLoader.loadInto(previewView, track, sizePx = COVER_ARTWORK_SIZE_PX)
                }
            } else {
                lastLoadedTrackId = trackId
                extractedAccentColor = null
                locator.artworkLoader.cancelLoad(binding.miniHeaderCover)
                var loadedCallbackRan = false
                locator.artworkLoader.loadInto(
                    imageView = binding.playerCover,
                    track = track,
                    sizePx = COVER_ARTWORK_SIZE_PX,
                    clearOnPendingLoad = false
                ) { bitmap ->
                    loadedCallbackRan = true
                    if (lastLoadedTrackId == trackId) {
                        applyMiniHeaderCover(bitmap)
                    }
                    if (bitmap != null && !bitmap.isRecycled &&
                        binding.heroTransitionLayer.visibility == View.VISIBLE &&
                        !isClosing
                    ) {
                        binding.heroTransitionImage.setImageBitmap(bitmap)
                    }
                    extractColorForCover(trackId, bitmap)
                }
                // Mirror any cached preview bitmap synchronously so header cover matches title immediately.
                if (!loadedCallbackRan) {
                    val preview = (binding.playerCover.drawable as? BitmapDrawable)?.bitmap
                    if (preview != null && !preview.isRecycled) {
                        applyMiniHeaderCover(preview)
                    }
                }
            }
        }

        syncAdjacentCovers(state)

        val isPlayingUi = state.isPlaying || state.isBuffering
        val firstPlayStateBind = lastRenderedIsPlayingUi == null
        if (isPlayingUi != lastRenderedIsPlayingUi) {
            lastRenderedIsPlayingUi = isPlayingUi
            binding.fabPlayPause.setImageResource(
                if (isPlayingUi) R.drawable.ic_pause else R.drawable.ic_play
            )
            updateCoverPlayStateScale(
                isPlayingUi = isPlayingUi,
                animate = !firstPlayStateBind &&
                    CairnMotion.areAnimatorsEnabled(this) &&
                    !isClosing &&
                    heroAnimator?.isRunning != true
            )
        }
        binding.waveformView.setPlaying(state.isPlaying)

        val durationMs = state.durationMs
        val duration = durationMs.coerceAtLeast(1L).toFloat()
        if (durationMs != lastRenderedDurationMs) {
            lastRenderedDurationMs = durationMs
            if (binding.playerSeekBar.valueTo != duration) {
                if (binding.playerSeekBar.value > duration) {
                    binding.playerSeekBar.value = 0f
                }
                binding.playerSeekBar.valueTo = duration
            }
            binding.textDuration.text = formatDurationMs(durationMs)
        }
        if (!isSeeking) {
            binding.playerSeekBar.value = state.positionMs.toFloat().coerceIn(0f, duration)
            val elapsedSec = state.positionMs.coerceAtLeast(0L) / 1000L
            if (elapsedSec != lastRenderedElapsedSec) {
                lastRenderedElapsedSec = elapsedSec
                binding.textElapsed.text = formatDurationMs(state.positionMs)
            }
        }

        val playModeKey = (if (state.shuffleEnabled) 1 shl 8 else 0) or state.repeatMode
        if (playModeKey != lastRenderedPlayModeKey) {
            lastRenderedPlayModeKey = playModeKey
            updatePlayModeButton(state)
        }

        if (state.lyrics != lastRenderedLyrics) {
            lastRenderedLyrics = state.lyrics
            displayLyrics = state.lyrics.withInterludes()
            lastAppliedActiveIndex = -1
            lyricsAdapter.submitLyrics(displayLyrics.lines)
            updateEmptyLyricsPrompt(state)
        } else if (state.lyrics.isEmpty) {
            updateEmptyLyricsPrompt(state)
        }

        val rawPos = if (state.isPlaying) {
            locator.playbackController.currentPositionExactMs()
        } else {
            state.positionMs
        }
        val effectivePos = (rawPos + locator.playerPreferences.lyricOffsetMs.value).coerceAtLeast(0L)
        syncLyricHighlight(displayLyrics, effectivePos, state.isPlaying)
        if (displayLyrics.hasAnimatedContent && showingLyrics && !isVerbatimFrameLoopRunning) {
            lyricsAdapter.updateVerbatimPosition(effectivePos, binding.lyricsRecyclerView)
        }
        syncVerbatimFrameLoop()

        state.lastError?.let { error ->
            CairnFeedback.show(this, error)
            locator.playbackController.clearError()
        }
    }

    private fun updateEmptyLyricsPrompt(state: PlaybackUiState) {
        if (!state.lyrics.isEmpty) {
            binding.emptyLyricsContainer.visibility = View.GONE
            return
        }
        binding.emptyLyricsContainer.visibility = View.VISIBLE
        val track = state.currentTrack
        val needsSidecarPerm = track != null && track.isLocal && !locator.localLyricStorage.hasAnySidecarAccess()
        if (needsSidecarPerm) {
            binding.textNoLyrics.text = "暂未读取到同目录歌词\nAndroid 存储权限默认限制读取 .yrc / .lrc 外挂文件"
            binding.btnAuthorizeLyrics.visibility = View.VISIBLE
            binding.btnAuthorizeLyrics.setTextColor(CairnTheme.color(this, R.color.cairn_primary))
        } else {
            binding.textNoLyrics.setText(R.string.no_lyrics)
            binding.btnAuthorizeLyrics.visibility = View.GONE
        }
    }

    private fun showLocalLyricAccessDialog() {
        val track = locator.playbackController.state.value.currentTrack
        val items = ArrayList<Pair<String, () -> Unit>>()
        if (locator.localLyricStorage.supportsAllFilesAccessRequest() &&
            !locator.localLyricStorage.hasAllFilesAccess()
        ) {
            items += "开启所有文件访问权限（自动读取全部目录 .yrc / .lrc）" to {
                openAllFilesAccessSettings()
            }
        }
        items += "授权本地歌词目录（选择音乐文件夹）" to {
            authorizeLyricFolderLauncher.launch(
                locator.localLyricStorage.buildInitialTreeUriForTrack(track)
            )
        }
        if (track != null && track.isLocal) {
            items += "手动导入本首歌词文件 (.yrc / .lrc)" to {
                pendingImportTrackId = track.id
                importLyricLauncher.launch(arrayOf("*/*"))
            }
        }
        val labels = items.map { it.first }.toTypedArray()
        CairnAlertDialogBuilder(this)
            .setTitle("读取本地外挂歌词")
            .setItems(labels) { _, which ->
                items.getOrNull(which)?.second?.invoke()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun openAllFilesAccessSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val pkgIntent = Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.parse("package:$packageName")
        )
        runCatching { startActivity(pkgIntent) }.onFailure {
            runCatching {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }.onFailure {
                CairnFeedback.show(this, "无法打开系统权限设置，请改用目录授权")
            }
        }
    }

    private fun updateQualityIndicator(track: Track?) {
        if (track != null && track.isOnline && locator.flavorCapabilities.isOnlineEnabled) {
            val quality = locator.flavorCapabilities.onlineSourceEngine.getPreferredQuality()
            binding.textQualitySwitch.text = "${TrackInfoDialog.qualityDisplayName(quality)} ▾"
            binding.textQualitySwitch.visibility = View.VISIBLE
        } else {
            binding.textQualitySwitch.visibility = View.GONE
        }
    }

    private fun loadTrackTechnicalInfo(track: Track?) {
        techInfoJob?.cancel()
        if (track == null || !track.isLocal || track.filePath.isNullOrBlank()) {
            loadedTechInfoTrackId = track?.id
            loadedTechInfo = null
            return
        }
        if (track.id == loadedTechInfoTrackId && loadedTechInfo != null) return
        loadedTechInfoTrackId = track.id
        loadedTechInfo = null
        val path = track.filePath
        techInfoJob = lifecycleScope.launch {
            val info = withContext(Dispatchers.IO) {
                CairnTrackMetadataTag.readTechnicalInfo(File(path))
            }
            if (!isDestroyed && !isFinishing && loadedTechInfoTrackId == track.id) {
                loadedTechInfo = info
                updateCoverAudioBadge(locator.playbackController.state.value)
            }
        }
    }

    private fun updateCoverAudioBadge(state: PlaybackUiState) {
        val track = state.currentTrack
        if (track == null) {
            lastRenderedAudioBadgeKey = null
            binding.coverAudioBadge.visibility = View.GONE
            return
        }
        val techInfo = if (loadedTechInfoTrackId == track.id) loadedTechInfo else null
        val liveFormat = state.audioFormat
        val preferredQuality = if (track.isOnline && locator.flavorCapabilities.isOnlineEnabled) {
            locator.flavorCapabilities.onlineSourceEngine.getPreferredQuality()
        } else {
            ""
        }
        val badgeKey = "${track.id}|${techInfo?.mimeType}|${techInfo?.sampleRateHz}|${techInfo?.bitDepth}|${techInfo?.bitrateKbps}|" +
            "${liveFormat?.mimeType}|${liveFormat?.sampleRateHz}|${liveFormat?.bitDepth}|${liveFormat?.bitrateKbps}|$preferredQuality"
        if (badgeKey == lastRenderedAudioBadgeKey) return
        lastRenderedAudioBadgeKey = badgeKey

        val badge = resolveAudioBadgeText(track, techInfo, liveFormat, preferredQuality)
        lastRenderedBadgeSpec = badge
        if (badge == null) {
            binding.coverAudioBadge.visibility = View.GONE
            binding.heroTransitionAudioBadge.visibility = View.GONE
            return
        }
        bindAudioBadgeViews(
            container = binding.coverAudioBadge,
            tierView = binding.textCoverAudioTier,
            specView = binding.textCoverAudioSpec,
            badge = badge
        )
    }

    private fun syncHeroAudioBadge(visible: Boolean) {
        val badge = lastRenderedBadgeSpec
        if (!visible || badge == null || binding.coverAudioBadge.visibility != View.VISIBLE) {
            binding.heroTransitionAudioBadge.visibility = View.GONE
            binding.heroTransitionAudioBadge.alpha = 1f
            return
        }
        bindAudioBadgeViews(
            container = binding.heroTransitionAudioBadge,
            tierView = binding.heroTextCoverAudioTier,
            specView = binding.heroTextCoverAudioSpec,
            badge = badge
        )
    }

    private fun bindAudioBadgeViews(
        container: LinearLayout,
        tierView: TextView,
        specView: TextView,
        badge: Triple<String, String, Boolean>
    ) {
        val (tierText, specText, isHiRes) = badge
        val density = resources.displayMetrics.density
        val cornerPx = 4f * density

        container.background = GradientDrawable().apply {
            cornerRadius = cornerPx
            setColor(Color.argb(176, 18, 20, 24))
        }
        tierView.background = GradientDrawable().apply {
            cornerRadius = cornerPx
            setColor(if (isHiRes) Color.rgb(232, 182, 74) else CairnTheme.color(this@PlayerActivity, R.color.cairn_secondary))
        }
        tierView.setTextColor(
            if (isHiRes) Color.rgb(28, 20, 6) else CairnTheme.color(this, R.color.cairn_on_secondary)
        )
        tierView.text = tierText

        if (specText.isNotEmpty()) {
            specView.visibility = View.VISIBLE
            specView.setTextColor(Color.argb(242, 255, 255, 255))
            specView.text = specText
        } else {
            specView.visibility = View.GONE
        }
        container.visibility = View.VISIBLE
    }

    private fun resolveAudioBadgeText(
        track: Track,
        techInfo: AudioTechnicalInfo?,
        liveFormat: PlaybackAudioFormat?,
        preferredQuality: String
    ): Triple<String, String, Boolean>? {
        val mime = liveFormat?.mimeType ?: techInfo?.mimeType ?: track.mimeType
        val sampleRateHz = liveFormat?.sampleRateHz?.takeIf { it > 0 } ?: techInfo?.sampleRateHz ?: 0
        val bitDepth = liveFormat?.bitDepth?.takeIf { it > 0 } ?: techInfo?.bitDepth ?: 0
        val bitrateKbps = liveFormat?.bitrateKbps?.takeIf { it > 0 }
            ?: techInfo?.bitrateKbps?.takeIf { it > 0 }
            ?: track.bitrateKbps

        val codec = resolveAudioCodecLabel(mime, track.filePath)
        val isLossless = codec in LOSSLESS_CODECS
        val isHiRes = isLossless && (sampleRateHz > 48_000 || bitDepth > 16)
        val tier = when {
            isHiRes -> "Hi-Res"
            isLossless || (track.isOnline && preferredQuality == OnlineSourceEngine.QUALITY_SUPER) -> "SQ"
            bitrateKbps >= 256 || (track.isOnline && preferredQuality == OnlineSourceEngine.QUALITY_HIGH) -> "HQ"
            codec.isNotEmpty() || track.isOnline -> "标准"
            else -> return null
        }

        val sampleRateStr = formatSampleRateKhz(sampleRateHz)
        val spec = when {
            isLossless -> listOfNotNull(
                codec,
                sampleRateStr,
                bitDepth.takeIf { it > 0 }?.let { "${it}bit" }
            ).joinToString(" ")
            codec.isNotEmpty() -> when {
                bitrateKbps > 0 -> "$codec ${bitrateKbps}kbps"
                sampleRateStr != null -> "$codec $sampleRateStr"
                else -> codec
            }
            track.isOnline -> TrackInfoDialog.qualityDisplayName(preferredQuality)
            else -> ""
        }
        return Triple(tier, spec, isHiRes)
    }

    private fun resolveAudioCodecLabel(mime: String?, filePath: String?): String {
        val m = mime?.lowercase(Locale.US).orEmpty()
        return when {
            m.contains("flac") -> "FLAC"
            m.contains("alac") -> "ALAC"
            m.contains("wav") || m.contains("pcm") || m.contains("audio/raw") -> "WAV"
            m.contains("ape") -> "APE"
            m.contains("dsd") || m.contains("dff") || m.contains("dsf") -> "DSD"
            m.contains("mpeg") || m.contains("mp3") -> "MP3"
            m.contains("mp4a") || m.contains("aac") -> "AAC"
            m.contains("opus") -> "OPUS"
            m.contains("vorbis") || m.contains("ogg") -> "OGG"
            !filePath.isNullOrBlank() -> when (filePath.substringAfterLast('.', "").lowercase(Locale.US)) {
                "flac" -> "FLAC"
                "m4a", "aac" -> "AAC"
                "mp3" -> "MP3"
                "wav" -> "WAV"
                "ogg" -> "OGG"
                "opus" -> "OPUS"
                "ape" -> "APE"
                "dsf", "dff" -> "DSD"
                else -> ""
            }
            else -> ""
        }
    }

    private fun formatSampleRateKhz(sampleRateHz: Int): String? {
        if (sampleRateHz <= 0) return null
        return if (sampleRateHz % 1000 == 0) {
            "${sampleRateHz / 1000}kHz"
        } else {
            String.format(Locale.US, "%.1fkHz", sampleRateHz / 1000.0)
        }
    }

    private fun updateTimerOrDownloadButton(track: Track?, sleepMinutes: Int) {
        if (track != null && track.isOnline && locator.flavorCapabilities.isOnlineEnabled) {
            binding.btnTimerOrDownload.setImageResource(R.drawable.ic_download)
            binding.btnTimerOrDownload.contentDescription = getString(R.string.cd_download_track)
            val matched = locator.repository.findMatchedLocalTrack(track) != null
            binding.btnTimerOrDownload.imageTintList = CairnTheme.colorStateList(
                this,
                if (matched) R.color.cairn_secondary else R.color.cairn_text_secondary
            )
        } else {
            binding.btnTimerOrDownload.setImageResource(R.drawable.ic_timer)
            binding.btnTimerOrDownload.contentDescription = getString(R.string.action_timer)
            binding.btnTimerOrDownload.imageTintList = CairnTheme.colorStateList(
                this,
                if (sleepMinutes > 0) R.color.cairn_secondary else R.color.cairn_text_secondary
            )
        }
    }

    private fun updatePlayModeButton(state: PlaybackUiState) {
        val (iconRes, tintRes) = when {
            state.shuffleEnabled -> R.drawable.ic_shuffle to R.color.cairn_secondary
            state.repeatMode == Player.REPEAT_MODE_ONE -> R.drawable.ic_repeat_one to R.color.cairn_secondary
            state.repeatMode == Player.REPEAT_MODE_ALL -> R.drawable.ic_repeat to R.color.cairn_secondary
            else -> R.drawable.ic_repeat to R.color.cairn_text_secondary
        }
        binding.btnPlayMode.setImageResource(iconRes)
        binding.btnPlayMode.imageTintList = CairnTheme.colorStateList(this, tintRes)
    }

    private fun syncLyricHighlight(lyrics: ParsedLyrics, effectivePositionMs: Long, isPlaying: Boolean) {
        val activeIndex = lyrics.findActiveIndexWithLead(effectivePositionMs, LYRIC_TRANSITION_LEAD_MS)
        val changed = lyricsAdapter.setActiveIndex(activeIndex)
        if (changed && activeIndex != lastAppliedActiveIndex) {
            lastAppliedActiveIndex = activeIndex
            if (showingLyrics && !isUserScrollingLyrics && activeIndex >= 0) {
                CairnMotion.smoothScrollToCenter(binding.lyricsRecyclerView, activeIndex)
            }
        }
        if (activeIndex >= 0 && lyrics.hasAnimatedContent && showingLyrics && !isPlaying) {
            lyricsAdapter.updateVerbatimPosition(effectivePositionMs, binding.lyricsRecyclerView)
        }
    }

    private fun syncVerbatimFrameLoop() {
        val state = locator.playbackController.state.value
        val shouldRun = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) &&
            showingLyrics &&
            state.isPlaying &&
            state.lyrics.isSynced
        if (shouldRun && !isVerbatimFrameLoopRunning) {
            isVerbatimFrameLoopRunning = true
            binding.lyricsRecyclerView.postOnAnimation(verbatimFrameRunnable)
        } else if (!shouldRun && isVerbatimFrameLoopRunning) {
            stopVerbatimFrameLoop()
        }
    }

    private fun stopVerbatimFrameLoop() {
        if (isVerbatimFrameLoopRunning) {
            binding.lyricsRecyclerView.removeCallbacks(verbatimFrameRunnable)
            isVerbatimFrameLoopRunning = false
        }
    }

    private fun applyMiniHeaderCover(bitmap: android.graphics.Bitmap?) {
        if (bitmap != null && !bitmap.isRecycled) {
            if ((binding.miniHeaderCover.drawable as? BitmapDrawable)?.bitmap !== bitmap) {
                binding.miniHeaderCover.setImageBitmap(bitmap)
            }
        } else {
            binding.miniHeaderCover.setImageResource(R.drawable.ic_album_placeholder)
        }
    }

    private fun extractColorForCover(trackId: String?, bitmap: android.graphics.Bitmap?) {
        CairnTheme.onCoverBitmap(bitmap, trackId = trackId, fromPlayer = true)
        colorExtractionJob?.cancel()
        if (bitmap == null || bitmap.isRecycled) {
            extractedAccentColor = null
            updateAmbientBackground(animate = true)
            return
        }
        val fallback = CairnTheme.color(this, R.color.cairn_primary)
        colorExtractionJob = lifecycleScope.launch {
            val color = withContext(Dispatchers.Default) {
                CoverColorExtractor.extractAccentColor(bitmap, fallback)
            }
            if (lastLoadedTrackId == trackId) {
                extractedAccentColor = color
                updateAmbientBackground(animate = true)
            }
        }
    }

    private fun updateAmbientBackground(animate: Boolean = false) {
        val enabled = locator.playerPreferences.dynamicBackground.value
        val accent = extractedAccentColor
        val themePrimary = CairnTheme.color(this, R.color.cairn_primary)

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
        val baseBg = CairnTheme.color(this, R.color.cairn_background)
        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

        val previousAccent = displayedAmbientAccentColor
        if (!animate || previousAccent == null || previousAccent == accent || !CairnMotion.areAnimatorsEnabled(this)) {
            ambientColorAnimator?.cancel()
            ambientColorAnimator = null
            applyAmbientGradientAccent(accent, baseBg, isNight)
            return
        }

        ambientColorAnimator?.cancel()
        ambientColorAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 280L
            interpolator = CairnMotion.standardInterpolator
            addUpdateListener { anim ->
                val blended = ColorUtils.blendARGB(previousAccent, accent, anim.animatedValue as Float)
                applyAmbientGradientAccent(blended, baseBg, isNight)
            }
            start()
        }
    }

    private fun applyAmbientGradientAccent(accentColor: Int, baseBackgroundColor: Int, isNightMode: Boolean) {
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

    private fun syncWaveformVisibilityAndObserver() {
        val visibleInMode = locator.playerPreferences.waveformDisplayMode.value.isVisibleIn(showingLyrics)
        binding.waveformView.visibility = if (visibleInMode) View.VISIBLE else View.GONE
        if (!visibleInMode) {
            binding.waveformView.reset()
        }
        syncWaveformObserver()
    }

    private fun syncWaveformObserver() {
        val shouldObserve = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) &&
            locator.playerPreferences.waveformDisplayMode.value.isVisibleIn(showingLyrics)
        if (shouldObserve && !isWaveformAttached) {
            binding.waveformView.attachBus(locator.waveformBus)
            locator.waveformBus.addListener(waveformListener)
            isWaveformAttached = true
        } else if (!shouldObserve && isWaveformAttached) {
            detachWaveformObserver()
        }
    }

    private fun detachWaveformObserver() {
        if (isWaveformAttached) {
            binding.waveformView.attachBus(null)
            locator.waveformBus.removeListener(waveformListener)
            isWaveformAttached = false
        }
    }

    private fun updateFavoriteButton(trackId: String?, favIds: Set<String>) {
        val isFav = trackId != null && favIds.contains(trackId)
        binding.btnFavorite.setImageResource(if (isFav) R.drawable.ic_favorite else R.drawable.ic_favorite_border)
        binding.btnFavorite.imageTintList = CairnTheme.colorStateList(
            this,
            if (isFav) R.color.cairn_favorite_active else R.color.cairn_text_secondary
        )
    }

    private fun startEnterAnimation() {
        if (!CairnMotion.areAnimatorsEnabled(this)) {
            CairnMotion.dismissOriginDialogSilently()
            return
        }
        val origin = originRect
        clearEnterPreDrawListener()
        var deferredFrames = 0
        val listener = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (isClosing || isFinishing || isDestroyed) {
                    clearEnterPreDrawListener()
                    return true
                }
                val needsLayout = binding.playerRoot.isLayoutRequested ||
                    binding.coverCard.isLayoutRequested ||
                    binding.coverCard.width <= 0 ||
                    binding.coverCard.height <= 0
                if (needsLayout && deferredFrames < 2) {
                    deferredFrames++
                    return false
                }
                clearEnterPreDrawListener()
                if (origin != null && !showingLyrics && binding.coverCard.width > 0 && binding.coverCard.height > 0) {
                    animateHeroEnter(origin)
                } else {
                    val startY = binding.playerRoot.height.toFloat()
                        .takeIf { it > 0f } ?: resources.displayMetrics.heightPixels.toFloat()
                    val views = sheetViews()
                    for (child in views) {
                        child.translationY = startY
                    }
                    heroAnimator?.cancel()
                    var cancelled = false
                    heroAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                        duration = CairnMotion.DURATION_PLAYER_ENTER
                        interpolator = CairnMotion.pageInterpolator
                        addUpdateListener { anim ->
                            val y = lerp(startY, 0f, anim.animatedValue as Float)
                            for (child in views) {
                                child.translationY = y
                            }
                        }
                        doOnCancel { cancelled = true }
                        doOnEnd {
                            if (!cancelled) {
                                CairnMotion.dismissOriginDialogSilently()
                                resetCoverPresentation()
                            }
                        }
                        start()
                    }
                }
                return true
            }
        }
        enterPreDrawListener = listener
        binding.playerRoot.viewTreeObserver.addOnPreDrawListener(listener)
    }

    private fun clearEnterPreDrawListener() {
        val listener = enterPreDrawListener ?: return
        enterPreDrawListener = null
        val vto = binding.playerRoot.viewTreeObserver
        if (vto.isAlive) {
            vto.removeOnPreDrawListener(listener)
        }
    }

    private fun animateHeroEnter(origin: Rect) {
        val density = resources.displayMetrics.density
        val startRadiusPx = 4f * density
        val endElevationPx = currentRestCoverElevationPx()

        val fromRect = screenRectToRoot(origin)
        val unscaledToRect = restingCoverUnscaledRectInRoot()
        val baseW = unscaledToRect.width.coerceAtLeast(1f)
        val baseH = unscaledToRect.height.coerceAtLeast(1f)

        seedHeroImageForEnter()
        syncHeroAudioBadge(visible = true)
        binding.heroTransitionAudioBadge.alpha = 0f
        prepareHeroCard(baseW, baseH)

        binding.coverCard.visibility = View.INVISIBLE
        binding.heroTransitionLayer.visibility = View.VISIBLE
        CairnMotion.isPlayerTransitionRunning = true
        CairnMotion.hideHeroOrigin()

        val rootW = binding.playerRoot.width.toFloat()
            .takeIf { it > 0f } ?: resources.displayMetrics.widthPixels.toFloat()
        val rootH = binding.playerRoot.height.toFloat()
            .takeIf { it > 0f } ?: resources.displayMetrics.heightPixels.toFloat()
        val canLiftMiniPlayer = originCardRect != null
        val startSheetRect = originCardRect?.let(::screenRectToRoot) ?: HeroRect(
            left = 0f,
            top = (fromRect.top - 16f * density).coerceIn(rootH * 0.64f, rootH * 0.86f),
            right = rootW,
            bottom = (fromRect.bottom + 16f * density).coerceIn(rootH * 0.78f, rootH)
        )
        val endSheetRect = HeroRect(0f, 0f, rootW, rootH)
        val maxMiniLiftPx = MAX_MINI_LIFT_DP * density
        val travelToTopPx = (startSheetRect.top - endSheetRect.top).coerceAtLeast(1f)
        val dockFadeOpenP = (maxMiniLiftPx / travelToTopPx).coerceIn(0.02f, 0.12f)
        CairnMotion.hostMiniPlayerSurfaceColor()?.let { color ->
            binding.sheetSurfaceOverlay.setBackgroundColor(color)
        }

        fun applyEnterProgress(openP: Float, elapsedFraction: Float) {
            val p = openP.coerceIn(0f, 1f)
            val currentTargetScale = playPauseCoverScale
            val toRect = scaledRectAroundCenter(unscaledToRect, currentTargetScale)
            val endRadiusPx = 8f * density * currentTargetScale
            val targetElevationPx = currentRestCoverElevationPx()

            val frame = HeroCoverTransitionMath.evaluateArcFrame(
                from = fromRect,
                to = toRect,
                baseWidth = baseW,
                baseHeight = baseH,
                fromRadiusPx = startRadiusPx,
                toRadiusPx = endRadiusPx,
                t = p,
                ctrlBiasX = HeroCoverTransitionMath.PLAYER_SHEET_ARC_CTRL_BIAS_X,
                ctrlBiasY = HeroCoverTransitionMath.PLAYER_SHEET_ARC_CTRL_BIAS_Y
            )

            val l = lerp(startSheetRect.left, endSheetRect.left, p)
            val top = lerp(startSheetRect.top, endSheetRect.top, p)
            val r = lerp(startSheetRect.right, endSheetRect.right, p)
            val navDockFrac = computeNavDockFraction(p)
            val bottom = lerp(startSheetRect.bottom, endSheetRect.bottom, navDockFrac)
            val miniLiftPx = if (canLiftMiniPlayer) {
                (startSheetRect.top - top).coerceIn(0f, maxMiniLiftPx)
            } else {
                0f
            }
            CairnMotion.updateHostChromeForPlayerProgress(navDockFrac, miniLiftPx)
            val sheetAlpha = HeroCoverTransitionMath.smoothstep(0f, dockFadeOpenP, p)
            val surfaceBlendAlpha = 1f - HeroCoverTransitionMath.smoothstep(0f, SURFACE_BLEND_END_FRACTION, elapsedFraction)
            val scrimAlpha = 0.32f * HeroCoverTransitionMath.smoothstep(0.05f, 0.85f, p)
            // Keep playerSheet flat so its downward spot shadow never spills over bottomNav.
            applySheetBoundsFrame(l, top, r, bottom, 0f, sheetAlpha, scrimAlpha, 0f, surfaceBlendAlpha)

            val contentY = top * 0.85f
            val contentAlpha = HeroCoverTransitionMath.smoothstep(0.42f, 0.88f, p)
            binding.playerContentContainer.translationY = contentY
            binding.playerContentContainer.alpha = contentAlpha
            binding.waveformView.translationY = contentY
            binding.waveformView.alpha = contentAlpha

            val elevation = HeroCoverTransitionMath.enterElevation(0f, targetElevationPx, p)
            applyHeroFrame(frame, elevation, endElevationPx.coerceAtLeast(targetElevationPx))
            if (binding.heroTransitionAudioBadge.visibility == View.VISIBLE) {
                binding.heroTransitionAudioBadge.alpha = HeroCoverTransitionMath.smoothstep(0.45f, 0.92f, p)
            }
        }
        applyEnterProgress(0f, 0f)

        heroAnimator?.cancel()
        var cancelled = false
        heroAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = CairnMotion.DURATION_PLAYER_ENTER
            interpolator = CairnMotion.pageInterpolator
            addUpdateListener { anim ->
                val elapsedFrac = if (anim.duration > 0L) {
                    (anim.currentPlayTime.toFloat() / anim.duration.toFloat()).coerceIn(0f, 1f)
                } else {
                    1f
                }
                applyEnterProgress(anim.animatedValue as Float, elapsedFrac)
            }
            doOnCancel { cancelled = true }
            doOnEnd {
                if (!cancelled) {
                    CairnMotion.isPlayerTransitionRunning = false
                    CairnMotion.resetHostChrome()
                    CairnMotion.revealHeroOrigin()
                    CairnMotion.dismissOriginDialogSilently()
                    resetCoverPresentation()
                    captureRestCoverGeometryIfAtRest()
                }
            }
            start()
        }
    }

    private fun closePlayer() {
        if (isClosing) return
        isClosing = true

        val interruptedHero = if (binding.heroTransitionLayer.visibility == View.VISIBLE && activeHeroRect != null) {
            InterruptedHeroSnapshot(
                rect = activeHeroRect!!,
                visualRadiusPx = activeHeroVisualRadiusPx,
                elevationPx = activeHeroElevationPx,
                drawable = binding.heroTransitionImage.drawable
            )
        } else {
            null
        }

        cancelPlayerAnimators(resetLyricsState = false)
        CairnMotion.revealHeroOrigin()
        CairnMotion.dismissOriginDialogSilently()

        if (!CairnMotion.areAnimatorsEnabled(this)) {
            CairnMotion.isPlayerTransitionRunning = false
            CairnMotion.revealHeroReturnTarget()
            finish()
            return
        }

        val session = createCollapseSession(interruptedHero = interruptedHero)
        if (session != null) {
            prepareCollapseSessionViews(session)
            animateCollapseDismiss(session, startProgress = 0f, velocityY = 0f)
        } else {
            val startY = binding.playerSheet.translationY
            val endY = binding.playerRoot.height.toFloat()
                .takeIf { it > 0f } ?: resources.displayMetrics.heightPixels.toFloat()
            var cancelled = false
            heroAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = CairnMotion.DURATION_PLAYER_EXIT
                interpolator = CairnMotion.playerExitInterpolator
                addUpdateListener { anim ->
                    binding.playerSheet.translationY = lerp(startY, endY, anim.animatedValue as Float)
                }
                doOnCancel { cancelled = true }
                doOnEnd {
                    if (!cancelled && !isFinishing && !isDestroyed) {
                        CairnMotion.isPlayerTransitionRunning = false
                        CairnMotion.revealHeroReturnTarget()
                        finish()
                    }
                }
                start()
            }
        }
    }

    private fun beginInteractivePullDismissSession(): CollapseTransitionSession? {
        if (!CairnMotion.areAnimatorsEnabled(this)) return null
        finishCoverSwipeImmediately()
        val session = createCollapseSession(interruptedHero = null) ?: return null
        prepareCollapseSessionViews(session)
        applyCollapseFrame(session, 0f)
        return session
    }

    private fun createCollapseSession(
        interruptedHero: InterruptedHeroSnapshot?
    ): CollapseTransitionSession? {
        val density = resources.displayMetrics.density
        val heroView = if (showingLyrics) binding.miniHeaderCover else binding.coverCard
        val canUseHero = interruptedHero != null ||
            (heroView.visibility == View.VISIBLE && heroView.width > 0 && heroView.height > 0)
        if (!canUseHero) return null

        val returnRect = CairnMotion.captureHeroReturnRect() ?: return null
        val returnCardRect = CairnMotion.captureHeroReturnCardRect()
        val toRect = screenRectToRoot(returnRect)
        val rootW = binding.playerRoot.width.toFloat()
            .takeIf { it > 0f } ?: resources.displayMetrics.widthPixels.toFloat()
        val rootH = binding.playerRoot.height.toFloat()
            .takeIf { it > 0f } ?: resources.displayMetrics.heightPixels.toFloat()

        val fromRect = interruptedHero?.rect ?: if (showingLyrics) {
            unscaledLayoutRectInRoot(binding.miniHeaderCover) ?: viewRectInRoot(heroView)
        } else {
            restingCoverRectInRoot()
        }
        val baseSizeRect = if (showingLyrics) fromRect else restingCoverUnscaledRectInRoot()
        val baseW = maxOf(baseSizeRect.width, toRect.width).coerceAtLeast(1f)
        val baseH = maxOf(baseSizeRect.height, toRect.height).coerceAtLeast(1f)

        val endSheetRect = returnCardRect?.let(::screenRectToRoot) ?: HeroRect(
            left = 0f,
            top = (toRect.top - 12f * density).coerceIn(rootH * 0.64f, rootH * 0.88f),
            right = rootW,
            bottom = (toRect.bottom + 12f * density).coerceIn(rootH * 0.78f, rootH)
        )

        return CollapseTransitionSession(
            heroView = heroView,
            fromCoverRect = fromRect,
            toCoverRect = toRect,
            baseW = baseW,
            baseH = baseH,
            fromRadiusPx = interruptedHero?.visualRadiusPx
                ?: if (showingLyrics) 4f * density else 8f * density * playPauseCoverScale,
            toRadiusPx = 4f * density,
            fromElevationPx = interruptedHero?.elevationPx
                ?: if (showingLyrics) 0f else binding.coverCard.cardElevation,
            startSheetRect = HeroRect(0f, 0f, rootW, rootH),
            endSheetRect = endSheetRect,
            startBadgeAlpha = if (!showingLyrics) binding.coverAudioBadge.alpha else 0f,
            showAudioBadge = !showingLyrics,
            maxElevationPx = 8f * density
        )
    }

    private fun prepareCollapseSessionViews(session: CollapseTransitionSession) {
        val drawable = if (showingLyrics) binding.miniHeaderCover.drawable else binding.playerCover.drawable
        if (binding.heroTransitionImage.drawable == null || drawable != null) {
            binding.heroTransitionImage.setImageDrawable(drawable)
        }
        CairnMotion.hostMiniPlayerSurfaceColor()?.let { color ->
            binding.sheetSurfaceOverlay.setBackgroundColor(color)
        }
        syncHeroAudioBadge(visible = session.showAudioBadge)
        prepareHeroCard(session.baseW, session.baseH)
        session.heroView.visibility = View.INVISIBLE
        binding.heroTransitionLayer.visibility = View.VISIBLE
        CairnMotion.isPlayerTransitionRunning = true
        CairnMotion.hideHeroReturnTarget()
    }

    private fun applyCollapseFrame(
        session: CollapseTransitionSession,
        collapseProgress: Float,
        surfaceBlendProgress: Float = collapseProgress
    ) {
        // Symmetric with animateHeroEnter: openP = 1 is fully open, openP = 0 is docked into MiniPlayer.
        val openP = (1f - collapseProgress).coerceIn(0f, 1f)
        val closeP = 1f - openP
        val density = resources.displayMetrics.density
        val maxMiniLiftPx = MAX_MINI_LIFT_DP * density
        val travelToTopPx = (session.endSheetRect.top - session.startSheetRect.top).coerceAtLeast(1f)
        val dockFadeOpenP = (maxMiniLiftPx / travelToTopPx).coerceIn(0.02f, 0.12f)

        val frame = HeroCoverTransitionMath.evaluateArcFrame(
            from = session.toCoverRect,
            to = session.fromCoverRect,
            baseWidth = session.baseW,
            baseHeight = session.baseH,
            fromRadiusPx = session.toRadiusPx,
            toRadiusPx = session.fromRadiusPx,
            t = openP,
            ctrlBiasX = HeroCoverTransitionMath.PLAYER_SHEET_ARC_CTRL_BIAS_X,
            ctrlBiasY = HeroCoverTransitionMath.PLAYER_SHEET_ARC_CTRL_BIAS_Y
        )

        val l = lerp(session.endSheetRect.left, session.startSheetRect.left, openP)
        val top = lerp(session.endSheetRect.top, session.startSheetRect.top, openP)
        val r = lerp(session.endSheetRect.right, session.startSheetRect.right, openP)
        val navDockFrac = computeNavDockFraction(openP)
        val bottom = lerp(session.endSheetRect.bottom, session.startSheetRect.bottom, navDockFrac)
        val miniLiftPx = (session.endSheetRect.top - top).coerceIn(0f, maxMiniLiftPx)
        CairnMotion.updateHostChromeForPlayerProgress(navDockFrac, miniLiftPx, collapseRevealProgress = surfaceBlendProgress)

        val sheetAlpha = HeroCoverTransitionMath.smoothstep(0f, dockFadeOpenP, openP)
        val surfaceBlendAlpha = HeroCoverTransitionMath.smoothstep(0f, SURFACE_BLEND_END_FRACTION, surfaceBlendProgress)
        val scrimAlpha = 0.32f * HeroCoverTransitionMath.smoothstep(0.05f, 0.85f, openP)
        // Keep playerSheet flat so its downward spot shadow never spills over bottomNav.
        applySheetBoundsFrame(l, top, r, bottom, 0f, sheetAlpha, scrimAlpha, 0f, surfaceBlendAlpha)

        val contentY = (top - session.startSheetRect.top) * 0.85f
        val contentAlpha = HeroCoverTransitionMath.smoothstep(0.42f, 0.88f, openP)
        binding.playerContentContainer.translationY = contentY
        binding.playerContentContainer.alpha = contentAlpha
        binding.waveformView.translationY = contentY
        binding.waveformView.alpha = contentAlpha

        val elevation = HeroCoverTransitionMath.exitElevation(session.fromElevationPx, 0f, closeP)
        applyHeroFrame(frame, elevation, session.maxElevationPx)
        if (session.showAudioBadge && binding.heroTransitionAudioBadge.visibility == View.VISIBLE) {
            binding.heroTransitionAudioBadge.alpha =
                (session.startBadgeAlpha * HeroCoverTransitionMath.smoothstep(0.45f, 0.92f, openP)).coerceIn(0f, 1f)
        }
    }

    private fun animateCollapseDismiss(
        session: CollapseTransitionSession,
        startProgress: Float,
        velocityY: Float
    ) {
        val startP = startProgress.coerceIn(0f, 1f)
        applyCollapseFrame(session, startP)

        val remaining = (1f - startP).coerceAtLeast(0.01f)
        val speedFactor = (1f - (abs(velocityY) / (3600f * resources.displayMetrics.density)))
            .coerceIn(0.60f, 1f)
        val animDuration = (CairnMotion.DURATION_PLAYER_EXIT * remaining * speedFactor)
            .toLong()
            .coerceIn(150L, CairnMotion.DURATION_PLAYER_EXIT)

        pullDismissSession = null
        pullDismissProgress = 0f
        var cancelled = false
        heroAnimator = ValueAnimator.ofFloat(startP, 1f).apply {
            duration = animDuration
            interpolator = if (startP > 0.05f) CairnMotion.decelerateInterpolator else CairnMotion.playerExitInterpolator
            addUpdateListener { anim ->
                val elapsedFrac = if (anim.duration > 0L) {
                    (anim.currentPlayTime.toFloat() / anim.duration.toFloat()).coerceIn(0f, 1f)
                } else {
                    1f
                }
                val blendProgress = lerp(startP, 1f, elapsedFrac)
                applyCollapseFrame(session, anim.animatedValue as Float, surfaceBlendProgress = blendProgress)
            }
            doOnCancel { cancelled = true }
            doOnEnd {
                if (!cancelled && !isFinishing && !isDestroyed) {
                    CairnMotion.isPlayerTransitionRunning = false
                    CairnMotion.resetHostChrome()
                    CairnMotion.revealHeroOrigin()
                    CairnMotion.revealHeroReturnTarget()
                    binding.playerRoot.postOnAnimation {
                        if (!isFinishing && !isDestroyed) {
                            finish()
                        }
                    }
                }
            }
            start()
        }
    }

    private fun seedHeroImageForEnter() {
        val current = binding.playerCover.drawable
        val seeded = if (current is BitmapDrawable) {
            current
        } else {
            CairnMotion.peekHeroOriginDrawable(this) ?: current
        }
        binding.heroTransitionImage.setImageDrawable(seeded)
    }

    private fun screenRectToRoot(rect: Rect): HeroRect {
        val rootLoc = IntArray(2)
        binding.playerRoot.getLocationOnScreen(rootLoc)
        return HeroRect(
            left = (rect.left - rootLoc[0]).toFloat(),
            top = (rect.top - rootLoc[1]).toFloat(),
            right = (rect.right - rootLoc[0]).toFloat(),
            bottom = (rect.bottom - rootLoc[1]).toFloat()
        )
    }

    private fun viewRectInRoot(view: View): HeroRect {
        val rootLoc = IntArray(2)
        val viewLoc = IntArray(2)
        binding.playerRoot.getLocationOnScreen(rootLoc)
        view.getLocationOnScreen(viewLoc)
        val left = (viewLoc[0] - rootLoc[0]).toFloat()
        val top = (viewLoc[1] - rootLoc[1]).toFloat()
        val w = view.width * view.scaleX
        val h = view.height * view.scaleY
        return HeroRect(
            left = left,
            top = top,
            right = left + w,
            bottom = top + h
        )
    }

    private fun prepareHeroCard(baseW: Float, baseH: Float) {
        val w = baseW.toInt().coerceAtLeast(1)
        val h = baseH.toInt().coerceAtLeast(1)
        val lp = binding.heroTransitionCard.layoutParams as FrameLayout.LayoutParams
        lp.gravity = Gravity.TOP or Gravity.START
        if (lp.width != w || lp.height != h) {
            lp.width = w
            lp.height = h
            binding.heroTransitionCard.layoutParams = lp
        }
        binding.heroTransitionCard.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)
        )
        binding.heroTransitionCard.layout(0, 0, w, h)
        binding.heroTransitionCard.pivotX = w / 2f
        binding.heroTransitionCard.pivotY = h / 2f
    }

    private fun applyHeroFrame(frame: HeroFrame, elevationPx: Float, maxElevationPx: Float) {
        val card = binding.heroTransitionCard
        card.translationX = frame.translationX
        card.translationY = frame.translationY
        card.scaleX = frame.scaleX
        card.scaleY = frame.scaleY
        heroOutlineProvider.cornerRadiusPx = frame.unscaledCornerRadiusPx
        card.invalidateOutline()
        applyHardwareShadow(card, elevationPx, maxElevationPx)

        activeHeroRect = frame.rect
        activeHeroVisualRadiusPx = frame.visualRadiusPx
        activeHeroElevationPx = elevationPx
    }

    private fun applyHardwareShadow(view: View, elevationPx: Float, maxElevationPx: Float) {
        val clampedElevation = elevationPx.coerceAtLeast(0f)
        view.translationZ = 0f
        if (view is MaterialCardView) {
            view.cardElevation = clampedElevation
        } else {
            view.elevation = clampedElevation
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val alpha = HeroCoverTransitionMath.shadowAlpha(clampedElevation, maxElevationPx)
            val shadowColor = alpha shl 24
            view.outlineAmbientShadowColor = shadowColor
            view.outlineSpotShadowColor = shadowColor
        }
    }

    private fun resetShadowColors(view: View) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            view.outlineAmbientShadowColor = Color.BLACK
            view.outlineSpotShadowColor = Color.BLACK
        }
    }

    private fun resetCoverPresentation() {
        val density = resources.displayMetrics.density
        binding.heroTransitionLayer.visibility = View.INVISIBLE
        binding.heroTransitionImage.setImageDrawable(null)
        binding.heroTransitionAudioBadge.visibility = View.GONE
        binding.heroTransitionAudioBadge.alpha = 1f
        activeHeroRect = null
        activeHeroVisualRadiusPx = 0f
        activeHeroElevationPx = 0f

        binding.coverCard.visibility = View.VISIBLE
        binding.coverCard.translationX = 0f
        binding.coverCard.translationY = 0f
        binding.coverCard.translationZ = 0f
        binding.coverCard.scaleX = playPauseCoverScale
        binding.coverCard.scaleY = playPauseCoverScale
        binding.coverCard.alpha = 1f
        binding.coverCard.radius = 8f * density
        binding.coverCard.cardElevation = currentRestCoverElevationPx()
        resetShadowColors(binding.coverCard)

        binding.coverPrevCard.visibility = View.INVISIBLE
        binding.coverPrevCard.translationX = 0f
        binding.coverPrevCard.scaleX = playPauseCoverScale
        binding.coverPrevCard.scaleY = playPauseCoverScale
        binding.coverPrevCard.alpha = 1f

        binding.coverNextCard.visibility = View.INVISIBLE
        binding.coverNextCard.translationX = 0f
        binding.coverNextCard.scaleX = playPauseCoverScale
        binding.coverNextCard.scaleY = playPauseCoverScale
        binding.coverNextCard.alpha = 1f

        binding.miniHeaderCover.visibility = View.VISIBLE
        binding.miniHeaderCover.translationZ = 0f
        binding.miniHeaderCover.elevation = 0f
        resetShadowColors(binding.miniHeaderCover)

        binding.playerBackdrop.translationY = 0f
        binding.playerBackdrop.alpha = 1f
        binding.dynamicBackgroundView.translationY = 0f
        binding.dynamicBackgroundView.alpha = 1f
        binding.waveformView.translationY = 0f
        binding.waveformView.alpha = 1f
        binding.playerContentContainer.translationY = 0f
        binding.playerContentContainer.alpha = 1f
        resetSheetBounds()
        for (v in secondaryEnterFadeViews()) {
            v.alpha = 1f
        }
        binding.coverAudioBadge.animate().cancel()
        binding.coverAudioBadge.alpha = 1f
    }

    private fun applySheetBoundsFrame(
        leftPx: Float,
        topPx: Float,
        rightPx: Float,
        bottomPx: Float,
        cornerRadiusPx: Float,
        alpha: Float,
        scrimAlpha: Float = 0f,
        elevationPx: Float = 0f,
        surfaceBlendAlpha: Float = 0f
    ) {
        sheetOutlineProvider.isCustomClip = true
        sheetOutlineProvider.leftPx = leftPx
        sheetOutlineProvider.topPx = topPx
        sheetOutlineProvider.rightPx = rightPx
        sheetOutlineProvider.bottomPx = bottomPx
        sheetOutlineProvider.cornerRadiusPx = cornerRadiusPx
        binding.playerSheet.alpha = alpha.coerceIn(0f, 1f)
        binding.playerSheet.elevation = elevationPx.coerceAtLeast(0f)
        binding.playerSheet.invalidateOutline()
        binding.sheetSurfaceOverlay.alpha = surfaceBlendAlpha.coerceIn(0f, 1f)
        binding.playerScrim.alpha = scrimAlpha.coerceIn(0f, 1f)
    }

    private fun resetSheetBounds() {
        sheetOutlineProvider.isCustomClip = false
        sheetOutlineProvider.cornerRadiusPx = 0f
        binding.playerSheet.translationY = 0f
        binding.playerSheet.alpha = 1f
        binding.playerSheet.elevation = 0f
        binding.playerSheet.invalidateOutline()
        binding.sheetSurfaceOverlay.alpha = 0f
        binding.playerScrim.alpha = 0f
    }

    private fun secondaryEnterFadeViews(): List<View> = listOf(
        binding.playerTopBar,
        binding.coverMetaGroup,
        binding.waveformView,
        binding.seekSection,
        binding.transportSection,
        binding.bottomActionBar
    )

    private fun sheetViews(): List<View> = listOf(binding.playerSheet)

    override fun finish() {
        super.finish()
        CairnMotion.finishNoSystemPlayerTransitions(this)
    }

    private fun cancelPlayerAnimators(resetLyricsState: Boolean = true) {
        clearEnterPreDrawListener()
        heroAnimator?.cancel()
        heroAnimator = null
        binding.heroTransitionLayer.visibility = View.INVISIBLE
        binding.heroTransitionImage.setImageDrawable(null)
        binding.heroTransitionAudioBadge.visibility = View.GONE
        binding.heroTransitionAudioBadge.alpha = 1f
        activeHeroRect = null
        activeHeroVisualRadiusPx = 0f
        activeHeroElevationPx = 0f
        compactControlsAnimator?.cancel()
        compactControlsAnimator = null
        coverPlayStateAnimator?.cancel()
        coverPlayStateAnimator = null
        pullResetAnimator?.cancel()
        pullResetAnimator = null
        pullDismissSession = null
        pullDismissProgress = 0f
        ambientColorAnimator?.cancel()
        ambientColorAnimator = null
        finishCoverSwipeImmediately()
        cancelLyricsToggleAnimator(resetState = resetLyricsState)
    }

    private fun computeNavDockFraction(openP: Float): Float = openP.coerceIn(0f, 1f)

    private fun lerp(start: Float, end: Float, fraction: Float): Float =
        start + (end - start) * fraction

    override fun onDestroy() {
        Choreographer.getInstance().removeFrameCallback(coverSpringFrameCallback)
        CairnTheme.setPlayerForeground(this, false)
        CairnTheme.setCoverTransitionsDeferred(false)
        CairnTheme.removeListener(themeListener)
        CairnMotion.isPlayerTransitionRunning = false
        CairnMotion.resetHostChrome()
        CairnMotion.revealHeroOrigin()
        CairnMotion.revealHeroReturnTarget()
        CairnMotion.dismissOriginDialogSilently()
        stopVerbatimFrameLoop()
        detachWaveformObserver()
        pullVelocityTracker?.recycle()
        pullVelocityTracker = null
        resetLyricsDragTracking()
        recycleSwipeVelocityTracker()
        colorExtractionJob?.cancel()
        techInfoJob?.cancel()
        lyricScrollResumeJob?.cancel()
        cancelPlayerAnimators()
        super.onDestroy()
    }

    companion object {
        private const val MANUAL_SCROLL_RESUME_DELAY_MS = 3500L
        private const val LYRIC_TRANSITION_LEAD_MS = 240L
        private const val COVER_ARTWORK_SIZE_PX = 640
        private const val PLAYING_COVER_SCALE = 1.0f
        private const val PAUSED_COVER_SCALE = 0.93f
        private const val PLAYING_COVER_ELEVATION_DP = 8f
        private const val PAUSED_COVER_ELEVATION_DP = 5f
        private const val MAX_MINI_LIFT_DP = 24f
        private const val SURFACE_BLEND_END_FRACTION = 0.45f
        private val LOSSLESS_CODECS = setOf("FLAC", "ALAC", "WAV", "APE", "DSD")
    }
}
