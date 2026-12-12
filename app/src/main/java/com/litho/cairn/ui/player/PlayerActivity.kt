package com.litho.cairn.ui.player

import android.animation.ValueAnimator
import android.graphics.Rect
import android.os.Bundle
import android.view.View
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
import androidx.transition.TransitionManager
import com.google.android.material.slider.Slider
import com.litho.cairn.R
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.data.model.MusicPlatform
import com.litho.cairn.databinding.ActivityPlayerBinding
import com.litho.cairn.lyrics.ParsedLyrics
import com.litho.cairn.player.PlaybackUiState
import com.litho.cairn.ui.common.CairnFeedback
import com.litho.cairn.ui.common.CairnMotion
import com.litho.cairn.ui.common.TrackActionsHelper
import com.litho.cairn.ui.common.enableSeamlessEdgeToEdge
import com.litho.cairn.ui.common.formatDurationMs
import kotlinx.coroutines.launch

class PlayerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPlayerBinding
    private lateinit var locator: CairnServiceLocator
    private lateinit var lyricsAdapter: LyricsAdapter

    private var isSeeking = false
    private var showingLyrics = false
    private var isClosing = false
    private var originRect: Rect? = null
    private var openedTrackId: String? = null
    private var alwaysReturnToOrigin = false
    private var allowHeroReturn = true

    private var heroAnimator: ValueAnimator? = null
    private var backgroundAnimator: ValueAnimator? = null

    private var lastLoadedTrackId: String? = null
    private var lastRenderedLyrics: ParsedLyrics? = null
    private var lastFavoriteTrackId: String? = null
    private var lastIsFavorite: Boolean? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableSeamlessEdgeToEdge()
        CairnMotion.configureNoSystemClose(this)

        originRect = IntentCompat.getParcelableExtra(intent, CairnMotion.EXTRA_ORIGIN_RECT, Rect::class.java)
        openedTrackId = intent.getStringExtra(CairnMotion.EXTRA_ORIGIN_TRACK_ID)
        alwaysReturnToOrigin = intent.getBooleanExtra(CairnMotion.EXTRA_ALWAYS_RETURN_TO_ORIGIN, false)
        allowHeroReturn = intent.getBooleanExtra(CairnMotion.EXTRA_ALLOW_HERO_RETURN, true)

        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.playerRoot) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        locator = CairnServiceLocator.get(this)
        locator.playbackController.ensureConnected()
        locator.playbackController.ensureLyricsLoaded()

        setupToolbar()
        setupLyricsView()
        setupControls()
        renderPlaybackState(locator.playbackController.state.value)
        observeState()

        if (savedInstanceState == null) {
            startEnterAnimation()
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                closePlayer()
            }
        })
    }

    private fun setupToolbar() {
        binding.playerToolbar.setNavigationOnClickListener {
            onBackPressedDispatcher.onBackPressed()
        }
    }

    private fun setupLyricsView() {
        lyricsAdapter = LyricsAdapter { line ->
            val lyrics = locator.playbackController.state.value.lyrics
            if (lyrics.isSynced) {
                locator.playbackController.seekTo(line.timestampMs)
            }
        }
        binding.lyricsRecyclerView.layoutManager = LinearLayoutManager(this)
        binding.lyricsRecyclerView.adapter = lyricsAdapter

        binding.coverCard.setOnClickListener { if (!isClosing) toggleLyricsPanel() }
        binding.textCurrentLyricPreview.setOnClickListener { if (!isClosing) toggleLyricsPanel() }
        binding.btnToggleLyrics.setOnClickListener { if (!isClosing) toggleLyricsPanel() }
    }

    private fun toggleLyricsPanel() {
        if (heroAnimator?.isRunning == true) {
            cancelPlayerAnimators()
            resetCoverPresentation()
        }
        showingLyrics = !showingLyrics
        CairnMotion.beginFadeThrough(binding.centerStage)
        binding.coverCard.visibility = if (showingLyrics) View.GONE else View.VISIBLE
        binding.lyricsContainer.visibility = if (showingLyrics) View.VISIBLE else View.GONE
        CairnMotion.setAlphaVisible(
            binding.textCurrentLyricPreview,
            visible = !showingLyrics,
            animate = true,
            invisibleWhenHidden = true
        )
        val tintRes = if (showingLyrics) R.color.cairn_secondary else R.color.cairn_text_secondary
        binding.btnToggleLyrics.imageTintList = ContextCompat.getColorStateList(this, tintRes)

        if (showingLyrics) {
            val state = locator.playbackController.state.value
            val activeIndex = state.lyrics.findActiveIndex(state.positionMs)
            if (activeIndex >= 0) {
                binding.lyricsRecyclerView.post {
                    CairnMotion.smoothScrollToCenter(binding.lyricsRecyclerView, activeIndex)
                }
            }
        }
    }

    private fun setupControls() {
        CairnMotion.attachPressScale(binding.fabPlayPause, 0.90f)
        CairnMotion.attachPressScale(binding.btnPrev, 0.90f)
        CairnMotion.attachPressScale(binding.btnNext, 0.90f)
        CairnMotion.attachPressScale(binding.btnFavorite, 0.90f)
        CairnMotion.attachPressScale(binding.btnToggleLyrics, 0.88f)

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

        binding.btnAddPlaylist.setOnClickListener {
            val track = locator.playbackController.state.value.currentTrack ?: return@setOnClickListener
            TrackActionsHelper.showAddToPlaylistDialog(this, lifecycleScope, track)
        }

        binding.btnStatusBarLyric.setOnClickListener {
            val enabled = locator.statusBarLyricController.toggle()
            CairnFeedback.show(
                this,
                if (enabled) "已开启状态栏歌词（Flyme 协议）" else "已关闭状态栏歌词"
            )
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

    private fun observeState() {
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
                    locator.statusBarLyricController.enabledFlow.collect { enabled ->
                        binding.btnStatusBarLyric.text = if (enabled) "状态栏歌词：开" else "状态栏歌词：关"
                    }
                }
            }
        }
    }

    private fun renderPlaybackState(state: PlaybackUiState) {
        val track = state.currentTrack
        binding.playerTitle.text = track?.title ?: getString(R.string.not_playing)
        binding.playerArtist.text = track?.let { "${it.artist} · ${it.album}" }.orEmpty()
        binding.playerOnlineBadge.visibility = if (track?.isOnline == true) View.VISIBLE else View.GONE
        binding.playerToolbar.title = if (track?.isOnline == true) {
            "音源：${MusicPlatform.displayName(MusicPlatform.normalizeCode(track.platformCode, track.extraJson))}"
        } else {
            getString(R.string.app_name)
        }

        if (track?.id != lastLoadedTrackId) {
            val animateCoverSwap = lastLoadedTrackId != null
            lastLoadedTrackId = track?.id
            locator.artworkLoader.loadInto(binding.playerCover, track, sizePx = 640)
            if (animateCoverSwap) {
                CairnMotion.pulseContentCrossfade(binding.playerCover)
            }
            updateFavoriteButton(track?.id, locator.repository.favoriteIds.value)
        }

        val isPlayingUi = state.isPlaying || state.isBuffering
        binding.fabPlayPause.setImageResource(
            if (isPlayingUi) R.drawable.ic_pause else R.drawable.ic_play
        )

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
        }

        val activeIndex = state.lyrics.findActiveIndex(state.positionMs)
        val activeLine = state.lyrics.lines.getOrNull(activeIndex)
        binding.textCurrentLyricPreview.text = activeLine?.text ?: when {
            state.isBuffering && state.lyrics.isEmpty -> "正在缓冲…"
            state.lyrics.isEmpty -> "点击封面查看歌词"
            else -> ""
        }

        if (lyricsAdapter.setActiveIndex(activeIndex) && showingLyrics && activeIndex >= 0) {
            CairnMotion.smoothScrollToCenter(binding.lyricsRecyclerView, activeIndex)
        }

        state.lastError?.let { error ->
            CairnFeedback.show(this, error)
            locator.playbackController.clearError()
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
        for (i in 0 until binding.playerRoot.childCount) {
            val child = binding.playerRoot.getChildAt(i)
            if (child.id == R.id.centerStage) continue
            child.animate().cancel()
            child.alpha = 0f
            child.translationY = if (child.id == R.id.playerToolbar) toolbarOffset else sectionOffset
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

        val origin = originRect
        val currentTrackId = locator.playbackController.state.value.currentTrack?.id
        val canReturnHero = allowHeroReturn &&
            !showingLyrics &&
            binding.coverCard.visibility == View.VISIBLE &&
            binding.coverCard.width > 0 &&
            binding.coverCard.height > 0 &&
            (alwaysReturnToOrigin || currentTrackId == openedTrackId)

        if (canReturnHero && origin != null) {
            animateHeroExit(origin)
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

    private fun animateHeroExit(origin: Rect) {
        val density = resources.displayMetrics.density
        val startRadiusPx = 4f * density
        val endRadiusPx = 8f * density
        val endElevationPx = 8f * density

        binding.coverCard.translationX = 0f
        binding.coverCard.translationY = 0f
        binding.coverCard.scaleX = 1f
        binding.coverCard.scaleY = 1f

        val targetW = binding.coverCard.width.toFloat().coerceAtLeast(1f)
        val targetH = binding.coverCard.height.toFloat().coerceAtLeast(1f)
        val targetLoc = IntArray(2)
        binding.coverCard.getLocationOnScreen(targetLoc)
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

        val toolbarOffset = -12f * density
        val sectionOffset = 36f * density
        for (i in 0 until binding.playerRoot.childCount) {
            val child = binding.playerRoot.getChildAt(i)
            if (child.id == R.id.centerStage) continue
            child.animate()
                .alpha(0f)
                .translationY(if (child.id == R.id.playerToolbar) toolbarOffset else sectionOffset)
                .setDuration(180L)
                .setInterpolator(CairnMotion.accelerateInterpolator)
                .start()
        }

        binding.coverCard.pivotX = targetW / 2f
        binding.coverCard.pivotY = targetH / 2f
        var cancelled = false
        heroAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 250L
            interpolator = CairnMotion.standardInterpolator
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                val xProgress = t * t
                val sx = lerp(1f, endScaleX, t)
                val sy = lerp(1f, endScaleY, t)
                binding.coverCard.translationX = lerp(0f, deltaX, xProgress)
                binding.coverCard.translationY = lerp(0f, deltaY, t)
                binding.coverCard.scaleX = sx
                binding.coverCard.scaleY = sy
                val visualEndRadius = (startRadiusPx / sx.coerceAtLeast(0.05f)).coerceAtMost(targetW / 2f)
                binding.coverCard.radius = lerp(endRadiusPx, visualEndRadius, t)
                binding.coverCard.cardElevation = lerp(endElevationPx, 0f, t)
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
        for (i in 0 until binding.playerRoot.childCount) {
            val child = binding.playerRoot.getChildAt(i)
            child.alpha = 1f
            child.translationY = 0f
        }
    }

    private fun cancelPlayerAnimators() {
        heroAnimator?.cancel()
        heroAnimator = null
        backgroundAnimator?.cancel()
        backgroundAnimator = null
        binding.playerRoot.animate().cancel()
        for (i in 0 until binding.playerRoot.childCount) {
            binding.playerRoot.getChildAt(i).animate().cancel()
        }
    }

    private fun lerp(start: Float, end: Float, fraction: Float): Float =
        start + (end - start) * fraction

    override fun finish() {
        super.finish()
        CairnMotion.finishNoSystemClose(this)
    }

    override fun onDestroy() {
        cancelPlayerAnimators()
        TransitionManager.endTransitions(binding.centerStage)
        binding.playerCover.animate().cancel()
        binding.textCurrentLyricPreview.animate().cancel()
        binding.fabPlayPause.animate().cancel()
        binding.btnPrev.animate().cancel()
        binding.btnNext.animate().cancel()
        binding.btnFavorite.animate().cancel()
        binding.btnToggleLyrics.animate().cancel()
        super.onDestroy()
    }
}
