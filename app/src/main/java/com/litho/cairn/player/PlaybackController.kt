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
        initialUiStateFromPreferences(playerPreferences.playMode.value)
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
    private var sleepTimerJob: Job? = null
    private var loadingLyricsTrackId: String? = null
    private var cachedQueueTimeline: Timeline? = null
    private var cachedQueue: List<Track> = emptyList()
    private var smoothAnchorTrackId: String? = null
    private var smoothAnchorIndex: Int = -1
    private var smoothAnchorMediaMs: Long = 0L
    private var smoothAnchorRealtimeMs: Long = 0L
    private var smoothLastRawPosMs: Long = -1L
    private var smoothLastEmittedMs: Long = 0L
    private var smoothClockInitialized: Boolean = false

    private val _sleepTimerMinutesRemaining = MutableStateFlow(0)
    val sleepTimerMinutesRemaining: StateFlow<Int> = _sleepTimerMinutesRemaining.asStateFlow()
    var sleepTimerSelectedMinutes: Int = 0
        private set

    private val playerListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            syncStateFromPlayer(player)
            if (events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION)) {
                loadLyricsIfNeeded(_state.value.currentTrack)
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            val extracted = extractAudioFormat(tracks)
            _state.update { prev ->
                val merged = mergeAudioFormats(prev.audioFormat, extracted)
                prev.copy(audioFormat = merged)
            }
        }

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
        _state.update { it.copy(resolvingTrack = null) }
    }

    fun playTracks(
        tracks: List<Track>,
        startIndex: Int = 0,
        onStarted: (() -> Unit)? = null
    ) {
        if (tracks.isEmpty()) return
        val safeIndex = startIndex.coerceIn(0, tracks.lastIndex)
        val target = tracks[safeIndex]

        if (target.isOnline && _state.value.resolvingTrack?.id == target.id && resolveJob?.isActive == true) {
            return
        }

        resolveJob?.cancel()

        if (target.isLocal) {
            _state.update { it.copy(resolvingTrack = null, lastError = null) }
            scope.launch {
                repository.cacheTracks(tracks.filter { it.isOnline })
            }
            startMediaItems(tracks, safeIndex)
            onStarted?.invoke()
            return
        }

        _state.update { it.copy(resolvingTrack = target, lastError = null) }
        resolveJob = scope.launch {
            try {
                repository.cacheTracks(tracks.filter { it.isOnline })
                val quality = onlineSourceEngine.getPreferredQuality()
                val isCachedOnDisk = withContext(Dispatchers.IO) {
                    runCatching { audioDiskCache?.isFullyCached(target.id, quality) == true }.getOrDefault(false)
                }
                if (isCachedOnDisk) {
                    startMediaItems(tracks, safeIndex)
                    onStarted?.invoke()
                    return@launch
                }

                val resolved = withTimeoutOrNull(30_000L) {
                    withContext(Dispatchers.IO) {
                        onlineSourceEngine.resolveStream(target, quality)
                    }
                }
                if (resolved == null) {
                    _state.update {
                        it.copy(
                            resolvingTrack = null,
                            lastError = "无法解析「${target.title}」的播放链接"
                        )
                    }
                    return@launch
                }
                startMediaItems(tracks, safeIndex)
                onStarted?.invoke()
            } catch (te: TimeoutCancellationException) {
                CairnLogger.w(TAG, "Stream resolve timed out for ${target.id}", te)
                _state.update {
                    it.copy(
                        resolvingTrack = null,
                        lastError = "解析「${target.title}」超时，请稍后重试或切换音源"
                    )
                }
            } catch (ce: CancellationException) {
                if (_state.value.resolvingTrack?.id == target.id) {
                    _state.update { it.copy(resolvingTrack = null) }
                }
                throw ce
            } catch (pe: PluginExecutionException) {
                CairnLogger.w(TAG, "Plugin execution failed for ${target.id}: ${pe.userMessage}", pe)
                _state.update {
                    it.copy(
                        resolvingTrack = null,
                        lastError = pe.userMessage
                    )
                }
            } catch (t: Throwable) {
                CairnLogger.e(TAG, "Stream resolve failed for ${target.id}", t)
                _state.update {
                    it.copy(
                        resolvingTrack = null,
                        lastError = t.message?.takeIf { m -> m.isNotBlank() }
                            ?: "无法解析「${target.title}」的播放链接"
                    )
                }
            }
        }
    }

    private fun startMediaItems(tracks: List<Track>, safeIndex: Int) {
        val target = tracks[safeIndex]
        val prevOptimistic = if (tracks.size > 1 && safeIndex > 0) tracks[safeIndex - 1] else null
        val nextOptimistic = if (tracks.size > 1 && safeIndex < tracks.lastIndex) tracks[safeIndex + 1] else null
        CairnLogger.breadcrumb("PLAYBACK", "Start queue size=${tracks.size} index=$safeIndex source=${target.sourceType}")
        _state.update { prev ->
            val keepLyrics = prev.currentTrack?.id == target.id
            prev.copy(
                currentTrack = target,
                previousTrack = prevOptimistic,
                nextTrack = nextOptimistic,
                queue = tracks,
                currentIndex = safeIndex,
                resolvingTrack = null,
                isBuffering = target.isOnline,
                playWhenReady = true,
                lyrics = if (keepLyrics) prev.lyrics else ParsedLyrics()
            )
        }
        withController { controller ->
            val quality = onlineSourceEngine.getPreferredQuality()
            val items = tracks.map { CairnMediaItemMapper.toMediaItem(it, if (it.isOnline) quality else null) }
            resetMonotonicPosition(target.id, safeIndex, 0L)
            controller.setMediaItems(items, safeIndex, 0L)
            controller.playWhenReady = true
            controller.prepare()
            controller.play()
            syncStateFromPlayer(controller)
            if (controller.shuffleModeEnabled) {
                refreshPersonalizedShuffleOrder(tracks, safeIndex)
            }
            if (target.isOnline &&
                (controller.playbackState == Player.STATE_IDLE || controller.playbackState == Player.STATE_BUFFERING)
            ) {
                _state.update { it.copy(isBuffering = true, playWhenReady = true) }
            }
            loadLyricsIfNeeded(target)
        }
    }

    fun playNext(track: Track) {
        scope.launch {
            if (track.isOnline) repository.cacheTrack(track)
        }
        withController { controller ->
            val quality = onlineSourceEngine.getPreferredQuality()
            val item = CairnMediaItemMapper.toMediaItem(track, if (track.isOnline) quality else null)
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
        withController { controller ->
            if (controller.isPlaying || (controller.playWhenReady && controller.playbackState == Player.STATE_BUFFERING)) {
                controller.pause()
            } else {
                if (controller.playbackState == Player.STATE_IDLE && controller.mediaItemCount > 0) {
                    controller.prepare()
                }
                controller.play()
            }
        }
    }

    fun skipToNext() {
        withController { controller ->
            val currentItem = controller.currentMediaItem
            if (currentItem != null) {
                val pos = controller.currentPosition.coerceAtLeast(0L)
                val dur = controller.duration.takeIf { it > 0L } ?: 0L
                val isEarlySkip = if (dur > 0L) {
                    pos < (dur * 0.30).toLong()
                } else {
                    pos < 20_000L
                }
                if (isEarlySkip && pos >= 1_000L) {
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
            resetMonotonicPosition(controller.currentMediaItem?.mediaId, controller.currentMediaItemIndex, clamped)
            controller.seekTo(clamped)
            _state.update { it.copy(positionMs = clamped) }
        }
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
        val mode = when {
            shuffleEnabled -> PlayMode.SHUFFLE
            repeatMode == Player.REPEAT_MODE_ONE -> PlayMode.SINGLE_REPEAT
            else -> PlayMode.LIST_REPEAT
        }
        playerPreferences.setPlayMode(mode)
    }

    private fun initialUiStateFromPreferences(mode: PlayMode): PlaybackUiState = when (mode) {
        PlayMode.LIST_REPEAT -> PlaybackUiState(repeatMode = Player.REPEAT_MODE_ALL, shuffleEnabled = false)
        PlayMode.SINGLE_REPEAT -> PlaybackUiState(repeatMode = Player.REPEAT_MODE_ONE, shuffleEnabled = false)
        PlayMode.SHUFFLE -> PlaybackUiState(repeatMode = Player.REPEAT_MODE_ALL, shuffleEnabled = true)
    }

    internal fun attachServicePlayer(player: Player) {
        servicePlayer = player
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
        val clamped = positionMs.coerceAtLeast(0L)
        smoothAnchorTrackId = trackId
        smoothAnchorIndex = mediaItemIndex
        smoothAnchorMediaMs = clamped
        smoothAnchorRealtimeMs = SystemClock.elapsedRealtime()
        smoothLastRawPosMs = clamped
        smoothLastEmittedMs = clamped
        smoothClockInitialized = true
    }

    /**
     * Phase-locks a smooth [SystemClock.elapsedRealtime] visual clock onto the live [Player]
     * audio position so 60/120fps verbatim lyric sweeps neither lag behind audio nor stutter
     * from discrete AudioTrack HAL timestamp quantization steps.
     */
    private fun resolveSmoothPosition(player: Player): Long {
        val rawPos = player.currentPosition.coerceAtLeast(0L)
        val trackId = player.currentMediaItem?.mediaId
        val itemIndex = player.currentMediaItemIndex
        val nowMs = SystemClock.elapsedRealtime()

        if (!smoothClockInitialized ||
            trackId != smoothAnchorTrackId ||
            itemIndex != smoothAnchorIndex ||
            !player.isPlaying ||
            player.playbackState == Player.STATE_BUFFERING
        ) {
            resetMonotonicPosition(trackId, itemIndex, rawPos)
            return rawPos
        }

        val speed = player.playbackParameters.speed.coerceIn(0.25f, 4f)
        val elapsedMs = (nowMs - smoothAnchorRealtimeMs).coerceAtLeast(0L)
        val predicted = smoothAnchorMediaMs + (elapsedMs * speed).toLong()
        val errorMs = rawPos - predicted

        // Only hard-reset immediately on forward catch-ups > 280ms or true large backward jumps
        // (e.g. seek or repeat loop > 650ms). Minor negative drift never flashes lyrics backward.
        if (errorMs > 280L || errorMs < -650L) {
            resetMonotonicPosition(trackId, itemIndex, rawPos)
            return rawPos
        }

        if (rawPos != smoothLastRawPosMs) {
            smoothLastRawPosMs = rawPos
            val gain = if (errorMs >= -220L) 0.28f else 0.14f
            smoothAnchorMediaMs = predicted + (errorMs * gain).toLong()
            smoothAnchorRealtimeMs = nowMs
        }

        val rawPredicted = smoothAnchorMediaMs + ((nowMs - smoothAnchorRealtimeMs).coerceAtLeast(0L) * speed).toLong()
        val clampedLead = if (rawPos in 1L..Long.MAX_VALUE) minOf(rawPredicted, rawPos + 220L) else rawPredicted
        val visualPos = clampedLead.coerceAtLeast(smoothLastEmittedMs)
        smoothLastEmittedMs = visualPos
        return visualPos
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

    fun updateProbedAudioFormat(trackId: String, info: AudioTechnicalInfo) {
        _state.update { prev ->
            if (prev.currentTrack?.id != trackId) return@update prev
            val probed = PlaybackAudioFormat(
                mimeType = info.mimeType,
                sampleRateHz = info.sampleRateHz,
                bitrateKbps = info.bitrateKbps,
                bitDepth = info.bitDepth
            )
            prev.copy(audioFormat = mergeAudioFormats(prev.audioFormat, probed))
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

    private fun mergeAudioFormats(
        existing: PlaybackAudioFormat?,
        incoming: PlaybackAudioFormat?
    ): PlaybackAudioFormat? {
        if (incoming == null) return existing
        if (existing == null) return incoming
        return PlaybackAudioFormat(
            mimeType = incoming.mimeType ?: existing.mimeType,
            sampleRateHz = incoming.sampleRateHz.takeIf { it > 0 } ?: existing.sampleRateHz,
            bitrateKbps = incoming.bitrateKbps.takeIf { it > 0 } ?: existing.bitrateKbps,
            bitDepth = incoming.bitDepth.takeIf { it > 0 } ?: existing.bitDepth
        )
    }

    fun clearError() {
        _state.update { it.copy(lastError = null) }
    }

    fun findTrackInQueue(trackId: String): Track? {
        return _state.value.queue.firstOrNull { it.id == trackId }
            ?: _state.value.currentTrack?.takeIf { it.id == trackId }
    }

    internal fun updateCurrentLyrics(trackId: String, parsedLyrics: ParsedLyrics) {
        if (_state.value.currentTrack?.id == trackId) {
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
        val isBuffering = player.playbackState == Player.STATE_BUFFERING && playWhenReady

        val syncedPos = resolveSmoothPosition(activeMainThreadPlayer() ?: player)
        val liveFormat = extractAudioFormat(player.currentTracks)
        _state.update { prev ->
            if (player.mediaItemCount == 0 && prev.isBuffering && prev.currentTrack != null) {
                return@update prev
            }
            val keepLyrics = prev.currentTrack?.id == currentTrack?.id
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
                audioFormat = if (keepLyrics) mergeAudioFormats(prev.audioFormat, liveFormat) else liveFormat
            )
        }
    }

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
        val current = _state.value.currentTrack ?: return
        if (_state.value.lyrics.isEmpty) {
            loadLyricsIfNeeded(current)
        }
    }

    fun reloadLyrics() {
        val current = _state.value.currentTrack ?: return
        lyricLoadJob?.cancel()
        loadingLyricsTrackId = current.id
        lyricLoadJob = scope.launch {
            try {
                val loaded = lyricsLoader.load(current)
                if (_state.value.currentTrack?.id == current.id) {
                    _state.update { it.copy(lyrics = loaded) }
                }
            } finally {
                if (loadingLyricsTrackId == current.id) {
                    loadingLyricsTrackId = null
                }
            }
        }
    }

    private fun loadLyricsIfNeeded(track: Track?) {
        if (track == null) {
            lyricLoadJob?.cancel()
            loadingLyricsTrackId = null
            _state.update { it.copy(lyrics = ParsedLyrics()) }
            return
        }
        if (track.id == _state.value.currentTrack?.id && !_state.value.lyrics.isEmpty) {
            return
        }
        if (track.id == loadingLyricsTrackId && lyricLoadJob?.isActive == true) {
            return
        }
        lyricLoadJob?.cancel()
        loadingLyricsTrackId = track.id
        lyricLoadJob = scope.launch {
            try {
                val loaded = lyricsLoader.load(track)
                if (_state.value.currentTrack?.id == track.id) {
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

    fun setSleepTimer(minutes: Int) {
        sleepTimerJob?.cancel()
        sleepTimerSelectedMinutes = minutes.coerceAtLeast(0)
        _sleepTimerMinutesRemaining.value = sleepTimerSelectedMinutes
        if (sleepTimerSelectedMinutes <= 0) return

        sleepTimerJob = scope.launch {
            while (_sleepTimerMinutesRemaining.value > 0) {
                delay(60_000L)
                _sleepTimerMinutesRemaining.value = (_sleepTimerMinutesRemaining.value - 1).coerceAtLeast(0)
            }
            sleepTimerSelectedMinutes = 0
            if (state.value.isPlaying) {
                togglePlayPause()
            }
        }
    }

    companion object {
        private const val TAG = "CairnPlaybackCtrl"
    }
}
