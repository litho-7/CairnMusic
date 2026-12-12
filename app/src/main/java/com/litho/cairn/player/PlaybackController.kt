package com.litho.cairn.player

import android.content.ComponentName
import android.content.Context
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.litho.cairn.data.model.Track
import com.litho.cairn.data.repository.MusicRepository
import com.litho.cairn.flavor.PluginExecutionException
import com.litho.cairn.lyrics.LyricsLoader
import com.litho.cairn.lyrics.ParsedLyrics
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class PlaybackUiState(
    val currentTrack: Track? = null,
    val queue: List<Track> = emptyList(),
    val currentIndex: Int = -1,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val repeatMode: Int = Player.REPEAT_MODE_OFF,
    val shuffleEnabled: Boolean = false,
    val lyrics: ParsedLyrics = ParsedLyrics(),
    val lastError: String? = null
)

/**
 * Lazy Media3 controller facade shared by Activities & Fragments.
 * Connects to [CairnPlaybackService] only when needed so cold start stays ultra-fast.
 */
class PlaybackController(
    private val appContext: Context,
    private val repository: MusicRepository,
    private val lyricsLoader: LyricsLoader
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow(PlaybackUiState())
    val state: StateFlow<PlaybackUiState> = _state.asStateFlow()

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var mediaController: MediaController? = null
    private var pendingAction: ((MediaController) -> Unit)? = null
    private var progressJob: Job? = null
    private var lyricLoadJob: Job? = null

    private val playerListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            syncStateFromPlayer(player)
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) startProgressPolling() else stopProgressPolling()
            mediaController?.let(::syncStateFromPlayer)
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            mediaController?.let(::syncStateFromPlayer)
            val track = mediaItem?.let(CairnMediaItemMapper::fromMediaItem)
            loadLyricsIfNeeded(track)
        }

        override fun onPlayerError(error: PlaybackException) {
            _state.update {
                it.copy(
                    isPlaying = false,
                    lastError = extractReadablePlaybackError(error)
                )
            }
        }
    }

    fun ensureConnected() {
        if (mediaController != null || controllerFuture != null) return
        val token = SessionToken(appContext, ComponentName(appContext, CairnPlaybackService::class.java))
        val future = MediaController.Builder(appContext, token).buildAsync()
        controllerFuture = future
        future.addListener(
            {
                runCatching { future.get() }.onSuccess { controller ->
                    mediaController = controller
                    controller.addListener(playerListener)
                    syncStateFromPlayer(controller)
                    if (controller.isPlaying) startProgressPolling()
                    controller.currentMediaItem?.let {
                        loadLyricsIfNeeded(CairnMediaItemMapper.fromMediaItem(it))
                    }
                    pendingAction?.invoke(controller)
                    pendingAction = null
                }.onFailure {
                    controllerFuture = null
                }
            },
            ContextCompat.getMainExecutor(appContext)
        )
    }

    fun playTracks(tracks: List<Track>, startIndex: Int = 0) {
        if (tracks.isEmpty()) return
        val safeIndex = startIndex.coerceIn(0, tracks.lastIndex)

        // Persist online track metadata snapshots so ResolvingDataSource can always locate extraJson
        scope.launch {
            tracks.filter { it.isOnline }.forEach { repository.cacheTrack(it) }
        }

        withController { controller ->
            val items = tracks.map(CairnMediaItemMapper::toMediaItem)
            controller.setMediaItems(items, safeIndex, 0L)
            controller.prepare()
            controller.play()
            syncStateFromPlayer(controller)
            loadLyricsIfNeeded(tracks[safeIndex])
        }
    }

    fun playNext(track: Track) {
        scope.launch {
            if (track.isOnline) repository.cacheTrack(track)
        }
        withController { controller ->
            val item = CairnMediaItemMapper.toMediaItem(track)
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
                controller.seekToDefaultPosition(index)
                controller.prepare()
                controller.play()
            }
        }
    }

    fun togglePlayPause() {
        withController { controller ->
            if (controller.isPlaying) {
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
            if (controller.hasNextMediaItem()) {
                controller.seekToNextMediaItem()
                controller.play()
            }
        }
    }

    fun skipToPrevious() {
        withController { controller ->
            if (controller.currentPosition > 3_500L) {
                controller.seekTo(0L)
            } else if (controller.hasPreviousMediaItem()) {
                controller.seekToPreviousMediaItem()
                controller.play()
            } else {
                controller.seekTo(0L)
            }
        }
    }

    fun seekTo(positionMs: Long) {
        withController { controller ->
            val clamped = positionMs.coerceAtLeast(0L)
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
            syncStateFromPlayer(controller)
        }
    }

    fun toggleShuffle() {
        withController { controller ->
            controller.shuffleModeEnabled = !controller.shuffleModeEnabled
            syncStateFromPlayer(controller)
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
        if (_state.value.currentTrack?.id == trackId) {
            _state.update { it.copy(lyrics = parsedLyrics) }
        }
    }

    private fun withController(action: (MediaController) -> Unit) {
        val current = mediaController
        if (current != null) {
            action(current)
        } else {
            pendingAction = action
            ensureConnected()
        }
    }

    private fun syncStateFromPlayer(player: Player) {
        val queue = buildList(player.mediaItemCount) {
            for (i in 0 until player.mediaItemCount) {
                add(CairnMediaItemMapper.fromMediaItem(player.getMediaItemAt(i)))
            }
        }
        val currentItem = player.currentMediaItem
        val currentTrack = currentItem?.let(CairnMediaItemMapper::fromMediaItem)
        val rawDuration = player.duration.takeIf { it > 0L } ?: currentTrack?.durationMs ?: 0L

        _state.update { prev ->
            val keepLyrics = prev.currentTrack?.id == currentTrack?.id
            prev.copy(
                currentTrack = currentTrack,
                queue = queue,
                currentIndex = player.currentMediaItemIndex,
                isPlaying = player.isPlaying,
                positionMs = player.currentPosition.coerceAtLeast(0L),
                durationMs = rawDuration,
                repeatMode = player.repeatMode,
                shuffleEnabled = player.shuffleModeEnabled,
                lyrics = if (keepLyrics) prev.lyrics else ParsedLyrics()
            )
        }
    }

    private fun loadLyricsIfNeeded(track: Track?) {
        lyricLoadJob?.cancel()
        if (track == null) {
            _state.update { it.copy(lyrics = ParsedLyrics()) }
            return
        }
        lyricLoadJob = scope.launch {
            val loaded = lyricsLoader.load(track)
            if (_state.value.currentTrack?.id == track.id) {
                _state.update { it.copy(lyrics = loaded) }
            }
        }
    }

    private fun startProgressPolling() {
        if (progressJob?.isActive == true) return
        progressJob = scope.launch {
            while (isActive) {
                val controller = mediaController
                if (controller != null && controller.isPlaying) {
                    val pos = controller.currentPosition.coerceAtLeast(0L)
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
}
