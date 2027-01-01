package com.litho.cairn.ui.player

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.view.View
import androidx.lifecycle.Lifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.litho.cairn.R
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.databinding.ActivityPlayerBinding
import com.litho.cairn.lyrics.LyricLine
import com.litho.cairn.lyrics.ParsedLyrics
import com.litho.cairn.player.LyricAlignment
import com.litho.cairn.player.LyricFontSize
import com.litho.cairn.player.PlaybackUiState
import com.litho.cairn.theme.CairnAlertDialogBuilder
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.ui.common.CairnFeedback
import com.litho.cairn.ui.common.CairnMotion
import com.litho.cairn.ui.common.formatDurationMs
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Manages the synced lyrics RecyclerView, manual scroll seek overlay,
 * smooth seek interpolation, verbatim 60/120fps frame loop, and empty-lyrics prompt.
 */
internal class PlayerLyricsController(
    private val context: Context,
    private val binding: ActivityPlayerBinding,
    private val locator: CairnServiceLocator,
    private val lifecycle: Lifecycle,
    private val scope: CoroutineScope,
    private val isActive: () -> Boolean,
    private val isClosing: () -> Boolean,
    private val isShowingLyrics: () -> Boolean,
    private val isSeeking: () -> Boolean,
    private val isLyricsImmersiveActive: () -> Boolean,
    private val seekBarPositionMs: () -> Long,
    private val effectivePlaybackPositionMs: (Long) -> Long,
    private val onToggleLyricsPanel: () -> Unit,
    private val onShowLocalLyricAccessDialog: () -> Unit,
    private val onShowLyricsMoreMenu: () -> Unit,
    private val onExitImmersiveForManualScroll: () -> Unit,
    private val onManualScrollCleared: () -> Unit
) {

    private lateinit var lyricsAdapter: LyricsAdapter
    private var lyricScrollResumeJob: Job? = null
    private var pendingLyricCenterRecheckPos: Int = -1
    private var lastLyricsViewportHeight: Int = 0
    private var lastRenderedLyrics: ParsedLyrics? = null

    var displayLyrics: ParsedLyrics = ParsedLyrics()
        private set

    var isUserScrollingLyrics: Boolean = false
        private set

    private var pendingSeekTimestampMs: Long? = null
    private var isVerbatimFrameLoopRunning: Boolean = false
    private var lastAppliedActiveIndex: Int = -1

    private val verbatimFrameRunnable = object : Runnable {
        override fun run() {
            if (!isActive() || !isShowingLyrics()) {
                isVerbatimFrameLoopRunning = false
                return
            }
            val state = locator.playbackController.state.value
            val activeLyrics = displayLyrics
            val shouldContinue = state.isPlaying &&
                activeLyrics.hasAnimatedContent &&
                state.lyrics === lastRenderedLyrics
            if (shouldContinue) {
                val offsetMs = locator.playerPreferences.lyricOffsetMs.value
                val rawPos = effectivePlaybackPositionMs(locator.playbackController.currentPositionExactMs())
                val effectivePos = (rawPos + offsetMs).coerceAtLeast(0L)
                if (!isSeeking() && ::lyricsAdapter.isInitialized) {
                    syncLyricHighlight(activeLyrics, effectivePos, state.isPlaying)
                    lyricsAdapter.updateVerbatimPosition(effectivePos, binding.lyricsRecyclerView)
                }
                binding.lyricsRecyclerView.postOnAnimation(this)
            } else {
                isVerbatimFrameLoopRunning = false
            }
        }
    }

    fun setup() {
        lyricsAdapter = LyricsAdapter(
            onLineClick = { line ->
                if (isClosing()) return@LyricsAdapter
                if (locator.playerPreferences.tapLyricToSeek.value) {
                    if (displayLyrics.isSynced) {
                        val offset = locator.playerPreferences.lyricOffsetMs.value
                        clearManualLyricScroll()
                        locator.playbackController.seekTo((line.timestampMs - offset).coerceAtLeast(0L))
                    }
                } else {
                    onToggleLyricsPanel()
                }
            },
            onLineLongClick = { line ->
                if (!line.isInterlude) {
                    showLyricLineActions(line)
                }
            }
        )
        binding.lyricsRecyclerView.layoutManager = LinearLayoutManager(context)
        binding.lyricsRecyclerView.itemAnimator = null
        binding.lyricsRecyclerView.adapter = lyricsAdapter

        binding.lyricsRecyclerView.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            val rv = v as RecyclerView
            val paddingUpdated = updateLyricsPaddingIfNeeded(rv)
            val heightChanged = rv.height > 0 && rv.height != lastLyricsViewportHeight
            if (rv.height > 0) {
                lastLyricsViewportHeight = rv.height
            }
            if ((paddingUpdated || heightChanged) && isShowingLyrics() && !isUserScrollingLyrics) {
                val targetIndex = lastAppliedActiveIndex.takeIf { it >= 0 } ?: resolveActiveLyricIndex()
                if (targetIndex >= 0) {
                    rv.post {
                        if (isActive() && isShowingLyrics() && !isUserScrollingLyrics) {
                            scrollLyricToCenterImmediate(targetIndex)
                        }
                    }
                }
            }
        }

        binding.lyricsRecyclerView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (!isShowingLyrics() || lastRenderedLyrics?.isSynced != true) return
                when (newState) {
                    RecyclerView.SCROLL_STATE_DRAGGING -> {
                        if (isLyricsImmersiveActive()) {
                            onExitImmersiveForManualScroll()
                        }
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
            if (!isClosing() && isShowingLyrics()) onToggleLyricsPanel()
        }
        binding.btnAuthorizeLyrics.setOnClickListener {
            onShowLocalLyricAccessDialog()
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

        binding.btnLyricsMore.setOnClickListener {
            onShowLyricsMoreMenu()
        }

        binding.btnToggleLyrics.setOnClickListener {
            if (!isClosing()) onToggleLyricsPanel()
        }
    }

    fun onThemeChanged() {
        if (::lyricsAdapter.isInitialized) {
            lyricsAdapter.notifyDataSetChanged()
        }
    }

    fun onTypographyChanged() {
        if (::lyricsAdapter.isInitialized) {
            lyricsAdapter.refreshTypography()
        }
    }

    fun updateDisplayOptions(
        fontSize: LyricFontSize,
        alignment: LyricAlignment,
        showTranslation: Boolean
    ) {
        if (::lyricsAdapter.isInitialized) {
            lyricsAdapter.updateDisplayOptions(
                fontSize = fontSize,
                alignment = alignment,
                showTranslation = showTranslation,
                depthEnabled = locator.playerPreferences.lyricDepth.value,
                karaokeLiftEnabled = locator.playerPreferences.lyricKaraokeLift.value,
                verbatimGradientEnabled = locator.playerPreferences.lyricVerbatimGradient.value
            )
        }
    }

    fun onOffsetChanged(offsetMs: Long) {
        val state = locator.playbackController.state.value
        val rawPos = if (state.isPlaying) {
            effectivePlaybackPositionMs(locator.playbackController.currentPositionExactMs())
        } else {
            effectivePlaybackPositionMs(state.positionMs)
        }
        val activeLyrics = if (state.lyrics === lastRenderedLyrics || state.lyrics == lastRenderedLyrics) {
            displayLyrics
        } else {
            state.lyrics.withInterludes()
        }
        val effectivePos = (rawPos + offsetMs).coerceAtLeast(0L)
        syncLyricHighlight(activeLyrics, effectivePos, state.isPlaying, immediateScroll = true)
        if (activeLyrics.hasAnimatedContent && isShowingLyrics()) {
            lyricsAdapter.updateVerbatimPosition(effectivePos, binding.lyricsRecyclerView)
        }
    }

    fun onTrackChanged() {
        lastAppliedActiveIndex = -1
    }

    fun renderPlaybackLyrics(state: PlaybackUiState) {
        if (state.lyrics != lastRenderedLyrics) {
            lastRenderedLyrics = state.lyrics
            displayLyrics = state.lyrics.withInterludes()
            lastAppliedActiveIndex = -1
            lyricsAdapter.submitLyrics(displayLyrics.lines)
            updateEmptyLyricsPrompt(state)
            if (isShowingLyrics() && !isUserScrollingLyrics && !displayLyrics.isEmpty) {
                binding.lyricsRecyclerView.post {
                    if (isActive() && isShowingLyrics() && !isUserScrollingLyrics) {
                        val activeIndex = resolveActiveLyricIndex()
                        if (activeIndex >= 0) {
                            lastAppliedActiveIndex = activeIndex
                            lyricsAdapter.setActiveIndex(activeIndex)
                            scrollLyricToCenterImmediate(activeIndex)
                        }
                    }
                }
            }
        } else if (state.lyrics.isEmpty) {
            updateEmptyLyricsPrompt(state)
        }

        val rawPos = if (isSeeking()) {
            seekBarPositionMs()
        } else if (state.isPlaying) {
            effectivePlaybackPositionMs(locator.playbackController.currentPositionExactMs())
        } else {
            effectivePlaybackPositionMs(state.positionMs)
        }
        val effectivePos = (rawPos + locator.playerPreferences.lyricOffsetMs.value).coerceAtLeast(0L)
        syncLyricHighlight(displayLyrics, effectivePos, state.isPlaying && !isSeeking(), immediateScroll = isSeeking())
        if (displayLyrics.hasAnimatedContent && isShowingLyrics() && !isVerbatimFrameLoopRunning) {
            lyricsAdapter.updateVerbatimPosition(effectivePos, binding.lyricsRecyclerView)
        }
        syncVerbatimFrameLoop()
    }

    fun onSeekStop(targetMs: Long) {
        if (isShowingLyrics() && !displayLyrics.isEmpty) {
            val effectivePos = (targetMs + locator.playerPreferences.lyricOffsetMs.value).coerceAtLeast(0L)
            val activeIndex = displayLyrics.findActiveIndexWithLead(effectivePos, LYRIC_TRANSITION_LEAD_MS)
            lyricsAdapter.setActiveIndex(activeIndex)
            lastAppliedActiveIndex = activeIndex
            if (activeIndex >= 0) {
                val rv = binding.lyricsRecyclerView
                val lm = rv.layoutManager as? LinearLayoutManager
                val targetView = lm?.findViewByPosition(activeIndex)
                if (targetView != null) {
                    val rvCenter = rv.height / 2
                    val viewCenter = (targetView.top + targetView.bottom) / 2
                    if (abs(viewCenter - rvCenter) > 4) {
                        CairnMotion.smoothScrollToCenter(rv, activeIndex, 160, 240)
                    }
                } else {
                    CairnMotion.smoothScrollToCenter(rv, activeIndex, 140, 220)
                }
            }
            if (displayLyrics.hasAnimatedContent) {
                lyricsAdapter.updateVerbatimPosition(effectivePos, binding.lyricsRecyclerView)
            }
        }
    }

    fun onSeekProgress(targetMs: Long) {
        if (isShowingLyrics() && !displayLyrics.isEmpty) {
            val effectivePos = (targetMs + locator.playerPreferences.lyricOffsetMs.value).coerceAtLeast(0L)
            scrollLyricsSmoothlyForSeek(displayLyrics, effectivePos)
            if (displayLyrics.hasAnimatedContent) {
                lyricsAdapter.updateVerbatimPosition(effectivePos, binding.lyricsRecyclerView)
            }
        }
    }

    fun onTransitionFinished(inLyricsMode: Boolean) {
        if (inLyricsMode && !isUserScrollingLyrics) {
            binding.lyricsRecyclerView.post {
                if (isActive() && isShowingLyrics() && !isUserScrollingLyrics) {
                    val activeIndex = resolveActiveLyricIndex()
                    if (activeIndex >= 0) {
                        lastAppliedActiveIndex = activeIndex
                        lyricsAdapter.setActiveIndex(activeIndex)
                        scrollLyricToCenterImmediate(activeIndex)
                    }
                }
            }
        }
    }

    fun enterManualLyricScroll() {
        lyricScrollResumeJob?.cancel()
        if (!isUserScrollingLyrics) {
            isUserScrollingLyrics = true
            lyricsAdapter.setManualScrolling(true)
            binding.lyricSeekOverlay.visibility = View.VISIBLE
            binding.btnReturnCurrentLyric.visibility = View.VISIBLE
        }
    }

    private fun scheduleManualScrollAutoResume() {
        lyricScrollResumeJob?.cancel()
        lyricScrollResumeJob = scope.launch {
            delay(MANUAL_SCROLL_RESUME_DELAY_MS)
            clearManualLyricScroll()
            scrollToCurrentLyric(immediate = false)
        }
    }

    fun clearManualLyricScroll() {
        lyricScrollResumeJob?.cancel()
        lyricScrollResumeJob = null
        if (isUserScrollingLyrics) {
            isUserScrollingLyrics = false
            pendingSeekTimestampMs = null
            lyricsAdapter.setPreviewIndex(-1)
            lyricsAdapter.setManualScrolling(false)
            binding.lyricSeekOverlay.visibility = View.GONE
            binding.btnReturnCurrentLyric.visibility = View.GONE
            if (isShowingLyrics()) {
                onManualScrollCleared()
            }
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
            context.getString(R.string.action_copy_lyric),
            context.getString(R.string.action_share_lyric)
        )
        CairnAlertDialogBuilder(context)
            .setTitle(line.text)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("lyric", fullText))
                        CairnFeedback.show(context, context.getString(R.string.player_lyric_copied))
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
                        context.startActivity(Intent.createChooser(intent, context.getString(R.string.action_share_lyric)))
                    }
                }
            }
            .show()
    }

    fun updateLyricsPaddingIfNeeded(rv: RecyclerView = binding.lyricsRecyclerView): Boolean {
        if (rv.height <= 0) return false
        val itemHalfPx = (ESTIMATED_HALF_ITEM_DP * context.resources.displayMetrics.density).toInt()
        val minPadPx = (48 * context.resources.displayMetrics.density).toInt()
        val anchorY = (rv.height * LYRIC_ANCHOR_RATIO).toInt()
        val topPad = (anchorY - itemHalfPx).coerceAtLeast(minPadPx)
        val bottomPad = (rv.height - anchorY - itemHalfPx).coerceAtLeast(minPadPx)
        if (rv.paddingTop != topPad || rv.paddingBottom != bottomPad) {
            rv.setPadding(rv.paddingLeft, topPad, rv.paddingRight, bottomPad)
            return true
        }
        return false
    }

    fun resolveActiveLyricIndex(): Int {
        val state = locator.playbackController.state.value
        val activeLyrics = if (state.lyrics == lastRenderedLyrics) displayLyrics else state.lyrics.withInterludes()
        if (activeLyrics.isEmpty) return -1
        val rawPos = if (isSeeking()) {
            seekBarPositionMs()
        } else if (state.isPlaying) {
            effectivePlaybackPositionMs(locator.playbackController.currentPositionExactMs())
        } else {
            effectivePlaybackPositionMs(state.positionMs)
        }
        val effectivePos = (rawPos + locator.playerPreferences.lyricOffsetMs.value).coerceAtLeast(0L)
        return activeLyrics.findActiveIndexWithLead(effectivePos, LYRIC_TRANSITION_LEAD_MS)
    }

    fun scrollLyricToCenterImmediate(activeIndex: Int) {
        if (activeIndex < 0 || activeIndex >= lyricsAdapter.itemCount) return
        val rv = binding.lyricsRecyclerView
        val lm = rv.layoutManager as? LinearLayoutManager ?: run {
            rv.scrollToPosition(activeIndex)
            return
        }
        rv.stopScroll()
        if (rv.height <= 0) {
            pendingLyricCenterRecheckPos = activeIndex
            return
        }
        updateLyricsPaddingIfNeeded(rv)

        val existingChild = lm.findViewByPosition(activeIndex)
        val anchorY = (rv.height * LYRIC_ANCHOR_RATIO).toInt()
        if (existingChild != null && existingChild.height > 0) {
            val childCenter = (existingChild.top + existingChild.bottom) / 2
            val delta = childCenter - anchorY
            if (abs(delta) > 1) {
                rv.scrollBy(0, delta)
            }
            pendingLyricCenterRecheckPos = -1
            return
        }

        val estimatedHalfItemH = (ESTIMATED_HALF_ITEM_DP * context.resources.displayMetrics.density).toInt()
        val approxOffset = (anchorY - rv.paddingTop - estimatedHalfItemH)
        lm.scrollToPositionWithOffset(activeIndex, approxOffset)
        pendingLyricCenterRecheckPos = activeIndex

        rv.post {
            if (!isActive() || !isShowingLyrics() || isUserScrollingLyrics) return@post
            val targetPos = pendingLyricCenterRecheckPos
            if (targetPos != activeIndex) return@post
            val laidOut = lm.findViewByPosition(activeIndex) ?: return@post
            val laidAnchorY = (rv.height * LYRIC_ANCHOR_RATIO).toInt()
            val childCenter = (laidOut.top + laidOut.bottom) / 2
            val delta = childCenter - laidAnchorY
            if (abs(delta) > 1) {
                rv.scrollBy(0, delta)
            }
            pendingLyricCenterRecheckPos = -1
        }
    }

    fun scrollLyricsToActiveSync() {
        val activeIndex = resolveActiveLyricIndex()
        if (activeIndex < 0) return
        lastAppliedActiveIndex = activeIndex
        lyricsAdapter.setActiveIndex(activeIndex)
        scrollLyricToCenterImmediate(activeIndex)
        if (displayLyrics.hasAnimatedContent) {
            val state = locator.playbackController.state.value
            val rawPos = if (isSeeking()) {
                seekBarPositionMs()
            } else if (state.isPlaying) {
                effectivePlaybackPositionMs(locator.playbackController.currentPositionExactMs())
            } else {
                effectivePlaybackPositionMs(state.positionMs)
            }
            val effectivePos = (rawPos + locator.playerPreferences.lyricOffsetMs.value).coerceAtLeast(0L)
            lyricsAdapter.updateVerbatimPosition(effectivePos, binding.lyricsRecyclerView)
        }
    }

    fun scrollToCurrentLyric(immediate: Boolean) {
        val activeIndex = resolveActiveLyricIndex()
        if (activeIndex < 0) return
        lastAppliedActiveIndex = activeIndex
        if (immediate) {
            scrollLyricToCenterImmediate(activeIndex)
        } else {
            CairnMotion.smoothScrollToCenter(binding.lyricsRecyclerView, activeIndex)
        }
    }

    private fun scrollLyricsSmoothlyForSeek(lyrics: ParsedLyrics, effectivePositionMs: Long) {
        val activeIndex = lyrics.findActiveIndexWithLead(effectivePositionMs, LYRIC_TRANSITION_LEAD_MS)
        val changed = lyricsAdapter.setActiveIndex(activeIndex)
        if (changed) {
            lastAppliedActiveIndex = activeIndex
        }
        if (activeIndex < 0 || !isShowingLyrics() || isUserScrollingLyrics) return

        val rv = binding.lyricsRecyclerView
        val lm = rv.layoutManager as? LinearLayoutManager ?: return
        if (rv.height <= 0) return

        val firstVis = lm.findFirstVisibleItemPosition()
        val lastVis = lm.findLastVisibleItemPosition()
        val isFarJump = firstVis == RecyclerView.NO_POSITION ||
            activeIndex < firstVis - 4 ||
            activeIndex > lastVis + 4

        if (isFarJump) {
            scrollLyricToCenterImmediate(activeIndex)
            return
        }

        val currentView = lm.findViewByPosition(activeIndex)
        if (currentView == null) {
            CairnMotion.smoothScrollToCenter(rv, activeIndex, minDurationMs = 110, maxDurationMs = 170)
            return
        }

        // Interpolate scroll offset continuously between the current line and next line centers
        // so dragging the seek bar glides smoothly instead of stepping abruptly line-by-line.
        val rvCenter = rv.height * LYRIC_ANCHOR_RATIO
        val curCenter = (currentView.top + currentView.bottom) / 2f
        val nextIndex = activeIndex + 1
        val targetCenter = if (nextIndex < lyrics.lines.size) {
            val nextView = lm.findViewByPosition(nextIndex)
            val curTime = lyrics.lines[activeIndex].timestampMs
            val nextTime = lyrics.lines[nextIndex].timestampMs
            val span = (nextTime - curTime).coerceAtLeast(1L)
            val frac = ((effectivePositionMs - curTime).toFloat() / span.toFloat()).coerceIn(0f, 1f)
            if (nextView != null) {
                val nextCenter = (nextView.top + nextView.bottom) / 2f
                curCenter + (nextCenter - curCenter) * frac
            } else {
                curCenter
            }
        } else {
            curCenter
        }
        val delta = (targetCenter - rvCenter).toInt()
        if (abs(delta) > 1) {
            rv.scrollBy(0, delta)
        }
    }

    fun updateEmptyLyricsPrompt(state: PlaybackUiState) {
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
            binding.btnAuthorizeLyrics.setTextColor(CairnTheme.color(context, R.color.cairn_primary))
        } else {
            binding.textNoLyrics.setText(R.string.no_lyrics)
            binding.btnAuthorizeLyrics.visibility = View.GONE
        }
    }

    private fun syncLyricHighlight(
        lyrics: ParsedLyrics,
        effectivePositionMs: Long,
        isPlaying: Boolean,
        immediateScroll: Boolean = false
    ) {
        val activeIndex = lyrics.findActiveIndexWithLead(effectivePositionMs, LYRIC_TRANSITION_LEAD_MS)
        val changed = lyricsAdapter.setActiveIndex(activeIndex)
        if (changed && activeIndex != lastAppliedActiveIndex) {
            lastAppliedActiveIndex = activeIndex
            if (isShowingLyrics() && !isUserScrollingLyrics && activeIndex >= 0) {
                if (immediateScroll) {
                    scrollLyricToCenterImmediate(activeIndex)
                } else {
                    CairnMotion.smoothScrollToCenter(binding.lyricsRecyclerView, activeIndex)
                }
            }
        }
        if (activeIndex >= 0 && lyrics.hasAnimatedContent && isShowingLyrics() && !isPlaying) {
            lyricsAdapter.updateVerbatimPosition(effectivePositionMs, binding.lyricsRecyclerView)
        }
    }

    fun syncVerbatimFrameLoop() {
        val state = locator.playbackController.state.value
        val shouldRun = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) &&
            isShowingLyrics() &&
            state.isPlaying &&
            state.lyrics === lastRenderedLyrics &&
            displayLyrics.hasAnimatedContent
        if (shouldRun && !isVerbatimFrameLoopRunning) {
            isVerbatimFrameLoopRunning = true
            binding.lyricsRecyclerView.postOnAnimation(verbatimFrameRunnable)
        } else if (!shouldRun && isVerbatimFrameLoopRunning) {
            stopVerbatimFrameLoop()
        }
    }

    fun stopVerbatimFrameLoop() {
        if (isVerbatimFrameLoopRunning) {
            binding.lyricsRecyclerView.removeCallbacks(verbatimFrameRunnable)
            isVerbatimFrameLoopRunning = false
        }
    }

    fun cancel() {
        stopVerbatimFrameLoop()
        lyricScrollResumeJob?.cancel()
        lyricScrollResumeJob = null
    }

    companion object {
        private const val MANUAL_SCROLL_RESUME_DELAY_MS = 3500L
        private const val LYRIC_ANCHOR_RATIO = 0.38f
        private const val LYRIC_TRANSITION_LEAD_MS = 240L
        private const val ESTIMATED_HALF_ITEM_DP = 24
    }
}
