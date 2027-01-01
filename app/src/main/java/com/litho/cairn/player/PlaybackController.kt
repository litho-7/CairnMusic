package com.litho.cairn.player

import android.content.ComponentName
import android.content.Context
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ShuffleOrder
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.litho.cairn.data.local.AudioTechnicalInfo
import com.litho.cairn.data.model.Track
import com.litho.cairn.data.repository.MusicRepository
import com.litho.cairn.diagnostics.CairnLogger
import com.litho.cairn.flavor.AudioDiskCache
import com.litho.cairn.flavor.OnlineSourceEngine
import com.litho.cairn.flavor.PluginExecutionException
import com.litho.cairn.lyrics.LyricsLoader
import com.litho.cairn.lyrics.ParsedLyrics
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class PlaybackAudioFormat(
    val mimeType: String? = null,
    val sampleRateHz: Int = 0,
    val bitrateKbps: Int = 0,
    val bitDepth: Int = 0
)

data class PlaybackUiState(
    val currentTrack: Track? = null,
    val previousTrack: Track? = null,
    val nextTrack: Track? = null,
    val resolvingTrack: Track? = null,
    val resolvingPlayWhenReady: Boolean = true,
    val queue: List<Track> = emptyList(),
    val currentIndex: Int = -1,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val playWhenReady: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val repeatMode: Int = Player.REPEAT_MODE_ALL,
    val shuffleEnabled: Boolean = false,
    val lyrics: ParsedLyrics = ParsedLyrics(),
    val audioFormat: PlaybackAudioFormat? = null,
    val lastError: String? = null
) {
    val isResolving: Boolean get() = resolvingTrack != null
    val isLoading: Boolean get() = isResolving || isBuffering
    val displayTrack: Track? get() = resolvingTrack ?: currentTrack

    /**
     * Effective play/pause transport intent displayed on play/pause buttons:
     * - While resolving: whether playback should auto-start once stream resolution finishes.
     * - While buffering: whether playback should start once buffering finishes.
     * - Otherwise: active playback state.
     */
    val isPlayIntended: Boolean
        get() = when {
            isResolving -> resolvingPlayWhenReady
            isBuffering -> playWhenReady
            else -> isPlaying
        }
}

/**
 * Lazy Media3 controller facade shared by Activities & Fragments.
 * Connects to [CairnPlaybackService] only when needed so cold start stays ultra-fast.
 */
class PlaybackController(
    private val appContext: Context,
    private val repository: MusicRepository,
    private val lyricsLoader: LyricsLoader,
    private val onlineSourceEngine: OnlineSourceEngine,
    private val audioDiskCache: AudioDiskCache? = null,
    private val playerPreferences: PlayerPreferences
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow(
        initialPlaybackUiState(playerPreferences.playMode.value)
    )
    val state: StateFlow<PlaybackUiState> = _state.asStateFlow()

    private var shuffleOrderJob: Job? = null

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var mediaController: MediaController? = null
    @Volatile
    private var servicePlayer: Player? = null
    private var pendingAction: ((MediaController) -> Unit)? = null
    private var progressJob: Job? = null
    private var lyricLoadJob: Job? = null
    private var resolveJob: Job? = null
    private var pendingResolveTracks: List<Track> = emptyList()
    private var pendingResolveIndex: Int = -1
    private var pendingSeekJob: Job? = null
    private var pendingSeekPositionMs: Long? = null
    private var pendingSeekTrackId: String? = null
    private var lastDispatchedSeekElapsedMs: Long = 0L
    private var sleepTimerJob: Job? = null
    private var loadingLyricsTrackId: String? = null
    private var cachedQueueTimeline: Timeline? = null
    private var cachedQueue: List<Track> = emptyList()
    private val smoothClock = SmoothPositionClock()
    @Volatile
    private var silentRecoveryTrackId: String? = null
    @Volatile
    private var silentRecoveryUntilMs: Long = 0L

    private val _sleepTimerMinutesRemaining = MutableStateFlow(0)
    val sleepTimerMinutesRemaining: StateFlow<Int> = _sleepTimerMinutesRemaining.asStateFlow()
    private val _sleepTimerState = MutableStateFlow(SleepTimerState())
    val sleepTimerState: StateFlow<SleepTimerState> = _sleepTimerState.asStateFlow()
    var sleepTimerSelectedMinutes: Int = 0
        private set
    var sleepTimerLastFinishCurrentTrack: Boolean = false
        private set

    private val playerListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            syncStateFromPlayer(player)
            if (events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION)) {
                cancelPendingSeek()
                loadLyricsIfNeeded(_state.value.currentTrack)
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            val extracted = extractAudioFormat(tracks)
            _state.update { prev ->
                val merged = mergePlaybackAudioFormats(prev.audioFormat, extracted)
                prev.copy(audioFormat = merged)
            }
        }

        @OptIn(UnstableApi::class)
        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int
        ) {
            resetMonotonicPosition(
                trackId = newPosition.mediaItem?.mediaId,
                mediaItemIndex = newPosition.mediaItemIndex,
                positionMs = newPosition.positionMs
            )
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) startProgressPolling() else stopProgressPolling()
        }

        override fun onPlayerError(error: PlaybackException) {
            CairnLogger.e(TAG, "Controller playback error code=${error.errorCode}", error)
            val currentId = _state.value.currentTrack?.id
            val isSilentRecovery = currentId != null &&
                currentId == silentRecoveryTrackId &&
                SystemClock.elapsedRealtime() <= silentRecoveryUntilMs
            if (isSilentRecovery) {
                silentRecoveryTrackId = null
                silentRecoveryUntilMs = 0L
                _state.update {
                    it.copy(
                        isPlaying = false,
                        isBuffering = true
                    )
                }
                return
            }
            _state.update {
                it.copy(
                    isPlaying = false,
                    isBuffering = false,
                    lastError = extractReadablePlaybackError(error)
                )
            }
        }
    }

    fun ensureConnected() {
        if (mediaController?.isConnected == true || controllerFuture != null) return
        if (mediaController != null) {
            mediaController = null
        }
        val token = SessionToken(appContext, ComponentName(appContext, CairnPlaybackService::class.java))
        val future = MediaController.Builder(appContext, token)
            .setListener(object : MediaController.Listener {
                override fun onDisconnected(controller: MediaController) {
                    if (mediaController === controller) {
                        mediaController = null
                    }
                    controllerFuture = null
                    cachedQueueTimeline = null
                    stopProgressPolling()
                    _state.update { it.copy(isPlaying = false, isBuffering = false) }
                }
            })
            .buildAsync()
        controllerFuture = future
        future.addListener(
            {
                controllerFuture = null
                runCatching { future.get() }.onSuccess { controller ->
                    mediaController = controller
                    controller.addListener(playerListener)
                    syncStateFromPlayer(controller)
                    if (controller.isPlaying) startProgressPolling()
                    controller.currentMediaItem?.let {
                        loadLyricsIfNeeded(CairnMediaItemMapper.fromMediaItem(it))
                    }
                    val action = pendingAction
                    pendingAction = null
                    action?.invoke(controller)
                }.onFailure { err ->
                    CairnLogger.w(TAG, "Failed to connect MediaController", err)
                    _state.update {
                        it.copy(
                            isBuffering = false,
                            lastError = "无法连接播放服务：${err.message ?: "请重试"}"
                        )
                    }
                }
            },
            ContextCompat.getMainExecutor(appContext)
        )
    }

    fun cancelResolving() {
        resolveJob?.cancel()
        resolveJob = null
        pendingResolveTracks = emptyList()
        pendingResolveIndex = -1
        val hadResolving = _state.value.resolvingTrack != null
        _state.update { it.copy(resolvingTrack = null, resolvingPlayWhenReady = true) }
        if (hadResolving) {
            val active = _state.value.currentTrack
            if (active != null) {
                loadLyricsIfNeeded(active, forceReload = true)
            } else {
                loadLyricsIfNeeded(null)
            }
        }
    }

    fun playTracks(
        tracks: List<Track>,
        startIndex: Int = 0,
        preferLocalMatch: Boolean = true,
        onStarted: (() -> Unit)? = null
    ) {
        if (tracks.isEmpty()) return
        val effectiveTracks = if (preferLocalMatch) {
            tracks.map { track ->
                if (track.isOnline) resolvePlayableLocalMatch(track) ?: track else track
            }
        } else {
            tracks
        }
        val safeIndex = startIndex.coerceIn(0, effectiveTracks.lastIndex)
        val target = effectiveTracks[safeIndex]

        if (target.isOnline && _state.value.resolvingTrack?.id == target.id && resolveJob?.isActive == true) {
            return
        }

        resolveJob?.cancel()

        if (target.isLocal) {
            pendingResolveTracks = emptyList()
            pendingResolveIndex = -1
            _state.update { it.copy(resolvingTrack = null, resolvingPlayWhenReady = true, lastError = null) }
            scope.launch {
                repository.cacheTracks(effectiveTracks.filter { it.isOnline })
            }
            startMediaItems(effectiveTracks, safeIndex, autoPlay = true)
            onStarted?.invoke()
            return
        }

        pendingResolveTracks = effectiveTracks
        pendingResolveIndex = safeIndex
        _state.update { prev ->
            val keepLyrics = prev.displayTrack?.id == target.id
            prev.copy(
                resolvingTrack = target,
                resolvingPlayWhenReady = true,
                lastError = null,
                lyrics = if (keepLyrics) prev.lyrics else ParsedLyrics()
            )
        }
        loadLyricsIfNeeded(target)
        resolveJob = scope.launch {
            try {
                repository.cacheTracks(effectiveTracks.filter { it.isOnline })
                val quality = onlineSourceEngine.getPreferredQuality()
                val isCachedOnDisk = withContext(Dispatchers.IO) {
                    runCatching { audioDiskCache?.isFullyCached(target.id, quality) == true }.getOrDefault(false)
                }
                if (isCachedOnDisk) {
                    val autoPlay = _state.value.resolvingPlayWhenReady
                    pendingResolveTracks = emptyList()
                    pendingResolveIndex = -1
                    startMediaItems(effectiveTracks, safeIndex, autoPlay = autoPlay)
                    onStarted?.invoke()
                    return@launch
                }

                val resolved = withTimeoutOrNull(30_000L) {
                    withContext(Dispatchers.IO) {
                        onlineSourceEngine.resolveStream(target, quality)
                    }
                }
                if (resolved == null) {
                    clearResolvingFailure(target.id, "无法解析「${target.title}」的播放链接")
                    return@launch
                }
                val autoPlay = _state.value.resolvingPlayWhenReady
                pendingResolveTracks = emptyList()
                pendingResolveIndex = -1
                startMediaItems(effectiveTracks, safeIndex, autoPlay = autoPlay)
                onStarted?.invoke()
            } catch (te: TimeoutCancellationException) {
                CairnLogger.w(TAG, "Stream resolve timed out for ${target.id}", te)
                clearResolvingFailure(target.id, "解析「${target.title}」超时，请稍后重试或切换音源")
            } catch (ce: CancellationException) {
                if (_state.value.resolvingTrack?.id == target.id) {
                    pendingResolveTracks = emptyList()
                    pendingResolveIndex = -1
                    _state.update { it.copy(resolvingTrack = null, resolvingPlayWhenReady = true) }
                }
                throw ce
            } catch (pe: PluginExecutionException) {
                CairnLogger.w(TAG, "Plugin execution failed for ${target.id}: ${pe.userMessage}", pe)
                clearResolvingFailure(target.id, pe.userMessage)
            } catch (t: Throwable) {
                CairnLogger.e(TAG, "Stream resolve failed for ${target.id}", t)
                clearResolvingFailure(
                    target.id,
                    t.message?.takeIf { m -> m.isNotBlank() } ?: "无法解析「${target.title}」的播放链接"
                )
            }
        }
    }

    private fun clearResolvingFailure(targetTrackId: String, errorMessage: String) {
        if (_state.value.resolvingTrack?.id == targetTrackId) {
            pendingResolveTracks = emptyList()
            pendingResolveIndex = -1
        }
        _state.update {
            it.copy(
                resolvingTrack = null,
                resolvingPlayWhenReady = true,
                lastError = errorMessage
            )
        }
        val active = _state.value.currentTrack
        if (active != null) {
            loadLyricsIfNeeded(active, forceReload = true)
        } else {
            loadLyricsIfNeeded(null)
        }
    }

    private fun startMediaItems(tracks: List<Track>, safeIndex: Int, autoPlay: Boolean = true) {
        val target = tracks[safeIndex]
        val prevOptimistic = if (tracks.size > 1 && safeIndex > 0) tracks[safeIndex - 1] else null
        val nextOptimistic = if (tracks.size > 1 && safeIndex < tracks.lastIndex) tracks[safeIndex + 1] else null
        CairnLogger.breadcrumb("PLAYBACK", "Start queue size=${tracks.size} index=$safeIndex source=${target.sourceType} autoPlay=$autoPlay")
        _state.update { prev ->
            val keepLyrics = prev.displayTrack?.id == target.id
            prev.copy(
                currentTrack = target,
                previousTrack = prevOptimistic,
                nextTrack = nextOptimistic,
                queue = tracks,
                currentIndex = safeIndex,
                resolvingTrack = null,
                resolvingPlayWhenReady = true,
                isPlaying = false,
                isBuffering = target.isOnline,
                playWhenReady = autoPlay,
                positionMs = 0L,
                durationMs = target.durationMs,
                lyrics = if (keepLyrics) prev.lyrics else ParsedLyrics()
            )
        }
        withController { controller ->
            val shouldPlay = _state.value.playWhenReady
            val quality = onlineSourceEngine.getPreferredQuality()
            val items = tracks.map { CairnMediaItemMapper.toMediaItem(it, if (it.isOnline) quality else null) }
            resetMonotonicPosition(target.id, safeIndex, 0L)
            controller.setMediaItems(items, safeIndex, 0L)
            controller.playWhenReady = shouldPlay
            controller.prepare()
            if (shouldPlay) {
                controller.play()
            } else {
                controller.pause()
            }
            syncStateFromPlayer(controller)
            if (controller.shuffleModeEnabled) {
                refreshPersonalizedShuffleOrder(tracks, safeIndex)
            }
            if (target.isOnline &&
                (controller.playbackState == Player.STATE_IDLE || controller.playbackState == Player.STATE_BUFFERING)
            ) {
                _state.update { it.copy(isBuffering = true, playWhenReady = shouldPlay) }
            }
            loadLyricsIfNeeded(target)
        }
    }

    fun playNext(track: Track) {
        val effectiveTrack = if (track.isOnline) resolvePlayableLocalMatch(track) ?: track else track
        scope.launch {
            if (effectiveTrack.isOnline) repository.cacheTrack(effectiveTrack)
        }
        withController { controller ->
            val quality = onlineSourceEngine.getPreferredQuality()
            val item = CairnMediaItemMapper.toMediaItem(effectiveTrack, if (effectiveTrack.isOnline) quality else null)
            if (controller.mediaItemCount == 0) {
                controller.setMediaItem(item)
                controller.prepare()
                controller.play()
            } else {
                val insertIndex = (controller.currentMediaItemIndex + 1).coerceAtMost(controller.mediaItemCount)
                controller.addMediaItem(insertIndex, item)
            }
            syncStateFromPlayer(controller)
        }
    }

    private fun resolvePlayableLocalMatch(onlineTrack: Track): Track? {
        val local = repository.findMatchedLocalTrack(onlineTrack) ?: return null
        val path = local.filePath
        val hasValidFile = !path.isNullOrBlank() && java.io.File(path).isFile
        val hasUri = !local.contentUri.isNullOrBlank()
        if (!hasValidFile && !hasUri) return null
        return local
    }

    fun playQueueIndex(index: Int) {
        withController { controller ->
            if (index in 0 until controller.mediaItemCount) {
                resetMonotonicPosition(controller.getMediaItemAt(index).mediaId, index, 0L)
                controller.seekToDefaultPosition(index)
                controller.prepare()
                controller.play()
            }
        }
    }

    fun togglePlayPause() {
        val current = _state.value
        if (current.isResolving) {
            val nextAutoPlay = !current.resolvingPlayWhenReady
            _state.update { it.copy(resolvingPlayWhenReady = nextAutoPlay) }
            // If user explicitly requests pause while loading a new track, also silence any
            // previously playing track immediately so audio stops right away.
            if (!nextAutoPlay) {
                mediaController?.takeIf { it.isConnected }?.let { controller ->
                    if (controller.isPlaying || controller.playWhenReady) {
                        controller.pause()
                    }
                }
            }
            return
        }
        if (mediaController?.isConnected != true && current.currentTrack != null) {
            _state.update { it.copy(playWhenReady = !it.playWhenReady) }
            return
        }
        withController { controller ->
            if (controller.isPlaying || (controller.playWhenReady && controller.playbackState == Player.STATE_BUFFERING)) {
                controller.pause()
            } else {
                if (controller.playbackState == Player.STATE_IDLE && controller.mediaItemCount > 0) {
                    controller.prepare()
                }
                controller.play()
            }
            syncStateFromPlayer(controller)
        }
    }

    fun skipToNext() {
        if (_state.value.isResolving) {
            val nextIdx = pendingResolveIndex + 1
            if (nextIdx in pendingResolveTracks.indices) {
                playTracks(pendingResolveTracks, nextIdx)
                return
            }
            cancelResolving()
        }
        withController { controller ->
            val currentItem = controller.currentMediaItem
            if (currentItem != null) {
                if (isEarlyTrackSkip(controller.currentPosition, controller.duration)) {
                    val skippedId = currentItem.mediaId
                    scope.launch { repository.recordTrackSkip(skippedId) }
                }
            }
            if (controller.hasNextMediaItem()) {
                val nextIdx = controller.nextMediaItemIndex
                val nextId = if (nextIdx in 0 until controller.mediaItemCount) controller.getMediaItemAt(nextIdx).mediaId else null
                resetMonotonicPosition(nextId, nextIdx, 0L)
                controller.seekToNextMediaItem()
                controller.play()
                syncStateFromPlayer(controller)
            }
        }
    }

    fun skipToPrevious() {
        if (_state.value.isResolving) {
            val prevIdx = pendingResolveIndex - 1
            if (prevIdx in pendingResolveTracks.indices) {
                playTracks(pendingResolveTracks, prevIdx)
                return
            }
            cancelResolving()
        }
        withController { controller ->
            if (controller.currentPosition > 3_500L) {
                resetMonotonicPosition(controller.currentMediaItem?.mediaId, controller.currentMediaItemIndex, 0L)
                controller.seekTo(0L)
            } else if (controller.hasPreviousMediaItem()) {
                val prevIdx = controller.previousMediaItemIndex
                val prevId = if (prevIdx in 0 until controller.mediaItemCount) controller.getMediaItemAt(prevIdx).mediaId else null
                resetMonotonicPosition(prevId, prevIdx, 0L)
                controller.seekToPreviousMediaItem()
                controller.play()
                syncStateFromPlayer(controller)
            } else {
                resetMonotonicPosition(controller.currentMediaItem?.mediaId, controller.currentMediaItemIndex, 0L)
                controller.seekTo(0L)
            }
        }
    }

    fun skipToPreviousTrack() {
        if (_state.value.isResolving) {
            val prevIdx = pendingResolveIndex - 1
            if (prevIdx in pendingResolveTracks.indices) {
                playTracks(pendingResolveTracks, prevIdx)
                return
            }
            cancelResolving()
        }
        withController { controller ->
            if (controller.hasPreviousMediaItem()) {
                val prevIdx = controller.previousMediaItemIndex
                val prevId = if (prevIdx in 0 until controller.mediaItemCount) controller.getMediaItemAt(prevIdx).mediaId else null
                resetMonotonicPosition(prevId, prevIdx, 0L)
                controller.seekToPreviousMediaItem()
                controller.play()
                syncStateFromPlayer(controller)
            } else {
                resetMonotonicPosition(controller.currentMediaItem?.mediaId, controller.currentMediaItemIndex, 0L)
                controller.seekTo(0L)
            }
        }
    }

    fun seekTo(positionMs: Long) {
        withController { controller ->
            val clamped = positionMs.coerceAtLeast(0L)
            val trackId = controller.currentMediaItem?.mediaId
            resetMonotonicPosition(trackId, controller.currentMediaItemIndex, clamped)
            _state.update { it.copy(positionMs = clamped) }

            val now = SystemClock.elapsedRealtime()
            val elapsed = now - lastDispatchedSeekElapsedMs
            if (pendingSeekJob?.isActive != true && elapsed >= SEEK_COALESCE_INTERVAL_MS) {
                lastDispatchedSeekElapsedMs = now
                controller.seekTo(clamped)
                return@withController
            }

            pendingSeekPositionMs = clamped
            pendingSeekTrackId = trackId
            if (pendingSeekJob?.isActive == true) return@withController
            val waitMs = (SEEK_COALESCE_INTERVAL_MS - elapsed).coerceIn(1L, SEEK_COALESCE_INTERVAL_MS)
            pendingSeekJob = scope.launch {
                delay(waitMs)
                val targetPos = pendingSeekPositionMs ?: return@launch
                val targetTrackId = pendingSeekTrackId
                pendingSeekPositionMs = null
                pendingSeekTrackId = null
                pendingSeekJob = null
                lastDispatchedSeekElapsedMs = SystemClock.elapsedRealtime()
                val active = activeMainThreadPlayer() ?: return@launch
                if (targetTrackId != null && active.currentMediaItem?.mediaId != targetTrackId) return@launch
                active.seekTo(targetPos)
            }
        }
    }

    private fun cancelPendingSeek() {
        pendingSeekJob?.cancel()
        pendingSeekJob = null
        pendingSeekPositionMs = null
        pendingSeekTrackId = null
    }

    fun cycleRepeatMode() {
        withController { controller ->
            controller.repeatMode = when (controller.repeatMode) {
                Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                else -> Player.REPEAT_MODE_OFF
            }
            persistPlayMode(controller.repeatMode, controller.shuffleModeEnabled)
            syncStateFromPlayer(controller)
        }
    }

    /**
     * Unified 3-state play mode cycle: List Repeat -> Single Repeat -> Shuffle -> List Repeat.
     */
    fun cyclePlayMode() {
        withController { controller ->
            val enteringShuffle = when {
                controller.shuffleModeEnabled -> {
                    controller.shuffleModeEnabled = false
                    controller.repeatMode = Player.REPEAT_MODE_ALL
                    playerPreferences.setPlayMode(PlayMode.LIST_REPEAT)
                    false
                }
                controller.repeatMode == Player.REPEAT_MODE_ONE -> {
                    controller.shuffleModeEnabled = true
                    controller.repeatMode = Player.REPEAT_MODE_ALL
                    playerPreferences.setPlayMode(PlayMode.SHUFFLE)
                    true
                }
                else -> {
                    controller.shuffleModeEnabled = false
                    controller.repeatMode = Player.REPEAT_MODE_ONE
                    playerPreferences.setPlayMode(PlayMode.SINGLE_REPEAT)
                    false
                }
            }
            syncStateFromPlayer(controller)
            if (enteringShuffle) {
                refreshPersonalizedShuffleOrder(_state.value.queue, controller.currentMediaItemIndex)
            }
        }
    }

    fun toggleShuffle() {
        withController { controller ->
            val enabled = !controller.shuffleModeEnabled
            controller.shuffleModeEnabled = enabled
            if (enabled) {
                controller.repeatMode = Player.REPEAT_MODE_ALL
            }
            persistPlayMode(controller.repeatMode, enabled)
            syncStateFromPlayer(controller)
            if (enabled) {
                refreshPersonalizedShuffleOrder(_state.value.queue, controller.currentMediaItemIndex)
            }
        }
    }

    fun updateShufflePreference(preference: ShufflePreference, reshuffle: Boolean = true) {
        playerPreferences.setShufflePreference(preference)
        if (reshuffle && _state.value.shuffleEnabled) {
            val currentQueue = _state.value.queue
            val anchorIdx = _state.value.currentIndex
            refreshPersonalizedShuffleOrder(currentQueue, anchorIdx, preference)
        }
    }

    @OptIn(UnstableApi::class)
    internal fun refreshPersonalizedShuffleOrder(
        queueSnapshot: List<Track>,
        anchorIndex: Int,
        preference: ShufflePreference = playerPreferences.shufflePreference.value
    ) {
        if (queueSnapshot.size <= 1) return
        shuffleOrderJob?.cancel()
        val trackIds = queueSnapshot.map { it.id }
        shuffleOrderJob = scope.launch {
            val statsMap = repository.getTrackPlayStats(trackIds)
            val favoriteIds = repository.favoriteIds.value
            val order = withContext(Dispatchers.Default) {
                PersonalizedShuffleEngine.generateOrder(
                    queue = queueSnapshot,
                    anchorIndex = anchorIndex,
                    preference = preference,
                    favoriteIds = favoriteIds,
                    statsMap = statsMap
                )
            }
            val exo = servicePlayer as? ExoPlayer ?: return@launch
            if (exo.mediaItemCount != queueSnapshot.size || !exo.shuffleModeEnabled) return@launch
            exo.setShuffleOrder(ShuffleOrder.DefaultShuffleOrder(order, System.nanoTime()))
            mediaController?.takeIf { it.isConnected }?.let(::syncStateFromPlayer)
                ?: syncStateFromPlayer(exo)
        }
    }

    private fun persistPlayMode(repeatMode: Int, shuffleEnabled: Boolean) {
        playerPreferences.setPlayMode(resolvePlayMode(repeatMode, shuffleEnabled))
    }

    @OptIn(UnstableApi::class)
    internal fun attachServicePlayer(player: Player) {
        servicePlayer = player
        (player as? ExoPlayer)?.pauseAtEndOfMediaItems = _sleepTimerState.value.waitingForTrackEnd
    }

    internal fun detachServicePlayer(player: Player) {
        if (servicePlayer === player) {
            servicePlayer = null
        }
    }

    fun currentPositionExactMs(): Long {
        val livePlayer = activeMainThreadPlayer()
        return if (livePlayer != null) {
            resolveSmoothPosition(livePlayer)
        } else {
            _state.value.positionMs
        }
    }

    private fun activeMainThreadPlayer(): Player? {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            servicePlayer?.let { return it }
        }
        return mediaController?.takeIf { it.isConnected }
    }

    private fun resetMonotonicPosition(trackId: String?, mediaItemIndex: Int, positionMs: Long) {
        smoothClock.reset(trackId, mediaItemIndex, positionMs, SystemClock.elapsedRealtime())
    }

    /**
     * Phase-locks a smooth [SystemClock.elapsedRealtime] visual clock onto the live [Player]
     * audio position so 60/120fps verbatim lyric sweeps neither lag behind audio nor stutter
     * from discrete AudioTrack HAL timestamp quantization steps.
     */
    private fun resolveSmoothPosition(player: Player): Long {
        return smoothClock.resolve(
            trackId = player.currentMediaItem?.mediaId,
            mediaItemIndex = player.currentMediaItemIndex,
            rawPositionMs = player.currentPosition,
            isPlaying = player.isPlaying,
            isBuffering = player.playbackState == Player.STATE_BUFFERING,
            playbackSpeed = player.playbackParameters.speed,
            nowMs = SystemClock.elapsedRealtime()
        )
    }

    fun switchOnlineQuality(newQuality: String, onFinished: ((Boolean) -> Unit)? = null) {
        val track = _state.value.currentTrack ?: run {
            onlineSourceEngine.setPreferredQuality(newQuality)
            onFinished?.invoke(false)
            return
        }
        val oldQuality = onlineSourceEngine.getPreferredQuality()
        if (oldQuality == newQuality) {
            onFinished?.invoke(false)
            return
        }
        onlineSourceEngine.setPreferredQuality(newQuality)
        if (!track.isOnline) {
            onFinished?.invoke(true)
            return
        }
        onlineSourceEngine.invalidateStreamCache(track.id, oldQuality)
        _state.update { it.copy(audioFormat = null, isBuffering = true) }
        val resumePosMs = currentPositionExactMs()
        val shouldPlay = _state.value.isPlaying || _state.value.playWhenReady
        withController { controller ->
            val currentIdx = controller.currentMediaItemIndex.takeIf { it >= 0 } ?: 0
            val item = CairnMediaItemMapper.toMediaItem(track, newQuality)
            controller.replaceMediaItem(currentIdx, item)
            controller.seekTo(currentIdx, resumePosMs)
            controller.playWhenReady = shouldPlay
            controller.prepare()
            if (shouldPlay) controller.play()
            syncStateFromPlayer(controller)
            onFinished?.invoke(true)
        }
    }

    fun streamPairedTrackOnline(
        localTrackId: String,
        onlineTrack: Track,
        newQuality: String,
        onFinished: ((Boolean) -> Unit)? = null
    ) {
        onlineSourceEngine.setPreferredQuality(newQuality)
        val resumePosMs = currentPositionExactMs()
        val shouldPlay = _state.value.isPlaying || _state.value.playWhenReady
        scope.launch {
            repository.cacheTrack(onlineTrack)
        }
        _state.update { it.copy(audioFormat = null, isBuffering = true) }
        withController { controller ->
            val currentIdx = controller.currentMediaItemIndex.takeIf { it >= 0 } ?: 0
            val item = CairnMediaItemMapper.toMediaItem(onlineTrack, newQuality)
            if (controller.mediaItemCount > currentIdx &&
                controller.getMediaItemAt(currentIdx).mediaId == localTrackId
            ) {
                controller.replaceMediaItem(currentIdx, item)
            } else {
                controller.setMediaItem(item)
            }
            cachedQueueTimeline = null
            val targetIdx = controller.currentMediaItemIndex.takeIf { it >= 0 } ?: 0
            controller.seekTo(targetIdx, resumePosMs)
            controller.playWhenReady = shouldPlay
            controller.prepare()
            if (shouldPlay) controller.play() else controller.pause()
            syncStateFromPlayer(controller)
            onFinished?.invoke(true)
        }
    }

    /**
     * Replaces matching entries in the active queue (e.g., switching an online track to its
     * newly linked local file or updating a local track's metadata after unlinking) while
     * preserving playback position and play/pause intent.
     */
    fun replaceTrackInQueue(
        oldTrackId: String,
        replacement: Track,
        preservePosition: Boolean = true
    ) {
        val wasResolvingTarget = _state.value.resolvingTrack?.id == oldTrackId
        if (wasResolvingTarget) {
            resolveJob?.cancel()
            val updatedList = pendingResolveTracks.map { if (it.id == oldTrackId) replacement else it }
            val idx = pendingResolveIndex.takeIf { it in updatedList.indices } ?: 0
            pendingResolveTracks = emptyList()
            pendingResolveIndex = -1
            if (updatedList.isNotEmpty()) {
                startMediaItems(updatedList, idx, autoPlay = _state.value.resolvingPlayWhenReady)
            }
            return
        }

        val currentTrack = _state.value.currentTrack
        val resumePosMs = if (preservePosition) currentPositionExactMs() else 0L
        val shouldPlay = _state.value.isPlaying || _state.value.playWhenReady
        val isSamePlaybackUri = currentTrack != null &&
            currentTrack.id == oldTrackId &&
            currentTrack.toPlaybackUri() == replacement.toPlaybackUri()

        withController { controller ->
            val quality = onlineSourceEngine.getPreferredQuality()
            val newItem = CairnMediaItemMapper.toMediaItem(
                replacement,
                if (replacement.isOnline) quality else null
            )
            val currentIdx = controller.currentMediaItemIndex
            var replacedCurrent = false
            var replacedAny = false
            for (i in 0 until controller.mediaItemCount) {
                if (controller.getMediaItemAt(i).mediaId == oldTrackId) {
                    controller.replaceMediaItem(i, newItem)
                    replacedAny = true
                    if (i == currentIdx) {
                        replacedCurrent = true
                    }
                }
            }
            if (!replacedAny) return@withController
            cachedQueueTimeline = null
            if (replacedCurrent) {
                if (!isSamePlaybackUri || controller.playbackState == Player.STATE_IDLE) {
                    val targetPos = if (replacement.durationMs > 0L) {
                        resumePosMs.coerceIn(0L, replacement.durationMs)
                    } else {
                        resumePosMs.coerceAtLeast(0L)
                    }
                    controller.seekTo(currentIdx, targetPos)
                    controller.playWhenReady = shouldPlay
                    controller.prepare()
                    if (shouldPlay) controller.play() else controller.pause()
                }
                _state.update { prev ->
                    prev.copy(
                        currentTrack = replacement,
                        audioFormat = if (isSamePlaybackUri) prev.audioFormat else null
                    )
                }
                loadLyricsIfNeeded(replacement, forceReload = true)
            }
            syncStateFromPlayer(controller)
        }
    }

    fun updateProbedAudioFormat(trackId: String, info: AudioTechnicalInfo) {
        _state.update { prev ->
            if (prev.currentTrack?.id != trackId) return@update prev
            val probed = PlaybackAudioFormat(
                mimeType = info.mimeType,
                sampleRateHz = info.sampleRateHz,
                bitrateKbps = info.bitrateKbps,
                bitDepth = info.bitDepth
            )
            prev.copy(audioFormat = mergePlaybackAudioFormats(prev.audioFormat, probed))
        }
    }

    fun removeTrackFromQueue(trackId: String) {
        withController { controller ->
            var removedAny = false
            for (i in controller.mediaItemCount - 1 downTo 0) {
                if (controller.getMediaItemAt(i).mediaId == trackId) {
                    controller.removeMediaItem(i)
                    removedAny = true
                }
            }
            if (removedAny) {
                cachedQueueTimeline = null
                if (controller.mediaItemCount == 0) {
                    controller.stop()
                }
                syncStateFromPlayer(controller)
            }
        }
    }

    internal fun markSilentRecoveryAttempt(trackId: String) {
        silentRecoveryTrackId = trackId
        silentRecoveryUntilMs = SystemClock.elapsedRealtime() + SILENT_RECOVERY_WINDOW_MS
    }

    internal fun reportPlaybackWarning(message: String) {
        _state.update {
            it.copy(
                isPlaying = false,
                isBuffering = false,
                playWhenReady = false,
                lastError = message
            )
        }
    }

    fun clearError() {
        _state.update { it.copy(lastError = null) }
    }

    fun findTrackInQueue(trackId: String): Track? {
        return _state.value.queue.firstOrNull { it.id == trackId }
            ?: _state.value.currentTrack?.takeIf { it.id == trackId }
    }

    internal fun updateCurrentLyrics(trackId: String, parsedLyrics: ParsedLyrics) {
        if (_state.value.displayTrack?.id == trackId) {
            _state.update { it.copy(lyrics = parsedLyrics) }
        }
    }

    private fun withController(action: (MediaController) -> Unit) {
        val current = mediaController?.takeIf { it.isConnected }
        if (current != null) {
            action(current)
        } else {
            mediaController = null
            pendingAction = action
            ensureConnected()
        }
    }

    private fun syncStateFromPlayer(player: Player) {
        val timeline = player.currentTimeline
        if (timeline !== cachedQueueTimeline || cachedQueue.size != player.mediaItemCount) {
            cachedQueue = buildList(player.mediaItemCount) {
                for (i in 0 until player.mediaItemCount) {
                    add(CairnMediaItemMapper.fromMediaItem(player.getMediaItemAt(i)))
                }
            }
            cachedQueueTimeline = timeline
        }
        val queue = cachedQueue
        val currentIndex = player.currentMediaItemIndex
        val currentItem = player.currentMediaItem
        val currentTrack = if (currentIndex in queue.indices &&
            (currentItem == null || queue[currentIndex].id == currentItem.mediaId)
        ) {
            queue[currentIndex]
        } else {
            currentItem?.let(CairnMediaItemMapper::fromMediaItem)
        }
        val prevIndex = player.previousMediaItemIndex
        val nextIndex = player.nextMediaItemIndex
        val previousTrack = if (prevIndex != C.INDEX_UNSET && prevIndex != currentIndex && prevIndex in queue.indices) {
            queue[prevIndex]
        } else {
            null
        }
        val nextTrack = if (nextIndex != C.INDEX_UNSET && nextIndex != currentIndex && nextIndex in queue.indices) {
            queue[nextIndex]
        } else {
            null
        }
        val rawDuration = player.duration.takeIf { it > 0L } ?: currentTrack?.durationMs ?: 0L
        val playWhenReady = player.playWhenReady
        val isBuffering = player.playbackState == Player.STATE_BUFFERING

        val syncedPos = resolveSmoothPosition(activeMainThreadPlayer() ?: player)
        val liveFormat = extractAudioFormat(player.currentTracks)
        _state.update { prev ->
            if (player.mediaItemCount == 0 && prev.isBuffering && prev.currentTrack != null) {
                return@update prev
            }
            val keepLyrics = prev.isResolving || prev.currentTrack?.id == currentTrack?.id
            val keepFormat = prev.currentTrack?.id == currentTrack?.id
            prev.copy(
                currentTrack = currentTrack,
                previousTrack = previousTrack,
                nextTrack = nextTrack,
                queue = queue,
                currentIndex = currentIndex,
                isPlaying = player.isPlaying,
                isBuffering = isBuffering,
                playWhenReady = playWhenReady,
                positionMs = syncedPos,
                durationMs = rawDuration,
                repeatMode = player.repeatMode,
                shuffleEnabled = player.shuffleModeEnabled,
                lyrics = if (keepLyrics) prev.lyrics else ParsedLyrics(),
                audioFormat = if (keepFormat) mergePlaybackAudioFormats(prev.audioFormat, liveFormat) else liveFormat
            )
        }
    }

    @OptIn(UnstableApi::class)
    private fun extractAudioFormat(tracks: Tracks): PlaybackAudioFormat? {
        for (group in tracks.groups) {
            if (group.type != C.TRACK_TYPE_AUDIO) continue
            for (i in 0 until group.length) {
                if (!group.isTrackSelected(i)) continue
                val fmt = group.getTrackFormat(i)
                val mime = fmt.sampleMimeType ?: fmt.containerMimeType
                val sampleRate = fmt.sampleRate.takeIf { it > 0 } ?: 0
                val bitrate = fmt.bitrate.takeIf { it > 0 }?.div(1000) ?: 0
                val bitDepth = when (fmt.pcmEncoding) {
                    C.ENCODING_PCM_8BIT -> 8
                    C.ENCODING_PCM_16BIT -> 16
                    C.ENCODING_PCM_24BIT, C.ENCODING_PCM_24BIT_BIG_ENDIAN -> 24
                    C.ENCODING_PCM_32BIT, C.ENCODING_PCM_32BIT_BIG_ENDIAN, C.ENCODING_PCM_FLOAT -> 32
                    else -> 0
                }
                if (mime != null || sampleRate > 0 || bitrate > 0 || bitDepth > 0) {
                    return PlaybackAudioFormat(
                        mimeType = mime,
                        sampleRateHz = sampleRate,
                        bitrateKbps = bitrate,
                        bitDepth = bitDepth
                    )
                }
            }
        }
        return null
    }

    fun ensureLyricsLoaded() {
        val active = _state.value.displayTrack ?: return
        if (_state.value.lyrics.isEmpty) {
            loadLyricsIfNeeded(active)
        }
    }

    fun reloadLyrics() {
        val active = _state.value.displayTrack ?: return
        lyricLoadJob?.cancel()
        loadingLyricsTrackId = active.id
        lyricLoadJob = scope.launch {
            try {
                val loaded = lyricsLoader.load(active)
                if (_state.value.displayTrack?.id == active.id) {
                    _state.update { it.copy(lyrics = loaded) }
                }
            } finally {
                if (loadingLyricsTrackId == active.id) {
                    loadingLyricsTrackId = null
                }
            }
        }
    }

    private fun loadLyricsIfNeeded(track: Track?, forceReload: Boolean = false) {
        if (track == null) {
            lyricLoadJob?.cancel()
            loadingLyricsTrackId = null
            _state.update { it.copy(lyrics = ParsedLyrics()) }
            return
        }
        if (!forceReload && track.id == _state.value.displayTrack?.id && !_state.value.lyrics.isEmpty) {
            return
        }
        if (!forceReload && track.id == loadingLyricsTrackId && lyricLoadJob?.isActive == true) {
            return
        }
        lyricLoadJob?.cancel()
        loadingLyricsTrackId = track.id
        lyricLoadJob = scope.launch {
            try {
                val loaded = lyricsLoader.load(track)
                if (_state.value.displayTrack?.id == track.id) {
                    _state.update { it.copy(lyrics = loaded) }
                }
            } finally {
                if (loadingLyricsTrackId == track.id) {
                    loadingLyricsTrackId = null
                }
            }
        }
    }

    private fun startProgressPolling() {
        if (progressJob?.isActive == true) return
        progressJob = scope.launch {
            while (isActive) {
                val controller = activeMainThreadPlayer()
                if (controller != null && controller.isPlaying) {
                    val pos = resolveSmoothPosition(controller)
                    val dur = controller.duration.takeIf { it > 0L } ?: _state.value.durationMs
                    _state.update { it.copy(positionMs = pos, durationMs = dur) }
                }
                delay(350L)
            }
        }
    }

    private fun extractReadablePlaybackError(error: PlaybackException): String {
        if (error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ||
            error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED
        ) {
            val isLocal = _state.value.currentTrack?.isLocal == true
            return if (isLocal) {
                "本地音频解析异常（错误码 ${error.errorCode}），请尝试重新播放"
            } else {
                "音频流解析失败（错误码 ${error.errorCode}），请重试"
            }
        }
        var cursor: Throwable? = error.cause
        var ioMessage: String? = null
        while (cursor != null) {
            if (cursor is PluginExecutionException && cursor.userMessage.isNotBlank()) {
                return cursor.userMessage
            }
            if (cursor is IOException && !cursor.message.isNullOrBlank() && ioMessage == null) {
                ioMessage = cursor.message
            }
            cursor = cursor.cause
        }
        return ioMessage ?: error.localizedMessage ?: "播放失败"
    }

    private fun stopProgressPolling() {
        progressJob?.cancel()
        progressJob = null
    }

    fun setSleepTimer(minutes: Int, finishCurrentTrack: Boolean = false) {
        val clampedMinutes = minutes.coerceIn(0, SleepTimerState.MAX_TOTAL_MINUTES)
        if (clampedMinutes <= 0) {
            if (finishCurrentTrack) {
                setSleepTimerEndOfTrack()
            } else {
                cancelSleepTimer()
            }
            return
        }
        sleepTimerJob?.cancel()
        applyPauseAtEndOfMediaItems(false)
        sleepTimerSelectedMinutes = clampedMinutes
        sleepTimerLastFinishCurrentTrack = finishCurrentTrack

        val totalMs = clampedMinutes * 60_000L
        val deadlineElapsedMs = SystemClock.elapsedRealtime() + totalMs
        val initialState = SleepTimerState(
            mode = SleepTimerMode.COUNTDOWN,
            remainingMs = totalMs,
            selectedMinutes = clampedMinutes,
            finishCurrentTrack = finishCurrentTrack,
            waitingForTrackEnd = false
        )
        _sleepTimerState.value = initialState
        _sleepTimerMinutesRemaining.value = initialState.remainingMinutesRoundedUp

        sleepTimerJob = scope.launch {
            while (isActive) {
                val remaining = (deadlineElapsedMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                if (remaining <= 0L) break
                val nextState = SleepTimerState(
                    mode = SleepTimerMode.COUNTDOWN,
                    remainingMs = remaining,
                    selectedMinutes = clampedMinutes,
                    finishCurrentTrack = finishCurrentTrack,
                    waitingForTrackEnd = false
                )
                _sleepTimerState.value = nextState
                _sleepTimerMinutesRemaining.value = nextState.remainingMinutesRoundedUp
                delay(minOf(1_000L, remaining))
            }
            if (!isActive) return@launch

            val livePlayer = activeMainThreadPlayer()
            val isActivelyPlaying = livePlayer?.let {
                it.isPlaying || (it.playWhenReady && it.playbackState == Player.STATE_BUFFERING)
            } ?: (_state.value.isPlaying || _state.value.isResolving || (_state.value.isBuffering && _state.value.playWhenReady))

            if (finishCurrentTrack && isActivelyPlaying) {
                _sleepTimerMinutesRemaining.value = 0
                _sleepTimerState.value = SleepTimerState(
                    mode = SleepTimerMode.COUNTDOWN,
                    remainingMs = 0L,
                    selectedMinutes = clampedMinutes,
                    finishCurrentTrack = true,
                    waitingForTrackEnd = true
                )
                applyPauseAtEndOfMediaItems(true)
            } else {
                pauseForSleepTimer()
                clearSleepTimerState()
            }
        }
    }

    fun setSleepTimerEndOfTrack() {
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        sleepTimerSelectedMinutes = 0
        _sleepTimerMinutesRemaining.value = 0
        _sleepTimerState.value = SleepTimerState(
            mode = SleepTimerMode.END_OF_TRACK,
            remainingMs = 0L,
            selectedMinutes = 0,
            finishCurrentTrack = true,
            waitingForTrackEnd = true
        )
        applyPauseAtEndOfMediaItems(true)
    }

    fun cancelSleepTimer() {
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        clearSleepTimerState()
    }

    internal fun isSleepTimerWaitingForTrackEnd(): Boolean {
        return _sleepTimerState.value.waitingForTrackEnd
    }

    internal fun onSleepTimerTrackEndTriggered() {
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        clearSleepTimerState()
    }

    private fun clearSleepTimerState() {
        sleepTimerSelectedMinutes = 0
        _sleepTimerMinutesRemaining.value = 0
        _sleepTimerState.value = SleepTimerState()
        applyPauseAtEndOfMediaItems(false)
    }

    @OptIn(UnstableApi::class)
    private fun applyPauseAtEndOfMediaItems(enabled: Boolean) {
        (servicePlayer as? ExoPlayer)?.pauseAtEndOfMediaItems = enabled
    }

    private fun pauseForSleepTimer() {
        if (_state.value.isResolving) {
            _state.update { it.copy(resolvingPlayWhenReady = false) }
        }
        val livePlayer = activeMainThreadPlayer()
        if (livePlayer != null) {
            if (livePlayer.isPlaying || livePlayer.playWhenReady) {
                livePlayer.pause()
            }
            syncStateFromPlayer(livePlayer)
        } else if (_state.value.isPlaying || _state.value.playWhenReady) {
            _state.update { it.copy(isPlaying = false, playWhenReady = false) }
        }
    }

    companion object {
        private const val TAG = "CairnPlaybackCtrl"
        private const val SILENT_RECOVERY_WINDOW_MS = 2_000L
        private const val SEEK_COALESCE_INTERVAL_MS = 100L
    }
}
