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
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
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
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.shape.ShapeAppearanceModel
import com.google.android.material.slider.Slider
import com.litho.cairn.R
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.artwork.CoverColorExtractor
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.data.model.MusicPlatform
import com.litho.cairn.data.model.Track
import com.litho.cairn.databinding.ActivityPlayerBinding
import com.litho.cairn.flavor.OnlineSourceEngine
import com.litho.cairn.lyrics.LyricLine
import com.litho.cairn.lyrics.ParsedLyrics
import com.litho.cairn.player.AudioWaveformBus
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

    private var heroAnimator: ValueAnimator? = null
    private var lyricsToggleAnimator: ValueAnimator? = null
    private var compactControlsAnimator: ValueAnimator? = null
    private var pullResetAnimator: ValueAnimator? = null
    private var coverSwipeAnimator: ValueAnimator? = null
    private var miniHeaderBaseShapeModel: ShapeAppearanceModel? = null
    private var colorExtractionJob: Job? = null
    private var lyricScrollResumeJob: Job? = null

    private var lastLoadedTrackId: String? = null
    private var lastRenderedLyrics: ParsedLyrics? = null
    private var extractedAccentColor: Int? = null

    private var isUserScrollingLyrics = false
    private var pendingSeekTimestampMs: Long? = null
    private var isWaveformAttached = false
    private var isVerbatimFrameLoopRunning = false
    private var currentCompactFraction = 0f
    private var lastAppliedActiveIndex = -1

    private val heroOutlineProvider = DynamicRoundRectOutlineProvider()
    private var activeHeroRect: HeroRect? = null
    private var activeHeroVisualRadiusPx: Float = 0f
    private var activeHeroElevationPx: Float = 0f
    private var enterPreDrawListener: ViewTreeObserver.OnPreDrawListener? = null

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
            syncLyricHighlight(state.lyrics, effectivePos, state.isPlaying)
            if (state.isPlaying && state.lyrics.isVerbatim) {
                lyricsAdapter.updateVerbatimPosition(effectivePos)
            }
            if (state.isPlaying) {
                binding.lyricsRecyclerView.postOnAnimation(this)
            } else {
                isVerbatimFrameLoopRunning = false
            }
        }
    }

    private val themeListener = CairnTheme.Listener {
        updateAmbientBackground()
        if (::lyricsAdapter.isInitialized) lyricsAdapter.notifyDataSetChanged()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableSeamlessEdgeToEdge()
        CairnMotion.configureNoSystemPlayerTransitions(this)
        CairnTheme.addListener(themeListener)

        touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        originRect = IntentCompat.getParcelableExtra(intent, CairnMotion.EXTRA_ORIGIN_RECT, Rect::class.java)

        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.heroTransitionCard.outlineProvider = heroOutlineProvider
        binding.heroTransitionCard.clipToOutline = true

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
        syncVerbatimFrameLoop()
    }

    override fun onStop() {
        stopVerbatimFrameLoop()
        detachWaveformObserver()
        super.onStop()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (handlePullToDismissTouch(ev)) {
            return true
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun handlePullToDismissTouch(ev: MotionEvent): Boolean {
        if (!locator.playerPreferences.pullToDismissEnabled.value ||
            isClosing ||
            heroAnimator?.isRunning == true ||
            lyricsToggleAnimator?.isRunning == true
        ) {
            return false
        }

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pullResetAnimator?.cancel()
                pullDownStartX = ev.rawX
                pullDownStartY = ev.rawY
                isDraggingDismiss = false
                pullVelocityTracker?.recycle()
                pullVelocityTracker = VelocityTracker.obtain().apply { addMovement(ev) }
            }
            MotionEvent.ACTION_MOVE -> {
                pullVelocityTracker?.addMovement(ev)
                val dx = ev.rawX - pullDownStartX
                val dy = ev.rawY - pullDownStartY
                if (!isDraggingDismiss) {
                    if (dy > touchSlop * 1.6f &&
                        dy > abs(dx) * 1.4f &&
                        !isTouchInsideSeekBar(ev.rawX, ev.rawY) &&
                        (!showingLyrics || !binding.lyricsRecyclerView.canScrollVertically(-1) || isTouchOnTopBar(ev.rawY))
                    ) {
                        isDraggingDismiss = true
                        val cancelEvent = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                        super.dispatchTouchEvent(cancelEvent)
                        cancelEvent.recycle()
                    }
                }
                if (isDraggingDismiss) {
                    val shift = (dy - touchSlop).coerceAtLeast(0f)
                    applyPullTranslation(shift)
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (isDraggingDismiss) {
                    pullVelocityTracker?.addMovement(ev)
                    pullVelocityTracker?.computeCurrentVelocity(1000)
                    val velocityY = pullVelocityTracker?.yVelocity ?: 0f
                    val currentShift = binding.playerBackdrop.translationY
                    val thresholdPx = 120f * resources.displayMetrics.density
                    isDraggingDismiss = false
                    pullVelocityTracker?.recycle()
                    pullVelocityTracker = null

                    if (ev.actionMasked == MotionEvent.ACTION_UP &&
                        (currentShift > thresholdPx || velocityY > 1100f)
                    ) {
                        closePlayer()
                    } else {
                        animatePullReset(currentShift)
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

    private fun applyPullTranslation(shiftY: Float) {
        binding.playerBackdrop.translationY = shiftY
        binding.dynamicBackgroundView.translationY = shiftY
        binding.waveformView.translationY = shiftY
        binding.playerContentContainer.translationY = shiftY
    }

    private fun animatePullReset(startY: Float) {
        pullResetAnimator?.cancel()
        pullResetAnimator = ValueAnimator.ofFloat(startY, 0f).apply {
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
            if (!isClosing && showingLyrics) {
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
        var downX = 0f
        var downY = 0f
        var draggingHorizontal = false
        var tracker: VelocityTracker? = null
        val swipeThresholdPx = 72f * resources.displayMetrics.density

        binding.coverCard.setOnTouchListener { v, event ->
            if (isClosing || showingLyrics || isDraggingDismiss) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    coverSwipeAnimator?.cancel()
                    v.animate().cancel()
                    downX = event.rawX
                    downY = event.rawY
                    draggingHorizontal = false
                    tracker?.recycle()
                    tracker = VelocityTracker.obtain().apply { addMovement(event) }
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    tracker?.addMovement(event)
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!draggingHorizontal && abs(dx) > touchSlop && abs(dx) > abs(dy) * 1.25f) {
                        draggingHorizontal = true
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    if (draggingHorizontal) {
                        v.translationX = dx
                        true
                    } else {
                        false
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    tracker?.addMovement(event)
                    tracker?.computeCurrentVelocity(1000)
                    val vx = tracker?.xVelocity ?: 0f
                    tracker?.recycle()
                    tracker = null

                    if (draggingHorizontal) {
                        val dx = event.rawX - downX
                        val triggered = event.actionMasked == MotionEvent.ACTION_UP &&
                            (abs(dx) > swipeThresholdPx || abs(vx) > 900f)
                        val goNext = dx < 0f || vx < -900f
                        if (triggered && canSwipeTrack(goNext)) {
                            animateCoverSwipeSwitch(goNext = goNext, startDragX = v.translationX)
                        } else {
                            v.animate()
                                .translationX(0f)
                                .setDuration(220L)
                                .setInterpolator(CairnMotion.standardInterpolator)
                                .start()
                        }
                        draggingHorizontal = false
                        true
                    } else {
                        false
                    }
                }
                else -> false
            }
        }

        binding.coverCard.setOnClickListener {
            if (!isClosing && !showingLyrics && coverSwipeAnimator?.isRunning != true) {
                toggleLyricsPanel()
            }
        }
    }

    private fun canSwipeTrack(goNext: Boolean): Boolean {
        val state = locator.playbackController.state.value
        if (state.queue.size > 1) return true
        if (!goNext && state.currentTrack != null) return true
        return state.repeatMode == Player.REPEAT_MODE_ALL
    }

    private fun animateCoverSwipeSwitch(goNext: Boolean, startDragX: Float) {
        coverSwipeAnimator?.cancel()
        val stride = binding.playerRoot.width.toFloat()
            .takeIf { it > 0f } ?: resources.displayMetrics.widthPixels.toFloat()
        val outTargetX = if (goNext) -stride else stride
        val inStartX = startDragX + (if (goNext) stride else -stride)

        // Snapshot current artwork into the outgoing ghost card so it exits off-screen cleanly
        binding.playerCoverGhost.setImageDrawable(binding.playerCover.drawable)
        binding.coverGhostCard.visibility = View.VISIBLE
        binding.coverGhostCard.alpha = 1f
        binding.coverGhostCard.translationX = startDragX

        // Move active coverCard off-screen on the opposite side and immediately switch track
        binding.coverCard.translationX = inStartX
        if (goNext) {
            locator.playbackController.skipToNext()
        } else {
            locator.playbackController.skipToPrevious()
        }

        var cancelled = false
        coverSwipeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 280L
            interpolator = CairnMotion.pageInterpolator
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                binding.coverGhostCard.translationX = lerp(startDragX, outTargetX, t)
                binding.coverCard.translationX = lerp(inStartX, 0f, t)
            }
            doOnCancel { cancelled = true }
            doOnEnd {
                binding.coverGhostCard.visibility = View.GONE
                binding.coverGhostCard.translationX = 0f
                if (!cancelled) {
                    binding.coverCard.translationX = 0f
                }
                coverSwipeAnimator = null
            }
            start()
        }
    }

    private fun setupLyricsView() {
        lyricsAdapter = LyricsAdapter(
            onLineClick = { line ->
                if (isClosing) return@LyricsAdapter
                if (locator.playerPreferences.tapLyricToSeek.value) {
                    val lyrics = locator.playbackController.state.value.lyrics
                    if (lyrics.isSynced) {
                        val offset = locator.playerPreferences.lyricOffsetMs.value
                        clearManualLyricScroll()
                        locator.playbackController.seekTo((line.timestampMs - offset).coerceAtLeast(0L))
                    }
                } else {
                    toggleLyricsPanel()
                }
            },
            onLineLongClick = { line ->
                showLyricLineActions(line)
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

        var interruptedCoverRect: Rect? = null
        var interruptedTitleSnap: TextVisualSnapshot? = null
        var interruptedArtistSnap: TextVisualSnapshot? = null
        if (lyricsToggleAnimator?.isRunning == true) {
            interruptedCoverRect = if (showingLyrics) {
                captureVisualRect(binding.miniHeaderCover)
            } else {
                captureVisualRect(binding.coverCard)
            }
            interruptedTitleSnap = if (showingLyrics) {
                captureTextSnapshot(binding.miniHeaderTitle, centered = false)
            } else {
                captureTextSnapshot(binding.playerTitle, centered = false)
            }
            interruptedArtistSnap = if (showingLyrics) {
                captureTextSnapshot(binding.miniHeaderArtist, centered = false)
            } else {
                captureTextSnapshot(binding.playerArtist, centered = false)
            }
        }
        cancelLyricsToggleAnimator()

        val goingToLyrics = !showingLyrics
        val animatorsEnabled = CairnMotion.areAnimatorsEnabled(this)

        val srcCoverRect = interruptedCoverRect ?: if (animatorsEnabled) {
            CairnMotion.captureScreenRect(if (goingToLyrics) binding.coverCard else binding.miniHeaderCover)
        } else null
        val srcTitleSnap = interruptedTitleSnap ?: if (animatorsEnabled) {
            captureTextSnapshot(
                if (goingToLyrics) binding.playerTitle else binding.miniHeaderTitle,
                centered = false
            )
        } else null
        val srcArtistSnap = interruptedArtistSnap ?: if (animatorsEnabled) {
            captureTextSnapshot(
                if (goingToLyrics) binding.playerArtist else binding.miniHeaderArtist,
                centered = false
            )
        } else null

        showingLyrics = goingToLyrics
        clearManualLyricScroll()

        val tintRes = if (showingLyrics) R.color.cairn_secondary else R.color.cairn_text_secondary
        binding.btnToggleLyrics.imageTintList = CairnTheme.colorStateList(this, tintRes)
        syncWaveformVisibilityAndObserver()
        syncVerbatimFrameLoop()
        applyBottomCompactState(
            compact = showingLyrics && locator.playerPreferences.lyricsCompactControls.value,
            animate = animatorsEnabled
        )

        if (!animatorsEnabled || srcCoverRect == null) {
            applyModeRestState(showingLyrics)
            if (showingLyrics) scrollToCurrentLyric(immediate = true)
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
            val baseHeaderModel = miniHeaderBaseShapeModel
                ?: dstCover.shapeAppearanceModel.also { miniHeaderBaseShapeModel = it }
            val bigRadiusPx = 8f * density
            val smallRadiusPx = 4f * density
            val startElevationPx = 8f * density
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
                val sx = lerp(coverScaleX, 1f, t)
                val sy = lerp(coverScaleY, 1f, t)
                dstCover.translationX = lerp(coverDeltaX, 0f, posT)
                dstCover.translationY = lerp(coverDeltaY, 0f, t)
                dstCover.scaleX = sx
                dstCover.scaleY = sy
                val targetVisualRadius = lerp(bigRadiusPx, smallRadiusPx, t)
                val unscaledCorner = (targetVisualRadius / sx.coerceAtLeast(0.05f)).coerceAtMost(dstW / 2f)
                dstCover.shapeAppearanceModel = baseHeaderModel.withCornerSize(unscaledCorner)
                applyHardwareShadow(
                    dstCover,
                    HeroCoverTransitionMath.exitElevation(startElevationPx, 0f, t),
                    startElevationPx
                )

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
        binding.playerOnlineBadge.alpha = 0f
        binding.btnFavorite.alpha = 0f
        binding.btnToggleLyrics.alpha = 0f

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

            val titleMorph = prepareTextMorph(binding.playerTitle, centered = false, srcTitleSnap)
            val artistMorph = prepareTextMorph(binding.playerArtist, centered = false, srcArtistSnap)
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
                val targetVisualRadius = lerp(startRadiusPx, endRadiusPx, t)
                dstCover.radius = (targetVisualRadius / sx.coerceAtLeast(0.05f)).coerceAtMost(dstW / 2f)
                applyHardwareShadow(
                    dstCover,
                    HeroCoverTransitionMath.enterElevation(0f, endElevationPx, t),
                    endElevationPx
                )

                titleMorph?.applyFraction(t, posT)
                artistMorph?.applyFraction(t, posT)

                val outAlpha = (1f - t * 2.2f).coerceIn(0f, 1f)
                binding.lyricsPanel.alpha = outAlpha
                binding.lyricsPanel.translationY = lerp(0f, lyricsShiftY, t)

                val inAlpha = ((t - 0.15f) / 0.85f).coerceIn(0f, 1f)
                binding.textSourceLabel.alpha = inAlpha
                binding.playerOnlineBadge.alpha = inAlpha
                binding.btnFavorite.alpha = inAlpha
                binding.btnToggleLyrics.alpha = inAlpha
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
        return TextVisualSnapshot(cx, cy, tv.textSize * tv.scaleX)
    }

    private fun captureVisualRect(view: View): Rect? {
        if (!view.isShown || view.width <= 0 || view.height <= 0) return null
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        val halfW = view.width * view.scaleX / 2f
        val halfH = view.height * view.scaleY / 2f
        val centerX = loc[0] + view.width / 2f
        val centerY = loc[1] + view.height / 2f
        return Rect(
            (centerX - halfW).toInt(),
            (centerY - halfH).toInt(),
            (centerX + halfW).toInt(),
            (centerY + halfH).toInt()
        )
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

    private fun cancelLyricsToggleAnimator(resetState: Boolean = true) {
        if (lyricsToggleAnimator != null) {
            lyricsToggleAnimator?.cancel()
            lyricsToggleAnimator = null
            if (resetState) {
                applyModeRestState(showingLyrics)
            }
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
        binding.coverCard.translationZ = 0f
        binding.coverCard.radius = 8f * density
        binding.coverCard.cardElevation = 8f * density
        resetShadowColors(binding.coverCard)

        binding.miniHeaderCover.visibility = View.VISIBLE
        binding.miniHeaderCover.translationX = 0f
        binding.miniHeaderCover.translationY = 0f
        binding.miniHeaderCover.scaleX = 1f
        binding.miniHeaderCover.scaleY = 1f
        binding.miniHeaderCover.translationZ = 0f
        binding.miniHeaderCover.elevation = 0f
        resetShadowColors(binding.miniHeaderCover)
        miniHeaderBaseShapeModel?.let {
            binding.miniHeaderCover.shapeAppearanceModel = it.withCornerSize(4f * density)
        }

        resetTextViewTransform(binding.playerTitle)
        resetTextViewTransform(binding.playerArtist)
        resetTextViewTransform(binding.miniHeaderTitle)
        resetTextViewTransform(binding.miniHeaderArtist)

        binding.playerOnlineBadge.alpha = 1f
        binding.btnFavorite.alpha = 1f
        binding.btnToggleLyrics.alpha = 1f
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
        val effectivePos = (locator.playbackController.currentPositionExactMs() + locator.playerPreferences.lyricOffsetMs.value).coerceAtLeast(0L)
        val activeIndex = state.lyrics.findActiveIndexWithLead(effectivePos, LYRIC_TRANSITION_LEAD_MS)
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
        binding.btnNext.setOnClickListener { locator.playbackController.skipToNext() }
        binding.btnPrev.setOnClickListener { locator.playbackController.skipToPrevious() }
        binding.btnPlayMode.setOnClickListener { locator.playbackController.cyclePlayMode() }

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
                        val effectivePos = (state.positionMs + it).coerceAtLeast(0L)
                        syncLyricHighlight(state.lyrics, effectivePos, state.isPlaying)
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

        if (track?.id != lastLoadedTrackId) {
            lastLoadedTrackId = track?.id
            extractedAccentColor = null
            lastAppliedActiveIndex = -1
            locator.artworkLoader.loadInto(binding.miniHeaderCover, track, sizePx = 640)
            locator.artworkLoader.loadInto(
                imageView = binding.playerCover,
                track = track,
                sizePx = 640
            ) { bitmap ->
                if (bitmap != null && !bitmap.isRecycled &&
                    binding.heroTransitionLayer.visibility == View.VISIBLE &&
                    !isClosing
                ) {
                    binding.heroTransitionImage.setImageBitmap(bitmap)
                }
                extractColorForCover(track?.id, bitmap)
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

        updatePlayModeButton(state)

        if (state.lyrics != lastRenderedLyrics) {
            lastRenderedLyrics = state.lyrics
            lastAppliedActiveIndex = -1
            lyricsAdapter.submitLyrics(state.lyrics.lines)
            binding.textNoLyrics.visibility = if (state.lyrics.isEmpty) View.VISIBLE else View.GONE
        }

        val effectivePos = (state.positionMs + locator.playerPreferences.lyricOffsetMs.value).coerceAtLeast(0L)
        syncLyricHighlight(state.lyrics, effectivePos, state.isPlaying)
        if (state.lyrics.isVerbatim && showingLyrics) {
            lyricsAdapter.updateVerbatimPosition(effectivePos)
        }
        syncVerbatimFrameLoop()

        state.lastError?.let { error ->
            CairnFeedback.show(this, error)
            locator.playbackController.clearError()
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
        if (activeIndex >= 0 && lyrics.isVerbatim && showingLyrics && !isPlaying) {
            lyricsAdapter.updateVerbatimPosition(effectivePositionMs)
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

    private fun extractColorForCover(trackId: String?, bitmap: android.graphics.Bitmap?) {
        CairnTheme.onCoverBitmap(bitmap)
        colorExtractionJob?.cancel()
        if (bitmap == null || bitmap.isRecycled) {
            extractedAccentColor = null
            updateAmbientBackground()
            return
        }
        val fallback = CairnTheme.color(this, R.color.cairn_primary)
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
        val themePrimary = CairnTheme.color(this, R.color.cairn_primary)

        if (!enabled || accent == null) {
            binding.waveformView.setBarColor(themePrimary)
            binding.dynamicBackgroundView.background = null
            binding.dynamicBackgroundView.visibility = View.GONE
            return
        }
        binding.waveformView.setBarColor(accent)
        val baseBg = CairnTheme.color(this, R.color.cairn_background)
        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        binding.dynamicBackgroundView.background = CoverColorExtractor.createAmbientBackground(
            accentColor = accent,
            baseBackgroundColor = baseBg,
            isNightMode = isNight
        )
        binding.dynamicBackgroundView.visibility = View.VISIBLE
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
        val endRadiusPx = 8f * density
        val endElevationPx = 8f * density

        val fromRect = screenRectToRoot(origin)
        val toRect = viewRectInRoot(binding.coverCard)
        val baseW = maxOf(fromRect.width, toRect.width).coerceAtLeast(1f)
        val baseH = maxOf(fromRect.height, toRect.height).coerceAtLeast(1f)

        seedHeroImageForEnter()
        prepareHeroCard(baseW, baseH)

        binding.coverCard.visibility = View.INVISIBLE
        binding.heroTransitionLayer.visibility = View.VISIBLE
        CairnMotion.isPlayerTransitionRunning = true
        CairnMotion.hideHeroOrigin()

        val startY = binding.playerRoot.height.toFloat()
            .takeIf { it > 0f } ?: resources.displayMetrics.heightPixels.toFloat()
        val sheet = sheetViews()
        for (child in sheet) {
            child.translationY = startY
        }

        fun applyEnterFrame(t: Float) {
            val sheetY = lerp(startY, 0f, t)
            for (child in sheet) {
                child.translationY = sheetY
            }
            val frame = HeroCoverTransitionMath.evaluateFrame(
                from = fromRect,
                to = toRect,
                baseWidth = baseW,
                baseHeight = baseH,
                fromRadiusPx = startRadiusPx,
                toRadiusPx = endRadiusPx,
                t = t
            )
            val elevation = HeroCoverTransitionMath.enterElevation(0f, endElevationPx, t)
            applyHeroFrame(frame, elevation, endElevationPx)
        }
        applyEnterFrame(0f)

        heroAnimator?.cancel()
        var cancelled = false
        heroAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = CairnMotion.DURATION_PLAYER_ENTER
            interpolator = CairnMotion.pageInterpolator
            addUpdateListener { anim -> applyEnterFrame(anim.animatedValue as Float) }
            doOnCancel { cancelled = true }
            doOnEnd {
                if (!cancelled) {
                    CairnMotion.isPlayerTransitionRunning = false
                    CairnMotion.revealHeroOrigin()
                    CairnMotion.dismissOriginDialogSilently()
                    resetCoverPresentation()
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

        val density = resources.displayMetrics.density
        val heroView = if (showingLyrics) binding.miniHeaderCover else binding.coverCard
        val returnRect = if (interruptedHero != null ||
            (heroView.visibility == View.VISIBLE && heroView.width > 0 && heroView.height > 0)
        ) {
            CairnMotion.captureHeroReturnRect()
        } else {
            null
        }

        if (returnRect != null) {
            val fromRect = interruptedHero?.rect ?: viewRectInRoot(heroView)
            val fromRadius = interruptedHero?.visualRadiusPx ?: if (showingLyrics) 4f * density else 8f * density
            val fromElevation = interruptedHero?.elevationPx ?: if (showingLyrics) 0f else binding.coverCard.cardElevation
            val fromDrawable = interruptedHero?.drawable ?: if (showingLyrics) {
                binding.miniHeaderCover.drawable
            } else {
                binding.playerCover.drawable
            }
            animateHeroExit(
                heroView = heroView,
                fromRect = fromRect,
                fromRadiusPx = fromRadius,
                fromElevationPx = fromElevation,
                fromDrawable = fromDrawable,
                origin = returnRect
            )
        } else {
            val startY = binding.playerBackdrop.translationY
            val endY = binding.playerRoot.height.toFloat()
                .takeIf { it > 0f } ?: resources.displayMetrics.heightPixels.toFloat()
            val views = sheetViews()
            var cancelled = false
            heroAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = CairnMotion.DURATION_PLAYER_EXIT
                interpolator = CairnMotion.pageInterpolator
                addUpdateListener { anim ->
                    val y = lerp(startY, endY, anim.animatedValue as Float)
                    for (child in views) {
                        child.translationY = y
                    }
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

    private fun animateHeroExit(
        heroView: View,
        fromRect: HeroRect,
        fromRadiusPx: Float,
        fromElevationPx: Float,
        fromDrawable: Drawable?,
        origin: Rect
    ) {
        val density = resources.displayMetrics.density
        val endRadiusPx = 4f * density
        val maxElevationPx = 8f * density
        val toRect = screenRectToRoot(origin)
        val baseW = maxOf(fromRect.width, toRect.width).coerceAtLeast(1f)
        val baseH = maxOf(fromRect.height, toRect.height).coerceAtLeast(1f)

        binding.heroTransitionImage.setImageDrawable(fromDrawable)
        prepareHeroCard(baseW, baseH)

        heroView.visibility = View.INVISIBLE
        binding.heroTransitionLayer.visibility = View.VISIBLE
        CairnMotion.isPlayerTransitionRunning = true
        CairnMotion.hideHeroReturnTarget()

        val startSheetY = binding.playerBackdrop.translationY
        val endSheetY = binding.playerRoot.height.toFloat()
            .takeIf { it > 0f } ?: resources.displayMetrics.heightPixels.toFloat()
        val sheet = sheetViews()

        fun applyExitFrame(t: Float) {
            val sheetY = lerp(startSheetY, endSheetY, t)
            for (child in sheet) {
                child.translationY = sheetY
            }
            val frame = HeroCoverTransitionMath.evaluateFrame(
                from = fromRect,
                to = toRect,
                baseWidth = baseW,
                baseHeight = baseH,
                fromRadiusPx = fromRadiusPx,
                toRadiusPx = endRadiusPx,
                t = t
            )
            val elevation = HeroCoverTransitionMath.exitElevation(fromElevationPx, 0f, t)
            applyHeroFrame(frame, elevation, maxElevationPx)
        }
        applyExitFrame(0f)

        var cancelled = false
        heroAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = CairnMotion.DURATION_PLAYER_EXIT
            interpolator = CairnMotion.pageInterpolator
            addUpdateListener { anim -> applyExitFrame(anim.animatedValue as Float) }
            doOnCancel { cancelled = true }
            doOnEnd {
                if (!cancelled && !isFinishing && !isDestroyed) {
                    CairnMotion.isPlayerTransitionRunning = false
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
        val lp = binding.heroTransitionCard.layoutParams
        if (lp.width != w || lp.height != h) {
            lp.width = w
            lp.height = h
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
        activeHeroRect = null
        activeHeroVisualRadiusPx = 0f
        activeHeroElevationPx = 0f

        binding.coverCard.visibility = View.VISIBLE
        binding.coverCard.translationX = 0f
        binding.coverCard.translationY = 0f
        binding.coverCard.translationZ = 0f
        binding.coverCard.scaleX = 1f
        binding.coverCard.scaleY = 1f
        binding.coverCard.radius = 8f * density
        binding.coverCard.cardElevation = 8f * density
        resetShadowColors(binding.coverCard)

        binding.miniHeaderCover.visibility = View.VISIBLE
        binding.miniHeaderCover.translationZ = 0f
        binding.miniHeaderCover.elevation = 0f
        resetShadowColors(binding.miniHeaderCover)

        for (child in sheetViews()) {
            child.translationY = 0f
        }
    }

    private fun sheetViews(): List<View> = listOf(
        binding.playerBackdrop,
        binding.dynamicBackgroundView,
        binding.waveformView,
        binding.playerContentContainer
    )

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
        activeHeroRect = null
        activeHeroVisualRadiusPx = 0f
        activeHeroElevationPx = 0f
        compactControlsAnimator?.cancel()
        compactControlsAnimator = null
        pullResetAnimator?.cancel()
        pullResetAnimator = null
        coverSwipeAnimator?.cancel()
        coverSwipeAnimator = null
        binding.coverGhostCard.visibility = View.GONE
        binding.coverGhostCard.translationX = 0f
        cancelLyricsToggleAnimator(resetState = resetLyricsState)
    }

    private fun lerp(start: Float, end: Float, fraction: Float): Float =
        start + (end - start) * fraction

    override fun onDestroy() {
        CairnTheme.removeListener(themeListener)
        CairnMotion.isPlayerTransitionRunning = false
        CairnMotion.revealHeroOrigin()
        CairnMotion.revealHeroReturnTarget()
        CairnMotion.dismissOriginDialogSilently()
        stopVerbatimFrameLoop()
        detachWaveformObserver()
        pullVelocityTracker?.recycle()
        pullVelocityTracker = null
        colorExtractionJob?.cancel()
        lyricScrollResumeJob?.cancel()
        cancelPlayerAnimators()
        super.onDestroy()
    }

    companion object {
        private const val MANUAL_SCROLL_RESUME_DELAY_MS = 3500L
        private const val LYRIC_TRANSITION_LEAD_MS = 240L
    }
}
