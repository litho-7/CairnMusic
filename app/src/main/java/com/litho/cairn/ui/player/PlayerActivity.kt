package com.litho.cairn.ui.player

import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.TouchDelegate
import android.view.View
import android.view.ViewConfiguration
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.Player
import com.google.android.material.slider.Slider
import com.litho.cairn.R
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.data.local.isPairedOnlineLocal
import com.litho.cairn.data.local.pairedOnlineMarker
import com.litho.cairn.data.local.resolvedOnlinePlatformCode
import com.litho.cairn.data.local.usesOnlinePlaybackStyle
import com.litho.cairn.data.model.MusicPlatform
import com.litho.cairn.data.model.Track
import com.litho.cairn.databinding.ActivityPlayerBinding
import com.litho.cairn.player.AudioWaveformBus
import com.litho.cairn.player.PlaybackUiState
import com.litho.cairn.player.PlayerPreferences
import com.litho.cairn.player.SleepTimerState
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnTypography
import com.litho.cairn.ui.common.CairnFeedback
import com.litho.cairn.ui.common.CairnMotion
import com.litho.cairn.ui.common.SleepTimerDialog
import com.litho.cairn.ui.common.TrackActionsHelper
import com.litho.cairn.ui.common.enableSeamlessEdgeToEdge
import com.litho.cairn.ui.common.formatDurationMs
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Orchestrates the full-screen playback screen by delegating distinct concerns
 * (artwork carousel, audio badge, ambient background, lyrics view, bottom chrome,
 * menus/dialogs, hero transitions, cover-lyrics morph, and touch gestures)
 * to focused internal controllers.
 */
class PlayerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPlayerBinding
    private lateinit var locator: CairnServiceLocator

    private lateinit var audioBadgeController: PlayerAudioBadgeController
    private lateinit var ambientController: PlayerAmbientController
    private lateinit var lyricsController: PlayerLyricsController
    private lateinit var bottomChromeController: PlayerBottomChromeController
    private lateinit var menusController: PlayerMenusController
    private lateinit var coverCarouselController: PlayerCoverCarouselController
    private lateinit var heroController: PlayerHeroTransitionController
    private lateinit var morphController: PlayerCoverLyricsMorphController
    private lateinit var gestureController: PlayerGestureController

    private var isSeeking = false
    private var seekSettleTargetMs: Long? = null
    private var seekSettleUntilUptimeMs: Long = 0L
    private var showingLyrics = false
    private val twoPanes by lazy { resources.getBoolean(R.bool.player_two_panes) }
    private var isClosing = false
    private var isWaveformAttached = false

    private var lastLoadedTrackId: String? = null
    private var pendingImportTrackId: String? = null

    // State diffing caches to avoid redundant UI work during 350ms progress ticks.
    private var lastRenderedTrackId: String? = null
    private var lastRenderedIsPlayingUi: Boolean? = null
    private var lastRenderedPlayModeKey: Int = Int.MIN_VALUE
    private var lastRenderedDurationMs: Long = -1L
    private var lastRenderedElapsedSec: Long = -1L

    private val importLyricLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        val trackId = pendingImportTrackId ?: locator.playbackController.state.value.displayTrack?.id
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

    private val waveformListener = AudioWaveformBus.Listener { levels ->
        binding.waveformView.post {
            if (!isDestroyed && !isFinishing) {
                binding.waveformView.updateLevels(levels)
            }
        }
    }

    private val themeListener = CairnTheme.Listener {
        ambientController.updateAmbientBackground(animate = false)
        val currentState = locator.playbackController.state.value
        val displayTrack = currentState.displayTrack
        updateTimerOrDownloadButton(
            displayTrack,
            locator.playbackController.sleepTimerState.value
        )
        updatePlayModeButton(currentState)
        updateQualityIndicator(displayTrack)
        audioBadgeController.onThemeChanged(currentState)
        updateFavoriteButton(displayTrack, locator.repository.favoriteIds.value)
        binding.fabLoadingIndicator.setIndicatorColor(CairnTheme.color(this, R.color.cairn_secondary))
        val lyricsTintRes = if (showingLyrics) R.color.cairn_secondary else R.color.cairn_text_secondary
        binding.btnToggleLyrics.imageTintList = CairnTheme.colorStateList(this, lyricsTintRes)
        binding.btnAuthorizeLyrics.setTextColor(CairnTheme.color(this, R.color.cairn_primary))
        lyricsController.onThemeChanged()
    }

    private val typographyListener = CairnTypography.Listener {
        if (!isDestroyed && !isFinishing && ::lyricsController.isInitialized) {
            lyricsController.onTypographyChanged()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableSeamlessEdgeToEdge()
        CairnMotion.configureNoSystemPlayerTransitions(this)
        CairnTheme.addListener(themeListener)
        CairnTypography.addListener(typographyListener)

        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        val originRect = IntentCompat.getParcelableExtra(intent, CairnMotion.EXTRA_ORIGIN_RECT, Rect::class.java)
        val originCardRect = IntentCompat.getParcelableExtra(intent, CairnMotion.EXTRA_ORIGIN_CARD_RECT, Rect::class.java)

        binding = ActivityPlayerBinding.inflate(layoutInflater)
        if (twoPanes) binding.arrangeWidePlayer()
        setContentView(binding.root)
        CairnTypography.markRole(binding.playerTitle, CairnTypography.Role.SERIF_DISPLAY)
        CairnTypography.markRole(binding.miniHeaderTitle, CairnTypography.Role.SERIF_DISPLAY)
        binding.coverAudioBadge.setTag(R.id.cairn_theme_skip, true)
        binding.heroTransitionAudioBadge.setTag(R.id.cairn_theme_skip, true)

        ViewCompat.setOnApplyWindowInsetsListener(binding.playerContentContainer) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        locator = CairnServiceLocator.get(this)
        initControllers(touchSlop, originRect, originCardRect)

        locator.playbackController.ensureConnected()
        locator.playbackController.ensureLyricsLoaded()

        setupTopBar()
        setupResponsiveWaveformHeight()
        coverCarouselController.setupGestures()
        lyricsController.setup()
        bottomChromeController.setupToggleButton()
        setupControls()
        renderPlaybackState(locator.playbackController.state.value)
        applyPreferences(locator.playerPreferences)
        bottomChromeController.applyBottomCompactState(compact = false, animate = false)
        observeState()

        if (savedInstanceState == null) {
            heroController.startEnterAnimation()
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (showingLyrics) {
                    morphController.toggleLyricsPanel()
                } else {
                    heroController.closePlayer()
                }
            }
        })
    }

    private fun initControllers(
        touchSlop: Int,
        originRect: Rect?,
        originCardRect: Rect?
    ) {
        val isActive = { !isDestroyed && !isFinishing }

        audioBadgeController = PlayerAudioBadgeController(
            context = this,
            binding = binding,
            locator = locator,
            scope = lifecycleScope,
            isActive = isActive
        )
        ambientController = PlayerAmbientController(
            context = this,
            binding = binding,
            playerPreferences = locator.playerPreferences,
            scope = lifecycleScope,
            currentTrackId = { lastLoadedTrackId }
        )
        bottomChromeController = PlayerBottomChromeController(
            context = this,
            binding = binding,
            playerPreferences = locator.playerPreferences,
            scope = lifecycleScope,
            isActive = isActive,
            isClosing = { isClosing },
            isShowingLyrics = { showingLyrics },
            isInteractionBusy = {
                isSeeking || gestureController.isDraggingLyricsToggle || lyricsController.isUserScrollingLyrics
            }
        )
        lyricsController = PlayerLyricsController(
            context = this,
            binding = binding,
            locator = locator,
            lifecycle = lifecycle,
            scope = lifecycleScope,
            isActive = isActive,
            isClosing = { isClosing },
            isShowingLyrics = { twoPanes || showingLyrics },
            isSeeking = { isSeeking },
            isLyricsImmersiveActive = { bottomChromeController.isLyricsImmersiveActive },
            seekBarPositionMs = { binding.playerSeekBar.value.toLong() },
            effectivePlaybackPositionMs = ::effectivePlaybackPositionMs,
            onToggleLyricsPanel = { if (!twoPanes) morphController.toggleLyricsPanel() },
            onShowLocalLyricAccessDialog = { menusController.showLocalLyricAccessDialog() },
            onShowLyricsMoreMenu = { menusController.showLyricsMoreMenu() },
            onExitImmersiveForManualScroll = {
                bottomChromeController.applyLyricsBottomMode(compact = true, immersive = false, animate = true)
                bottomChromeController.scheduleLyricsAutoCompact()
            },
            onManualScrollCleared = { bottomChromeController.scheduleLyricsAutoCompact() }
        )
        menusController = PlayerMenusController(
            context = this,
            binding = binding,
            locator = locator,
            scope = lifecycleScope,
            audioBadgeController = audioBadgeController,
            onUpdateQualityIndicator = ::updateQualityIndicator,
            onUpdateTimerOrDownloadButton = ::updateTimerOrDownloadButton,
            onLaunchImportLyric = { trackId ->
                pendingImportTrackId = trackId
                importLyricLauncher.launch(arrayOf("*/*"))
            },
            onLaunchAuthorizeLyricFolder = { initialUri ->
                authorizeLyricFolderLauncher.launch(initialUri)
            }
        )
        morphController = PlayerCoverLyricsMorphController(
            context = this,
            binding = binding,
            audioBadgeController = audioBadgeController,
            bottomChromeController = bottomChromeController,
            lyricsController = lyricsController,
            isActive = isActive,
            isClosing = { isClosing },
            isShowingLyrics = { showingLyrics },
            setShowingLyrics = { showingLyrics = it },
            isCarouselBusy = { coverCarouselController.isDragging || coverCarouselController.isSettling },
            isDraggingLyricsToggle = { gestureController.isDraggingLyricsToggle },
            isHeroAnimatorRunning = { heroController.isHeroAnimatorRunning },
            finishCarouselImmediately = { coverCarouselController.finishImmediately() },
            cancelPlayerAnimatorsAndResetCover = {
                cancelPlayerAnimators()
                heroController.resetCoverPresentation()
            },
            resetLyricsDragTracking = { gestureController.resetLyricsDragTracking() },
            syncWaveformVisibilityAndObserver = ::syncWaveformVisibilityAndObserver,
            heroTransitionControllerProvider = { heroController }
        )
        heroController = PlayerHeroTransitionController(
            context = this,
            binding = binding,
            audioBadgeController = audioBadgeController,
            isActive = isActive,
            isClosing = { isClosing },
            setClosing = { isClosing = it },
            isShowingLyrics = { showingLyrics },
            getPlayPauseCoverScale = { morphController.playPauseCoverScale },
            getRestCoverElevationPx = { morphController.currentRestCoverElevationPx() },
            restingCoverUnscaledRectInRoot = { morphController.restingCoverUnscaledRectInRoot() },
            restingCoverRectInRoot = { morphController.restingCoverRectInRoot() },
            unscaledLayoutRectInRoot = { morphController.unscaledLayoutRectInRoot(it) },
            onCancelOtherAnimators = { resetLyricsState ->
                cancelPlayerAnimators(resetLyricsState = resetLyricsState)
            },
            onEnterFinishedCaptureRestGeometry = { morphController.captureRestCoverGeometryIfAtRest() },
            onFinishActivity = { finish() }
        ).apply {
            this.originRect = originRect
            this.originCardRect = originCardRect
            setupOutlines()
        }
        gestureController = PlayerGestureController(
            context = this,
            binding = binding,
            playerPreferences = locator.playerPreferences,
            touchSlop = touchSlop,
            heroController = heroController,
            morphController = morphController,
            bottomChromeController = bottomChromeController,
            isClosing = { isClosing },
            setClosing = { isClosing = it },
            isShowingLyrics = { showingLyrics },
            isCarouselBusy = { coverCarouselController.isDragging || coverCarouselController.isSettling },
            finishCarouselImmediately = { coverCarouselController.finishImmediately() },
            dispatchCancelToSuper = { super.dispatchTouchEvent(it) }
        )
        coverCarouselController = PlayerCoverCarouselController(
            context = this,
            binding = binding,
            locator = locator,
            touchSlop = touchSlop,
            coverArtworkSizePx = COVER_ARTWORK_SIZE_PX,
            isActive = isActive,
            canHandleGesture = {
                !isClosing &&
                    !showingLyrics &&
                    !gestureController.isDraggingDismiss &&
                    !gestureController.isDraggingLyricsToggle &&
                    morphController.lyricsToggleSession == null &&
                    !heroController.isHeroAnimatorRunning &&
                    !morphController.isLyricsToggleAnimatorRunning
            },
            getPlayPauseCoverScale = { morphController.playPauseCoverScale },
            getRestCoverElevationPx = { morphController.currentRestCoverElevationPx() },
            getLastLoadedTrackId = { lastLoadedTrackId },
            setLastLoadedTrackId = { lastLoadedTrackId = it },
            onCoverTap = {
                if (!twoPanes && !isClosing && !showingLyrics &&
                    !gestureController.isDraggingLyricsToggle &&
                    !heroController.isHeroAnimatorRunning
                ) {
                    morphController.toggleLyricsPanel()
                }
            },
            onMainCoverLoaded = { trackId, bitmap ->
                if (lastLoadedTrackId == trackId) {
                    applyMiniHeaderCover(bitmap)
                }
                ambientController.extractColorForCover(trackId, bitmap)
            }
        )

        binding.coverCard.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            morphController.captureRestCoverGeometryIfAtRest()
        }
    }

    override fun onStart() {
        super.onStart()
        CairnTheme.setPlayerForeground(this, true)
        syncWaveformObserver()
        lyricsController.syncVerbatimFrameLoop()
        if (showingLyrics) {
            bottomChromeController.scheduleLyricsAutoCompact()
        }
        if (coverCarouselController.pendingDirection == 0 &&
            !coverCarouselController.isDragging &&
            !coverCarouselController.isSettling
        ) {
            coverCarouselController.syncAdjacentCovers(locator.playbackController.state.value)
        }
        val state = locator.playbackController.state.value
        if (state.currentTrack?.isLocal == true && state.lyrics.isEmpty) {
            lyricsController.updateEmptyLyricsPrompt(state)
            if (locator.localLyricStorage.hasAnySidecarAccess()) {
                locator.playbackController.reloadLyrics()
            }
        }
    }

    override fun onStop() {
        bottomChromeController.cancelLyricsAutoCompact()
        CairnTheme.setPlayerForeground(this, false)
        coverCarouselController.finishImmediately()
        CairnTheme.setCoverTransitionsDeferred(false)
        coverCarouselController.clearAdjacentCoverViews()
        lyricsController.stopVerbatimFrameLoop()
        detachWaveformObserver()
        super.onStop()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val shouldTrackLyricsIdle = gestureController.onPreDispatch(ev)
        val handled = when {
            gestureController.handlePullToDismissTouch(ev) -> true
            !twoPanes && gestureController.handleCoverLyricsDragTouch(ev) -> true
            else -> super.dispatchTouchEvent(ev)
        }
        gestureController.onPostDispatch(ev, shouldTrackLyricsIdle)
        return handled
    }

    private fun setupTopBar() {
        binding.btnCollapsePlayer.setOnClickListener {
            heroController.closePlayer()
        }
        binding.headerLyricsMode.setOnClickListener {
            if (!isClosing && !gestureController.isDraggingLyricsToggle &&
                (showingLyrics ||
                    morphController.isLyricsToggleAnimatorRunning ||
                    morphController.lyricsToggleSession != null)
            ) {
                morphController.toggleLyricsPanel()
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

    private fun setupControls() {
        binding.fabPlayPause.setOnClickListener { locator.playbackController.togglePlayPause() }
        binding.btnNext.setOnClickListener { coverCarouselController.triggerProgrammaticCoverSwipe(goNext = true) }
        binding.btnPrev.setOnClickListener {
            if (!showingLyrics && locator.playbackController.currentPositionExactMs() <= 3_500L) {
                coverCarouselController.triggerProgrammaticCoverSwipe(goNext = false)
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
            val track = locator.playbackController.state.value.displayTrack ?: return@setOnClickListener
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
                showPlayAll = false,
                onPlayAll = { _, index -> locator.playbackController.playQueueIndex(index) }
            )
        }

        binding.textQualitySwitch.setOnClickListener {
            menusController.showQualitySwitchDialog()
        }
        binding.seekSection.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            updateQualitySwitchTouchDelegate()
        }

        binding.btnAudioDevice.setOnClickListener {
            AudioDeviceDialog.show(this)
        }

        binding.btnTrackInfo.setOnClickListener {
            val track = locator.playbackController.state.value.displayTrack ?: return@setOnClickListener
            TrackInfoDialog.show(
                context = this,
                scope = lifecycleScope,
                track = track,
                preferredQuality = locator.flavorCapabilities.onlineSourceEngine.getPreferredQuality()
            )
        }

        binding.btnTimerOrDownload.setOnClickListener {
            val track = locator.playbackController.state.value.displayTrack
            if (track != null && track.usesOnlinePlaybackStyle(locator.flavorCapabilities.isOnlineEnabled)) {
                menusController.handleDownloadTrack(track)
            } else {
                SleepTimerDialog.show(this, locator.playbackController)
            }
        }
        binding.btnTimerOrDownload.setOnLongClickListener {
            val track = locator.playbackController.state.value.displayTrack
            if (track != null &&
                track.isOnline &&
                locator.flavorCapabilities.isOnlineEnabled &&
                locator.repository.findMatchedLocalTrack(track) == null
            ) {
                menusController.showLinkLocalTrackForOnline(track)
                true
            } else {
                false
            }
        }

        binding.btnMore.setOnClickListener {
            menusController.showMainMoreMenu()
        }

        binding.playerSeekBar.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {
                isSeeking = true
                seekSettleTargetMs = null
                seekSettleUntilUptimeMs = 0L
                if (lyricsController.isUserScrollingLyrics) {
                    lyricsController.clearManualLyricScroll()
                }
            }

            override fun onStopTrackingTouch(slider: Slider) {
                val targetMs = slider.value.toLong()
                isSeeking = false
                seekSettleTargetMs = targetMs
                seekSettleUntilUptimeMs = SystemClock.uptimeMillis() + 450L
                locator.playbackController.seekTo(targetMs)
                if (showingLyrics) {
                    bottomChromeController.scheduleLyricsAutoCompact()
                }
                lyricsController.onSeekStop(targetMs)
            }
        })
        binding.playerSeekBar.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                val targetMs = value.toLong()
                binding.textElapsed.text = formatDurationMs(targetMs)
                lyricsController.onSeekProgress(targetMs)
            }
        }
    }

    private fun observeState() {
        val prefs = locator.playerPreferences
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    locator.playbackController.state.collect(::renderPlaybackState)
                }
                launch {
                    locator.repository.favoriteIds.collect { favIds ->
                        updateFavoriteButton(locator.playbackController.state.value.displayTrack, favIds)
                    }
                }
                launch {
                    locator.repository.localTracks.collect {
                        val currentState = locator.playbackController.state.value
                        val display = currentState.displayTrack
                        updateOnlineStyleChrome(display, currentState)
                        updateQualityIndicator(display)
                        updateTimerOrDownloadButton(
                            display,
                            locator.playbackController.sleepTimerState.value
                        )
                        updateFavoriteButton(display, locator.repository.favoriteIds.value)
                    }
                }
                launch {
                    locator.playbackController.sleepTimerState.collect { timerState ->
                        updateTimerOrDownloadButton(locator.playbackController.state.value.displayTrack, timerState)
                    }
                }
                launch {
                    prefs.dynamicBackground.collect {
                        ambientController.updateAmbientBackground()
                    }
                }
                launch {
                    prefs.waveformDisplayMode.collect {
                        syncWaveformVisibilityAndObserver()
                    }
                }
                launch {
                    prefs.showTranslation.collect { applyPreferences(prefs) }
                }
                launch {
                    prefs.lyricFontSize.collect { applyPreferences(prefs) }
                }
                launch {
                    prefs.lyricAlignment.collect { applyPreferences(prefs) }
                }
                launch {
                    prefs.lyricDepth.collect { applyPreferences(prefs) }
                }
                launch {
                    prefs.lyricKaraokeLift.collect { applyPreferences(prefs) }
                }
                launch {
                    prefs.lyricVerbatimGradient.collect { applyPreferences(prefs) }
                }
                launch {
                    prefs.lyricsCompactControls.collect { enabled ->
                        if (enabled && showingLyrics) {
                            bottomChromeController.scheduleLyricsAutoCompact()
                        } else {
                            bottomChromeController.cancelLyricsAutoCompact()
                            if (bottomChromeController.isLyricsCompactActive) {
                                bottomChromeController.applyBottomCompactState(compact = false, animate = true)
                            }
                        }
                    }
                }
                launch {
                    prefs.lyricOffsetMs.collect { lyricsController.onOffsetChanged(it) }
                }
            }
        }
    }

    private fun applyPreferences(prefs: PlayerPreferences) {
        lyricsController.updateDisplayOptions(
            fontSize = prefs.lyricFontSize.value,
            alignment = prefs.lyricAlignment.value,
            showTranslation = prefs.showTranslation.value
        )
        syncWaveformVisibilityAndObserver()
    }

    private fun renderPlaybackState(state: PlaybackUiState) {
        val track = state.displayTrack
        val trackId = track?.id
        val pendingDirection = coverCarouselController.pendingDirection
        val pendingTargetId = coverCarouselController.pendingTargetTrackId
        val isPendingTarget = pendingDirection != 0 && trackId != null && trackId == pendingTargetId
        if (pendingDirection != 0 && trackId != null && trackId != pendingTargetId) {
            coverCarouselController.finishImmediately()
        }

        val trackRenderKey = if (track != null) "${track.id}|${track.extraJson.orEmpty()}" else null
        if (trackRenderKey != lastRenderedTrackId) {
            lastRenderedTrackId = trackRenderKey
            val titleText = track?.title ?: getString(R.string.not_playing)
            val artistText = track?.let {
                if (it.album.isNotBlank()) "${it.artist} · ${it.album}" else it.artist
            }.orEmpty()

            binding.playerTitle.text = titleText
            binding.playerArtist.text = artistText
            binding.miniHeaderTitle.text = titleText
            binding.miniHeaderArtist.text = artistText

            updateQualityIndicator(track)
            updateTimerOrDownloadButton(track, locator.playbackController.sleepTimerState.value)
            updateFavoriteButton(track, locator.repository.favoriteIds.value)
            audioBadgeController.loadTrackTechnicalInfo(track)
        }
        updateOnlineStyleChrome(track, state)
        audioBadgeController.updateCoverAudioBadge(state)

        if (trackId != lastLoadedTrackId) {
            lyricsController.onTrackChanged()
            if (isPendingTarget) {
                locator.artworkLoader.loadInto(
                    imageView = binding.miniHeaderCover,
                    track = track,
                    sizePx = COVER_ARTWORK_SIZE_PX,
                    clearOnPendingLoad = false
                )
                val previewView = if (pendingDirection == -1) binding.playerCoverNext else binding.playerCoverPrev
                if (previewView.drawable == null) {
                    locator.artworkLoader.loadInto(previewView, track, sizePx = COVER_ARTWORK_SIZE_PX)
                }
            } else {
                lastLoadedTrackId = trackId
                ambientController.clearExtractedAccent()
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
                    ambientController.extractColorForCover(trackId, bitmap)
                }
                if (!loadedCallbackRan) {
                    val preview = (binding.playerCover.drawable as? BitmapDrawable)?.bitmap
                    if (preview != null && !preview.isRecycled) {
                        applyMiniHeaderCover(preview)
                    }
                }
            }
        }

        coverCarouselController.syncAdjacentCovers(state)

        if (state.isLoading) {
            if (binding.fabLoadingIndicator.visibility != View.VISIBLE) {
                binding.fabLoadingIndicator.show()
            }
        } else if (binding.fabLoadingIndicator.visibility != View.GONE) {
            binding.fabLoadingIndicator.visibility = View.GONE
        }
        binding.fabLoadingIndicator.setIndicatorColor(CairnTheme.color(this, R.color.cairn_secondary))

        val isPlayingUi = state.isPlayIntended
        val firstPlayStateBind = lastRenderedIsPlayingUi == null
        if (isPlayingUi != lastRenderedIsPlayingUi) {
            lastRenderedIsPlayingUi = isPlayingUi
            binding.fabPlayPause.setImageResource(
                if (isPlayingUi) R.drawable.ic_pause else R.drawable.ic_play
            )
            morphController.updateCoverPlayStateScale(
                isPlayingUi = isPlayingUi,
                animate = !firstPlayStateBind &&
                    CairnMotion.areAnimatorsEnabled(this) &&
                    !isClosing &&
                    !heroController.isHeroAnimatorRunning
            )
        }
        binding.waveformView.setPlaying(state.isPlaying && !state.isResolving)

        val durationMs = if (state.isResolving) track?.durationMs ?: 0L else state.durationMs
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
        binding.playerSeekBar.isEnabled = !state.isResolving
        if (!isSeeking) {
            val settledPos = if (state.isResolving) 0L else effectivePlaybackPositionMs(state.positionMs)
            binding.playerSeekBar.value = settledPos.toFloat().coerceIn(0f, duration)
            val elapsedSec = settledPos.coerceAtLeast(0L) / 1000L
            if (elapsedSec != lastRenderedElapsedSec) {
                lastRenderedElapsedSec = elapsedSec
                binding.textElapsed.text = formatDurationMs(settledPos)
            }
        }

        val playModeKey = (if (state.shuffleEnabled) 1 shl 8 else 0) or state.repeatMode
        if (playModeKey != lastRenderedPlayModeKey) {
            lastRenderedPlayModeKey = playModeKey
            updatePlayModeButton(state)
        }

        lyricsController.renderPlaybackLyrics(state)

        state.lastError?.let { error ->
            CairnFeedback.show(this, error)
            locator.playbackController.clearError()
        }
    }

    private fun effectivePlaybackPositionMs(reportedPosMs: Long): Long {
        val pending = seekSettleTargetMs ?: return reportedPosMs
        val now = SystemClock.uptimeMillis()
        if (now >= seekSettleUntilUptimeMs || abs(reportedPosMs - pending) <= 500L) {
            seekSettleTargetMs = null
            seekSettleUntilUptimeMs = 0L
            return reportedPosMs
        }
        return pending
    }

    private fun updateOnlineStyleChrome(track: Track?, state: PlaybackUiState) {
        val onlineEnabled = locator.flavorCapabilities.isOnlineEnabled
        val onlineStyle = track?.usesOnlinePlaybackStyle(onlineEnabled) == true
        binding.playerOnlineBadge.visibility = if (onlineStyle) View.VISIBLE else View.GONE
        binding.playerOnlineBadge.text = getString(R.string.badge_online)

        val platformName = track?.resolvedOnlinePlatformCode()?.let(MusicPlatform::displayName)
        binding.textSourceLabel.text = when {
            state.isResolving -> if (state.resolvingPlayWhenReady) {
                "正在解析链接…"
            } else {
                "正在解析（加载后暂停）"
            }
            state.isBuffering -> if (state.playWhenReady) {
                "正在缓冲…"
            } else {
                "正在缓冲（加载后暂停）"
            }
            onlineStyle -> platformName ?: MusicPlatform.displayName(null)
            else -> getString(R.string.player_now_playing)
        }

        val normalArtistText = track?.let {
            if (it.album.isNotBlank()) "${it.artist} · ${it.album}" else it.artist
        }.orEmpty()
        binding.miniHeaderArtist.text = when {
            state.isResolving -> if (state.resolvingPlayWhenReady) {
                "正在解析链接… · ${track?.artist.orEmpty()}".trimEnd(' ', '·')
            } else {
                "正在解析（加载后暂停）"
            }
            state.isBuffering -> if (state.playWhenReady) {
                "正在缓冲… · ${track?.artist.orEmpty()}".trimEnd(' ', '·')
            } else {
                "正在缓冲（加载后暂停）"
            }
            else -> normalArtistText
        }
    }

    private fun updateQualityIndicator(track: Track?) {
        val onlineEnabled = locator.flavorCapabilities.isOnlineEnabled
        if (track != null && track.usesOnlinePlaybackStyle(onlineEnabled)) {
            val quality = if (track.isOnline) {
                locator.flavorCapabilities.onlineSourceEngine.getPreferredQuality()
            } else {
                track.pairedOnlineMarker()?.quality
                    ?.takeIf { it.isNotBlank() }
                    ?.let(TrackInfoDialog::normalizeQualityCode)
                    ?: locator.flavorCapabilities.onlineSourceEngine.getPreferredQuality()
            }
            binding.textQualitySwitch.text = "${TrackInfoDialog.qualityDisplayName(quality)} ▾"
            binding.textQualitySwitch.visibility = View.VISIBLE
        } else {
            binding.textQualitySwitch.visibility = View.GONE
        }
        binding.seekSection.post { updateQualitySwitchTouchDelegate() }
    }

    private fun updateQualitySwitchTouchDelegate() {
        val target = binding.textQualitySwitch
        if (target.visibility != View.VISIBLE || target.width <= 0 || target.height <= 0) {
            binding.seekSection.touchDelegate = null
            return
        }
        val minTouchPx = (48f * resources.displayMetrics.density).toInt()
        val rect = Rect()
        target.getHitRect(rect)
        binding.seekSection.offsetDescendantRectToMyCoords(binding.seekTimestampRow, rect)
        val extraW = ((minTouchPx - rect.width()).coerceAtLeast(0) + 1) / 2
        val extraH = ((minTouchPx - rect.height()).coerceAtLeast(0) + 1) / 2
        rect.inset(-extraW, -extraH)
        binding.seekSection.touchDelegate = TouchDelegate(rect, target)
    }

    private fun updateTimerOrDownloadButton(track: Track?, timerState: SleepTimerState) {
        val onlineEnabled = locator.flavorCapabilities.isOnlineEnabled
        if (track != null && track.usesOnlinePlaybackStyle(onlineEnabled)) {
            val matched = track.isPairedOnlineLocal() || locator.repository.findMatchedLocalTrack(track) != null
            binding.btnTimerOrDownload.setImageResource(
                if (matched) R.drawable.ic_download_done else R.drawable.ic_download
            )
            binding.btnTimerOrDownload.contentDescription = getString(
                if (matched) R.string.cd_download_done else R.string.cd_download_track
            )
            binding.btnTimerOrDownload.imageTintList = CairnTheme.colorStateList(
                this,
                if (matched) R.color.cairn_secondary else R.color.cairn_text_secondary
            )
        } else {
            binding.btnTimerOrDownload.setImageResource(R.drawable.ic_timer)
            binding.btnTimerOrDownload.contentDescription = getString(R.string.action_timer)
            binding.btnTimerOrDownload.imageTintList = CairnTheme.colorStateList(
                this,
                if (timerState.isActive) R.color.cairn_secondary else R.color.cairn_text_secondary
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

    private fun applyMiniHeaderCover(bitmap: Bitmap?) {
        if (bitmap != null && !bitmap.isRecycled) {
            if ((binding.miniHeaderCover.drawable as? BitmapDrawable)?.bitmap !== bitmap) {
                binding.miniHeaderCover.setImageBitmap(bitmap)
            }
        } else {
            binding.miniHeaderCover.setImageResource(R.drawable.ic_album_placeholder)
        }
    }

    private fun waveformVisible(): Boolean {
        val mode = locator.playerPreferences.waveformDisplayMode.value
        return if (twoPanes) mode.isEnabled else mode.isVisibleIn(showingLyrics)
    }

    private fun syncWaveformVisibilityAndObserver() {
        val visibleInMode = waveformVisible()
        binding.waveformView.visibility = if (visibleInMode) View.VISIBLE else View.GONE
        if (!visibleInMode) {
            binding.waveformView.reset()
        }
        syncWaveformObserver()
    }

    private fun syncWaveformObserver() {
        val shouldObserve = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) &&
            waveformVisible()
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

    private fun updateFavoriteButton(track: Track?, favIds: Set<String>) {
        val isFav = track != null && locator.repository.isFavoriteTrack(track, favIds)
        binding.btnFavorite.setImageResource(if (isFav) R.drawable.ic_favorite else R.drawable.ic_favorite_border)
        binding.btnFavorite.imageTintList = CairnTheme.colorStateList(
            this,
            if (isFav) R.color.cairn_favorite_active else R.color.cairn_text_secondary
        )
    }

    override fun finish() {
        super.finish()
        CairnMotion.finishNoSystemPlayerTransitions(this)
    }

    private fun cancelPlayerAnimators(resetLyricsState: Boolean = true) {
        heroController.cancelAnimators()
        bottomChromeController.cancelAnimator()
        morphController.cancelCoverPlayStateAnimator()
        gestureController.cancelPullResetAnimator()
        ambientController.cancelAnimator()
        coverCarouselController.finishImmediately()
        morphController.cancelLyricsToggleAnimator(resetState = resetLyricsState)
    }

    override fun onDestroy() {
        coverCarouselController.destroy()
        CairnTheme.setPlayerForeground(this, false)
        CairnTheme.setCoverTransitionsDeferred(false)
        CairnTheme.removeListener(themeListener)
        CairnTypography.removeListener(typographyListener)
        CairnMotion.isPlayerTransitionRunning = false
        CairnMotion.resetHostChrome()
        CairnMotion.revealHeroOrigin()
        CairnMotion.revealHeroReturnTarget()
        CairnMotion.dismissOriginDialogSilently()
        detachWaveformObserver()
        gestureController.recycle()
        ambientController.cancel()
        audioBadgeController.cancel()
        lyricsController.cancel()
        bottomChromeController.cancel()
        cancelPlayerAnimators()
        super.onDestroy()
    }

    companion object {
        private const val COVER_ARTWORK_SIZE_PX = 640
    }
}
