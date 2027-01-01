package com.litho.cairn.player

import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.litho.cairn.MainActivity
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.data.local.AudioTechnicalInfo
import com.litho.cairn.data.local.CairnTrackMetadataTag
import com.litho.cairn.data.model.MusicPlatform
import com.litho.cairn.data.model.Track
import com.litho.cairn.diagnostics.CairnLogger
import com.litho.cairn.flavor.PluginExecutionException
import com.litho.cairn.lyrics.ParsedLyrics
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Foreground Media3 playback service optimized for low background memory.
 * Resolves `cairn-plugin://` virtual URIs lazily via [ResolvingDataSource] so online
 * tracks in unified playlists always stream with fresh URLs and custom HTTP headers.
 */
class CairnPlaybackService : MediaSessionService() {

    private var mediaSession: MediaSession? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var lyricTickerJob: Job? = null
    private var replayGainJob: Job? = null
    private var bufferingWatchdogJob: Job? = null
    private var playbackHealthJob: Job? = null
    private var currentTrackId: String? = null
    private var playingSinceElapsedMs: Long = 0L
    private var playingTrackId: String? = null
    private var recordedCompletionForCurrentPlay: Boolean = false
    private var currentLyrics: ParsedLyrics = ParsedLyrics()
    private var cachedTickerSourceLyrics: ParsedLyrics? = null
    private var cachedTickerDisplayLyrics: ParsedLyrics = ParsedLyrics()
    private var lastPublishedLine: String? = null
    private val recoveryTracker = OnlineRecoveryTracker()
    private val invalidationThrottler = StreamInvalidationThrottler()
    private val resolvedBaseUrls = ConcurrentHashMap<String, String>()

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        CairnLogger.i(TAG, "CairnPlaybackService created")
        val locator = CairnServiceLocator.get(this)

        val fallbackHttpDataSourceFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(8_000)
            .setReadTimeoutMs(10_000)
            .setUserAgent("Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 CairnMusic/1.0")
        val onlineHttpUpstreamFactory = locator.flavorCapabilities.onlineHttpDataSourceFactory
            ?: fallbackHttpDataSourceFactory
        val localDataSourceFactory = DefaultDataSource.Factory(this, fallbackHttpDataSourceFactory)
        val resolvingFactory = ResolvingDataSource.Factory(
            onlineHttpUpstreamFactory,
            object : ResolvingDataSource.Resolver {
                override fun resolveDataSpec(dataSpec: DataSpec): DataSpec {
                    val uri = dataSpec.uri
                    val parsed = if (uri.scheme == Track.PLUGIN_URI_SCHEME) {
                        Track.parsePluginUri(uri.toString())
                            ?: throw IOException("无效的在线曲目 URI: $uri")
                    } else {
                        val keyTrackId = dataSpec.key?.substringBeforeLast('@')
                        keyTrackId?.let(Track::parsePluginTrackId) ?: return dataSpec
                    }
                    val (pluginId, sourceTrackId) = parsed
                    val trackId = Track.pluginTrackId(pluginId, sourceTrackId)

                    val keyQuality = dataSpec.key?.substringAfterLast('@', "")?.takeIf { it.isNotBlank() }
                    val effectiveQuality = keyQuality ?: locator.flavorCapabilities.onlineSourceEngine.getPreferredQuality()
                    val resolved = try {
                        runBlocking {
                            val track = locator.repository.getTrackById(trackId)
                                ?: locator.playbackController.findTrackInQueue(trackId)
                                ?: Track(
                                    id = trackId,
                                    sourceType = com.litho.cairn.data.model.TrackSourceType.PLUGIN,
                                    pluginId = pluginId,
                                    sourceTrackId = sourceTrackId,
                                    title = "",
                                    artist = "",
                                    album = ""
                                )
                            withTimeoutOrNull(30_000L) {
                                locator.flavorCapabilities.onlineSourceEngine.resolveStream(track, effectiveQuality)
                            }
                        }
                    } catch (io: IOException) {
                        CairnLogger.w(TAG, "ResolvingDataSource IO error for $trackId", io)
                        throw io
                    } catch (t: Throwable) {
                        CairnLogger.e(TAG, "ResolvingDataSource failed for $trackId", t)
                        throw IOException(t.message?.takeIf { it.isNotBlank() } ?: "解析播放链接失败", t)
                    } ?: throw IOException(
                        "未获取到「${MusicPlatform.displayName(MusicPlatform.normalizeCode(pluginId))}」的可播放链接"
                    )

                    val streamKey = "$trackId@$effectiveQuality"
                    val baseSig = OnlinePlaybackRecoveryPolicy.baseUrlSignature(resolved.url)
                    if (baseSig.isNotEmpty()) {
                        val previousSig = resolvedBaseUrls.put(streamKey, baseSig)
                        if (dataSpec.position > 0L && previousSig != null && previousSig != baseSig) {
                            CairnLogger.w(
                                TAG,
                                "Upstream stream file changed mid-playback for $streamKey; resetting partial cache"
                            )
                            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
                        }
                    }

                    return dataSpec.buildUpon()
                        .setUri(resolved.url.toUri())
                        .setHttpRequestHeaders(resolved.headers)
                        .build()
                }
            }
        )

        val invalidatingUpstreamFactory = InvalidatingOnlineDataSource.Factory(
            delegateFactory = resolvingFactory,
            qualityProvider = { locator.flavorCapabilities.onlineSourceEngine.getPreferredQuality() },
            onUpstreamIoFailure = { trackId, quality, error ->
                val throttleKey = "$trackId@$quality"
                if (invalidationThrottler.shouldInvalidate(throttleKey, System.currentTimeMillis())) {
                    CairnLogger.w(
                        TAG,
                        "Invalidating cached stream URL after upstream IO failure for $throttleKey: ${error.message}"
                    )
                    locator.flavorCapabilities.onlineSourceEngine.invalidateStreamCache(trackId, quality)
                }
            }
        )

        val onlineDataSourceFactory = locator.flavorCapabilities.audioDiskCache
            ?.wrapOnlineDataSourceFactory(invalidatingUpstreamFactory) {
                locator.flavorCapabilities.onlineSourceEngine.getPreferredQuality()
            }
            ?: invalidatingUpstreamFactory

        val mediaDataSourceFactory = SchemeRoutingDataSource.Factory(
            localFactory = localDataSourceFactory,
            onlineFactory = onlineDataSourceFactory,
            onOnlineHeaderSniffed = { trackId, info ->
                serviceScope.launch {
                    locator.playbackController.updateProbedAudioFormat(trackId, info)
                }
            }
        )

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        val renderersFactory = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: android.content.Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink {
                val baseSink = DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(
                        arrayOf(TeeAudioProcessor(WaveformAudioSink(locator.waveformBus)))
                    )
                    .build()
                return CairnDspAudioSink(baseSink, locator.audioDspEngine)
            }
        }

        locator.audioDspEngine.updateConfig(locator.audioEffectsPreferences.config.value)
        serviceScope.launch {
            locator.audioEffectsPreferences.config.collect { cfg ->
                locator.audioDspEngine.updateConfig(cfg)
            }
        }

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                AUDIO_MIN_BUFFER_MS,
                AUDIO_MAX_BUFFER_MS,
                AUDIO_BUFFER_FOR_PLAYBACK_MS,
                AUDIO_BUFFER_FOR_REBUFFER_MS
            )
            .setTargetBufferBytes(AUDIO_TARGET_BUFFER_BYTES)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()

        val mediaSourceFactory = DefaultMediaSourceFactory(mediaDataSourceFactory)
            .setLoadErrorHandlingPolicy(CairnLoadErrorHandlingPolicy())

        val player = ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(mediaSourceFactory)
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()

        when (locator.playerPreferences.playMode.value) {
            PlayMode.LIST_REPEAT -> {
                player.repeatMode = Player.REPEAT_MODE_ALL
                player.shuffleModeEnabled = false
            }
            PlayMode.SINGLE_REPEAT -> {
                player.repeatMode = Player.REPEAT_MODE_ONE
                player.shuffleModeEnabled = false
            }
            PlayMode.SHUFFLE -> {
                player.repeatMode = Player.REPEAT_MODE_ALL
                player.shuffleModeEnabled = true
            }
        }

        player.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: androidx.media3.common.MediaItem?, reason: Int) {
                cancelBufferingWatchdog()
                cancelPlaybackHealthCheck()
                flushListeningDuration(locator, restartIfPlaying = false)
                val previousId = currentTrackId
                val newId = mediaItem?.mediaId
                if (newId != null && newId != previousId) {
                    recoveryTracker.reset(newId)
                }
                val isNaturalTrackAdvance = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
                    reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT
                if (previousId != null && isNaturalTrackAdvance && !recordedCompletionForCurrentPlay) {
                    serviceScope.launch {
                        locator.repository.recordTrackComplete(previousId)
                    }
                }
                recordedCompletionForCurrentPlay = false
                if (isNaturalTrackAdvance && locator.playbackController.isSleepTimerWaitingForTrackEnd()) {
                    player.pause()
                    player.pauseAtEndOfMediaItems = false
                    locator.playbackController.onSleepTimerTrackEndTriggered()
                }
                if (newId != null && newId != previousId) {
                    serviceScope.launch {
                        locator.repository.recordTrackPlayed(newId)
                    }
                }
                if (player.isPlaying && !newId.isNullOrBlank()) {
                    playingTrackId = newId
                    playingSinceElapsedMs = SystemClock.elapsedRealtime()
                }
                loadLyricsForCurrentItem(player)
                syncBufferingWatchdog(player)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    flushListeningDuration(locator, restartIfPlaying = false)
                    val endedId = currentTrackId ?: player.currentMediaItem?.mediaId
                    if (!endedId.isNullOrBlank() && !recordedCompletionForCurrentPlay) {
                        recordedCompletionForCurrentPlay = true
                        serviceScope.launch {
                            locator.repository.recordTrackComplete(endedId)
                        }
                    }
                    if (locator.playbackController.isSleepTimerWaitingForTrackEnd()) {
                        player.pauseAtEndOfMediaItems = false
                        locator.playbackController.onSleepTimerTrackEndTriggered()
                    }
                }
                syncBufferingWatchdog(player)
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) {
                    flushListeningDuration(locator, restartIfPlaying = false)
                    val endedId = currentTrackId ?: player.currentMediaItem?.mediaId
                    if (!endedId.isNullOrBlank() && !recordedCompletionForCurrentPlay) {
                        recordedCompletionForCurrentPlay = true
                        serviceScope.launch {
                            locator.repository.recordTrackComplete(endedId)
                        }
                    }
                    if (locator.playbackController.isSleepTimerWaitingForTrackEnd()) {
                        player.pauseAtEndOfMediaItems = false
                        locator.playbackController.onSleepTimerTrackEndTriggered()
                    }
                }
                syncBufferingWatchdog(player)
            }

            override fun onEvents(player: Player, events: Player.Events) {
                // A gapless transition can change the track without toggling isPlaying.
                if (!player.isPlaying) return
                if (!events.containsAny(Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_IS_PLAYING_CHANGED)) return
                val trackId = player.currentMediaItem?.mediaId ?: return
                val startedAt = System.currentTimeMillis()
                serviceScope.launch { locator.repository.recordFirstListen(trackId, startedAt) }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) {
                    playingTrackId = player.currentMediaItem?.mediaId ?: currentTrackId
                    playingSinceElapsedMs = SystemClock.elapsedRealtime()
                    cancelBufferingWatchdog()
                    schedulePlaybackHealthCheck(player)
                    startStatusBarLyricTicker(player)
                } else {
                    flushListeningDuration(locator, restartIfPlaying = false)
                    cancelPlaybackHealthCheck()
                    stopStatusBarLyricTicker(clearNotification = true)
                    locator.waveformBus.clear()
                    syncBufferingWatchdog(player)
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                cancelBufferingWatchdog()
                cancelPlaybackHealthCheck()
                CairnLogger.e(
                    TAG,
                    "ExoPlayer error code=${error.errorCode} track=${player.currentMediaItem?.mediaId} uri=${player.currentMediaItem?.localConfiguration?.uri}",
                    error
                )
                val mediaItem = player.currentMediaItem ?: return
                val track = CairnMediaItemMapper.fromMediaItem(mediaItem)
                if (!track.isOnline) return
                if (!OnlinePlaybackRecoveryPolicy.isRecoverableOnlineError(error)) return

                val attempt = recoveryTracker.tryConsumeAttempt(track.id, System.currentTimeMillis())
                if (attempt <= 0) return

                val resumePos = player.currentPosition.coerceAtLeast(0L)
                val shouldPlay = player.playWhenReady
                val keyQuality = resolveItemQuality(mediaItem, locator)
                val evictDisk = OnlinePlaybackRecoveryPolicy.shouldEvictDiskCache(error, attempt)
                CairnLogger.i(
                    TAG,
                    "Auto-recovering online stream for ${track.id} ($keyQuality) attempt=$attempt evictDisk=$evictDisk at ${resumePos}ms"
                )
                locator.playbackController.markSilentRecoveryAttempt(track.id)
                locator.flavorCapabilities.onlineSourceEngine.invalidateStreamCache(track.id, keyQuality)
                invalidationThrottler.clear("${track.id}@$keyQuality")
                if (evictDisk) {
                    resolvedBaseUrls.remove("${track.id}@$keyQuality")
                    locator.flavorCapabilities.audioDiskCache?.remove(track.id, keyQuality)
                }
                player.seekTo(player.currentMediaItemIndex, resumePos)
                player.prepare()
                if (shouldPlay) {
                    player.play()
                }
            }
        })

        val sessionIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val sessionCallback = object : MediaSession.Callback {
            override fun onAddMediaItems(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo,
                mediaItems: MutableList<MediaItem>
            ): ListenableFuture<MutableList<MediaItem>> {
                val updated = mediaItems.mapTo(ArrayList(mediaItems.size)) { item ->
                    if (item.localConfiguration != null) {
                        item
                    } else {
                        val fallbackUri = item.requestMetadata.mediaUri
                            ?: CairnMediaItemMapper.fromMediaItem(item).toPlaybackUri()
                                .takeIf { it.isNotBlank() }
                                ?.toUri()
                        if (fallbackUri != null) {
                            item.buildUpon().setUri(fallbackUri).build()
                        } else {
                            item
                        }
                    }
                }
                return Futures.immediateFuture(updated)
            }
        }

        mediaSession = MediaSession.Builder(this, player)
            .setCallback(sessionCallback)
            .setSessionActivity(sessionIntent)
            .build()
        locator.playbackController.attachServicePlayer(player)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        return mediaSession
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaSession?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        CairnLogger.i(TAG, "CairnPlaybackService destroyed")
        val locator = CairnServiceLocator.get(this@CairnPlaybackService)
        flushListeningDurationOnShutdown(locator)
        cancelBufferingWatchdog()
        cancelPlaybackHealthCheck()
        stopStatusBarLyricTicker(clearNotification = true)
        serviceScope.cancel()
        mediaSession?.run {
            locator.playbackController.detachServicePlayer(player)
            player.release()
            release()
        }
        mediaSession = null
        super.onDestroy()
    }

    private fun flushListeningDuration(locator: CairnServiceLocator, restartIfPlaying: Boolean) {
        val startedAt = playingSinceElapsedMs
        val trackId = playingTrackId ?: currentTrackId
        if (startedAt <= 0L) return
        val now = SystemClock.elapsedRealtime()
        val deltaMs = (now - startedAt).coerceAtLeast(0L)
        playingSinceElapsedMs = if (restartIfPlaying) now else 0L
        if (!restartIfPlaying) playingTrackId = null
        if (deltaMs >= 1_500L && !trackId.isNullOrBlank()) {
            serviceScope.launch {
                locator.repository.recordListeningDuration(trackId, deltaMs)
            }
        }
    }

    private fun flushListeningDurationOnShutdown(locator: CairnServiceLocator) {
        val startedAt = playingSinceElapsedMs
        val trackId = playingTrackId ?: currentTrackId
        playingSinceElapsedMs = 0L
        playingTrackId = null
        if (startedAt <= 0L || trackId.isNullOrBlank()) return
        val deltaMs = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0L)
        if (deltaMs >= 1_500L) {
            CoroutineScope(Dispatchers.IO).launch {
                locator.repository.recordListeningDuration(trackId, deltaMs)
            }
        }
    }

    private fun loadLyricsForCurrentItem(player: Player) {
        val mediaItem = player.currentMediaItem
        if (mediaItem == null) {
            currentTrackId = null
            currentLyrics = ParsedLyrics()
            cachedTickerSourceLyrics = null
            cachedTickerDisplayLyrics = ParsedLyrics()
            lastPublishedLine = null
            CairnServiceLocator.get(this).statusBarLyricController.clear()
            return
        }
        val track = CairnMediaItemMapper.fromMediaItem(mediaItem)
        if (track.id == currentTrackId) return
        currentTrackId = track.id
        currentLyrics = ParsedLyrics()
        cachedTickerSourceLyrics = null
        cachedTickerDisplayLyrics = ParsedLyrics()
        lastPublishedLine = null

        val locator = CairnServiceLocator.get(this)
        locator.audioDspEngine.onTrackChanged(track.id)
        val nextIdx = player.nextMediaItemIndex
        val nextLocalTrack = if (nextIdx != C.INDEX_UNSET && nextIdx in 0 until player.mediaItemCount) {
            CairnMediaItemMapper.fromMediaItem(player.getMediaItemAt(nextIdx)).takeIf { it.isLocal }
        } else {
            null
        }
        replayGainJob?.cancel()
        replayGainJob = serviceScope.launch(Dispatchers.IO) {
            val tagInfo = if (track.isLocal) {
                ReplayGainParser.parseForTrack(applicationContext, track)
            } else {
                null
            }
            val resolved = tagInfo ?: locator.repository.getCachedTrackLoudness(track.id)?.let { (lufs, peak) ->
                ReplayGainInfo.fromMeasuredLoudness(lufs, peak)
            }
            if (currentTrackId == track.id) {
                locator.audioDspEngine.setTrackReplayGain(track.id, resolved)
            }
            if (nextLocalTrack != null) {
                ReplayGainParser.parseForTrack(applicationContext, nextLocalTrack)
            }
        }
        serviceScope.launch {
            val loaded = locator.lyricsLoader.load(track)
            if (currentTrackId == track.id) {
                currentLyrics = loaded
                locator.playbackController.updateCurrentLyrics(track.id, loaded)
            }
        }
    }

    private fun startStatusBarLyricTicker(player: Player) {
        if (lyricTickerJob?.isActive == true) return
        val locator = CairnServiceLocator.get(this)
        lyricTickerJob = serviceScope.launch {
            while (isActive && player.isPlaying) {
                if (locator.statusBarLyricController.isEnabled) {
                    val controllerState = locator.playbackController.state.value
                    val effectiveLyrics = if (controllerState.currentTrack?.id == currentTrackId && !controllerState.lyrics.isEmpty) {
                        controllerState.lyrics
                    } else {
                        currentLyrics
                    }
                    if (effectiveLyrics !== cachedTickerSourceLyrics) {
                        cachedTickerSourceLyrics = effectiveLyrics
                        cachedTickerDisplayLyrics = effectiveLyrics.withInterludes()
                    }
                    val activeLine = cachedTickerDisplayLyrics.getActiveLine(player.currentPosition)
                    val active = activeLine?.takeUnless { it.isInterlude }?.text
                    if (!active.isNullOrBlank()) {
                        if (active != lastPublishedLine) {
                            lastPublishedLine = active
                            locator.statusBarLyricController.showLine(active)
                        }
                    } else if (lastPublishedLine != null) {
                        lastPublishedLine = null
                        locator.statusBarLyricController.clear()
                    }
                } else if (lastPublishedLine != null) {
                    lastPublishedLine = null
                    locator.statusBarLyricController.clear()
                }
                delay(450L)
            }
        }
    }

    private fun stopStatusBarLyricTicker(clearNotification: Boolean) {
        lyricTickerJob?.cancel()
        lyricTickerJob = null
        if (clearNotification) {
            lastPublishedLine = null
            CairnServiceLocator.get(this).statusBarLyricController.clear()
        }
    }

    @OptIn(UnstableApi::class)
    private fun resolveItemQuality(mediaItem: MediaItem, locator: CairnServiceLocator): String {
        return mediaItem.localConfiguration?.customCacheKey
            ?.substringAfterLast('@', "")
            ?.takeIf { it.isNotBlank() }
            ?: locator.flavorCapabilities.onlineSourceEngine.getPreferredQuality()
    }

    private fun syncBufferingWatchdog(player: Player) {
        val mediaItem = player.currentMediaItem
        val track = mediaItem?.let(CairnMediaItemMapper::fromMediaItem)
        val shouldWatch = track != null &&
            track.isOnline &&
            player.playWhenReady &&
            player.playbackState == Player.STATE_BUFFERING
        if (!shouldWatch) {
            cancelBufferingWatchdog()
            return
        }
        if (bufferingWatchdogJob?.isActive == true) return

        val watchedTrackId = track.id
        val startPosMs = player.currentPosition.coerceAtLeast(0L)
        val startBufferedMs = player.bufferedPosition.coerceAtLeast(0L)
        val locator = CairnServiceLocator.get(this)

        bufferingWatchdogJob = serviceScope.launch {
            delay(BUFFERING_STALL_TIMEOUT_MS)
            if (!isActive) return@launch
            val activeItem = player.currentMediaItem ?: return@launch
            if (activeItem.mediaId != watchedTrackId) return@launch
            if (!player.playWhenReady || player.playbackState != Player.STATE_BUFFERING) return@launch

            val currentPosMs = player.currentPosition.coerceAtLeast(0L)
            val currentBufferedMs = player.bufferedPosition.coerceAtLeast(0L)
            val positionAdvanced = currentPosMs > startPosMs + 500L
            val bufferProgressed = currentBufferedMs >= startBufferedMs + BUFFER_PROGRESS_THRESHOLD_MS
            if (positionAdvanced || bufferProgressed) {
                // Stream is still actively filling; keep watching while buffering continues.
                bufferingWatchdogJob = null
                syncBufferingWatchdog(player)
                return@launch
            }

            val attempt = recoveryTracker.tryConsumeAttempt(watchedTrackId, System.currentTimeMillis())
            val keyQuality = resolveItemQuality(activeItem, locator)
            if (attempt > 0) {
                val evictDisk = attempt >= 2 || currentBufferedMs <= currentPosMs + 1_500L
                CairnLogger.w(
                    TAG,
                    "Buffering stall detected for $watchedTrackId ($keyQuality) at ${currentPosMs}ms; recovering attempt=$attempt evictDisk=$evictDisk"
                )
                locator.flavorCapabilities.onlineSourceEngine.invalidateStreamCache(watchedTrackId, keyQuality)
                invalidationThrottler.clear("$watchedTrackId@$keyQuality")
                if (evictDisk) {
                    resolvedBaseUrls.remove("$watchedTrackId@$keyQuality")
                    locator.flavorCapabilities.audioDiskCache?.remove(watchedTrackId, keyQuality)
                }
                val idx = player.currentMediaItemIndex
                if (idx >= 0) {
                    player.seekTo(idx, currentPosMs)
                    player.prepare()
                    player.play()
                }
                bufferingWatchdogJob = null
                syncBufferingWatchdog(player)
            } else {
                CairnLogger.e(
                    TAG,
                    "Buffering stall recovery exhausted for $watchedTrackId ($keyQuality) at ${currentPosMs}ms"
                )
                player.pause()
                locator.playbackController.reportPlaybackWarning(
                    "网络缓冲超时，请点击播放重试或切换音源/音质"
                )
            }
        }
    }

    private fun cancelBufferingWatchdog() {
        bufferingWatchdogJob?.cancel()
        bufferingWatchdogJob = null
    }

    private fun schedulePlaybackHealthCheck(player: Player) {
        cancelPlaybackHealthCheck()
        val trackId = player.currentMediaItem?.mediaId ?: return
        val startPosMs = player.currentPosition.coerceAtLeast(0L)
        playbackHealthJob = serviceScope.launch {
            delay(HEALTHY_PLAYBACK_RESET_MS)
            if (!isActive) return@launch
            if (player.isPlaying &&
                player.currentMediaItem?.mediaId == trackId &&
                player.currentPosition >= startPosMs + 1_500L
            ) {
                recoveryTracker.markPlaybackHealthy(trackId)
            }
        }
    }

    private fun cancelPlaybackHealthCheck() {
        playbackHealthJob?.cancel()
        playbackHealthJob = null
    }

    companion object {
        private const val TAG = "CairnPlaybackService"
        private const val BUFFERING_STALL_TIMEOUT_MS = 12_000L
        private const val BUFFER_PROGRESS_THRESHOLD_MS = 2_000L
        private const val HEALTHY_PLAYBACK_RESET_MS = 4_000L
        private const val AUDIO_MIN_BUFFER_MS = 30_000
        private const val AUDIO_MAX_BUFFER_MS = 90_000
        private const val AUDIO_BUFFER_FOR_PLAYBACK_MS = 1_500
        private const val AUDIO_BUFFER_FOR_REBUFFER_MS = 2_500
        private const val AUDIO_TARGET_BUFFER_BYTES = 8 * 1024 * 1024
    }

    /**
     * Wraps the online resolving upstream so any mid-stream IO/HTTP failure invalidates
     * the cached signed stream URL immediately before ExoPlayer's next inline retry.
     */
    @OptIn(UnstableApi::class)
    private class InvalidatingOnlineDataSource(
        private val delegate: DataSource,
        private val qualityProvider: () -> String,
        private val onUpstreamIoFailure: (trackId: String, quality: String, error: IOException) -> Unit
    ) : DataSource {

        private var activeTrackId: String? = null
        private var activeQuality: String? = null

        override fun addTransferListener(transferListener: TransferListener) {
            delegate.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            val (trackId, quality) = extractTrackAndQuality(dataSpec)
            activeTrackId = trackId
            activeQuality = quality
            return try {
                delegate.open(dataSpec)
            } catch (io: IOException) {
                notifyFailureIfNeeded(io)
                throw io
            }
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            return try {
                delegate.read(buffer, offset, length)
            } catch (io: IOException) {
                notifyFailureIfNeeded(io)
                throw io
            }
        }

        override fun getUri(): Uri? = delegate.uri

        override fun getResponseHeaders(): Map<String, List<String>> = delegate.responseHeaders

        override fun close() {
            try {
                delegate.close()
            } finally {
                activeTrackId = null
                activeQuality = null
            }
        }

        private fun notifyFailureIfNeeded(io: IOException) {
            if (io is PluginExecutionException) return
            if (io is InterruptedIOException && io !is java.net.SocketTimeoutException) return
            val trackId = activeTrackId ?: return
            val quality = activeQuality ?: return
            onUpstreamIoFailure(trackId, quality, io)
        }

        private fun extractTrackAndQuality(dataSpec: DataSpec): Pair<String?, String?> {
            val uri = dataSpec.uri
            val trackId = if (uri.scheme == Track.PLUGIN_URI_SCHEME) {
                Track.parsePluginUri(uri.toString())?.let { Track.pluginTrackId(it.first, it.second) }
            } else {
                dataSpec.key?.substringBeforeLast('@')?.takeIf { it.startsWith("plugin:") }
            }
            val quality = dataSpec.key?.substringAfterLast('@', "")?.takeIf { it.isNotBlank() }
                ?: qualityProvider()
            return trackId to quality
        }

        class Factory(
            private val delegateFactory: DataSource.Factory,
            private val qualityProvider: () -> String,
            private val onUpstreamIoFailure: (trackId: String, quality: String, error: IOException) -> Unit
        ) : DataSource.Factory {
            override fun createDataSource(): DataSource = InvalidatingOnlineDataSource(
                delegate = delegateFactory.createDataSource(),
                qualityProvider = qualityProvider,
                onUpstreamIoFailure = onUpstreamIoFailure
            )
        }
    }

    /**
     * Routes `cairn-plugin://` URIs through the online disk-cached data source while keeping
     * local MediaStore/file URIs directly on [DefaultDataSource] so local files are never duplicated.
     */
    @OptIn(UnstableApi::class)
    private class SchemeRoutingDataSource(
        private val localDataSource: DataSource,
        private val onlineDataSource: DataSource,
        private val onOnlineHeaderSniffed: ((trackId: String, info: AudioTechnicalInfo) -> Unit)? = null
    ) : DataSource {

        private var activeDataSource: DataSource? = null
        private val listeners = ArrayList<TransferListener>()
        private var sniffTrackId: String? = null
        private var sniffBuf: ByteArray? = null
        private var sniffFilled: Int = 0
        private var sniffDone: Boolean = false

        override fun addTransferListener(transferListener: TransferListener) {
            listeners.add(transferListener)
            localDataSource.addTransferListener(transferListener)
            onlineDataSource.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            val isOnline = dataSpec.uri.scheme == Track.PLUGIN_URI_SCHEME
            val target = if (isOnline) {
                onlineDataSource
            } else {
                localDataSource
            }
            activeDataSource = target
            if (isOnline && dataSpec.position == 0L) {
                val parsed = Track.parsePluginUri(dataSpec.uri.toString())
                sniffTrackId = parsed?.let { Track.pluginTrackId(it.first, it.second) }
                sniffBuf = if (sniffTrackId != null) ByteArray(SNIFF_BUFFER_BYTES) else null
                sniffFilled = 0
                sniffDone = sniffTrackId == null
            } else {
                sniffTrackId = null
                sniffBuf = null
                sniffFilled = 0
                sniffDone = true
            }
            return target.open(dataSpec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val read = activeDataSource?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT
            if (read > 0 && !sniffDone) {
                val buf = sniffBuf
                val trackId = sniffTrackId
                if (buf != null && trackId != null) {
                    val toCopy = minOf(read, buf.size - sniffFilled)
                    if (toCopy > 0) {
                        System.arraycopy(buffer, offset, buf, sniffFilled, toCopy)
                        sniffFilled += toCopy
                    }
                    if (sniffFilled >= 26) {
                        val info = CairnTrackMetadataTag.parseFlacStreamInfo(
                            if (sniffFilled == buf.size) buf else buf.copyOf(sniffFilled)
                        )
                        if (info != null) {
                            sniffDone = true
                            sniffBuf = null
                            onOnlineHeaderSniffed?.invoke(trackId, info)
                        } else if (sniffFilled >= buf.size ||
                            !(buf[0] == 'I'.code.toByte() && buf[1] == 'D'.code.toByte() && buf[2] == '3'.code.toByte())
                        ) {
                            // Not a FLAC header (and no leading ID3v2 wrapper); stop sniffing immediately.
                            sniffDone = true
                            sniffBuf = null
                        }
                    }
                }
            }
            return read
        }

        override fun getUri(): Uri? = activeDataSource?.uri

        override fun getResponseHeaders(): Map<String, List<String>> =
            activeDataSource?.responseHeaders ?: emptyMap()

        override fun close() {
            sniffTrackId = null
            sniffBuf = null
            sniffFilled = 0
            sniffDone = true
            try {
                activeDataSource?.close()
            } finally {
                activeDataSource = null
            }
        }

        class Factory(
            private val localFactory: DataSource.Factory,
            private val onlineFactory: DataSource.Factory,
            private val onOnlineHeaderSniffed: ((trackId: String, info: AudioTechnicalInfo) -> Unit)? = null
        ) : DataSource.Factory {
            override fun createDataSource(): DataSource =
                SchemeRoutingDataSource(
                    localFactory.createDataSource(),
                    onlineFactory.createDataSource(),
                    onOnlineHeaderSniffed
                )
        }

        companion object {
            private const val SNIFF_BUFFER_BYTES = 128
        }
    }
}
