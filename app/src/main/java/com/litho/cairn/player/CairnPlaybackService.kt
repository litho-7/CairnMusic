package com.litho.cairn.player

import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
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

/**
 * Foreground Media3 playback service optimized for low background memory.
 * Resolves `cairn-plugin://` virtual URIs lazily via [ResolvingDataSource] so online
 * tracks in unified playlists always stream with fresh URLs and custom HTTP headers.
 */
class CairnPlaybackService : MediaSessionService() {

    private var mediaSession: MediaSession? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var lyricTickerJob: Job? = null
    private var currentTrackId: String? = null
    private var currentLyrics: ParsedLyrics = ParsedLyrics()
    private var cachedTickerSourceLyrics: ParsedLyrics? = null
    private var cachedTickerDisplayLyrics: ParsedLyrics = ParsedLyrics()
    private var lastPublishedLine: String? = null
    private val lastRetryTimestamps = HashMap<String, Long>()

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        CairnLogger.i(TAG, "CairnPlaybackService created")
        val locator = CairnServiceLocator.get(this)

        val httpDataSourceFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(15_000)
            .setUserAgent("Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 CairnMusic/1.0")
        val localDataSourceFactory = DefaultDataSource.Factory(this, httpDataSourceFactory)
        val resolvingFactory = ResolvingDataSource.Factory(
            httpDataSourceFactory,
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
                            val quality = keyQuality ?: locator.flavorCapabilities.onlineSourceEngine.getPreferredQuality()
                            withTimeoutOrNull(30_000L) {
                                locator.flavorCapabilities.onlineSourceEngine.resolveStream(track, quality)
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

                    return dataSpec.buildUpon()
                        .setUri(resolved.url.toUri())
                        .setHttpRequestHeaders(resolved.headers)
                        .build()
                }
            }
        )

        val onlineDataSourceFactory = locator.flavorCapabilities.audioDiskCache
            ?.wrapOnlineDataSourceFactory(resolvingFactory) {
                locator.flavorCapabilities.onlineSourceEngine.getPreferredQuality()
            }
            ?: resolvingFactory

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
                return DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(
                        arrayOf(TeeAudioProcessor(WaveformAudioSink(locator.waveformBus)))
                    )
                    .build()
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

        val player = ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(DefaultMediaSourceFactory(mediaDataSourceFactory))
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
                val previousId = currentTrackId
                val newId = mediaItem?.mediaId
                if (previousId != null &&
                    (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
                        reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT)
                ) {
                    serviceScope.launch {
                        locator.repository.recordTrackComplete(previousId)
                    }
                }
                if (newId != null && newId != previousId) {
                    serviceScope.launch {
                        locator.repository.recordTrackPlayed(newId)
                    }
                }
                loadLyricsForCurrentItem(player)
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) {
                    startStatusBarLyricTicker(player)
                } else {
                    stopStatusBarLyricTicker(clearNotification = true)
                    locator.waveformBus.clear()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                CairnLogger.e(
                    TAG,
                    "ExoPlayer error code=${error.errorCode} track=${player.currentMediaItem?.mediaId}",
                    error
                )
                val mediaItem = player.currentMediaItem ?: return
                val track = CairnMediaItemMapper.fromMediaItem(mediaItem)
                if (!track.isOnline) return
                if (!isRetryableStreamExpiration(error)) return

                val now = System.currentTimeMillis()
                val lastRetry = lastRetryTimestamps[track.id] ?: 0L
                if (now - lastRetry < RETRY_COOLDOWN_MS) return
                lastRetryTimestamps[track.id] = now

                val resumePos = player.currentPosition.coerceAtLeast(0L)
                val shouldPlay = player.playWhenReady
                val keyQuality = mediaItem.localConfiguration?.customCacheKey
                    ?.substringAfterLast('@', "")
                    ?.takeIf { it.isNotBlank() }
                    ?: locator.flavorCapabilities.onlineSourceEngine.getPreferredQuality()
                CairnLogger.i(TAG, "Retrying expired online stream for ${track.id} ($keyQuality) at ${resumePos}ms")
                locator.flavorCapabilities.onlineSourceEngine.invalidateStreamCache(track.id, keyQuality)
                locator.flavorCapabilities.audioDiskCache?.remove(track.id, keyQuality)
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
        stopStatusBarLyricTicker(clearNotification = true)
        serviceScope.cancel()
        mediaSession?.run {
            CairnServiceLocator.get(this@CairnPlaybackService).playbackController.detachServicePlayer(player)
            player.release()
            release()
        }
        mediaSession = null
        super.onDestroy()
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
    private fun isRetryableStreamExpiration(error: PlaybackException): Boolean {
        var cursor: Throwable? = error
        while (cursor != null) {
            if (cursor is PluginExecutionException) return false
            if (cursor is HttpDataSource.InvalidResponseCodeException) {
                return cursor.responseCode in EXPIRED_HTTP_CODES
            }
            cursor = cursor.cause
        }
        return error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ||
            error.errorCode == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND ||
            error.errorCode == PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE ||
            error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED
    }

    companion object {
        private const val TAG = "CairnPlaybackService"
        private const val RETRY_COOLDOWN_MS = 15_000L
        private const val AUDIO_MIN_BUFFER_MS = 15_000
        private const val AUDIO_MAX_BUFFER_MS = 25_000
        private const val AUDIO_BUFFER_FOR_PLAYBACK_MS = 1_500
        private const val AUDIO_BUFFER_FOR_REBUFFER_MS = 3_000
        private const val AUDIO_TARGET_BUFFER_BYTES = 4 * 1024 * 1024
        private val EXPIRED_HTTP_CODES = setOf(401, 403, 404, 410)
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
