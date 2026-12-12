package com.litho.cairn.player

import android.app.PendingIntent
import android.content.Intent
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.litho.cairn.MainActivity
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.data.model.Track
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
    private var lastPublishedLine: String? = null
    private val lastRetryTimestamps = HashMap<String, Long>()

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        val locator = CairnServiceLocator.get(this)

        val baseDataSourceFactory = DefaultDataSource.Factory(this)
        val resolvingFactory = ResolvingDataSource.Factory(
            baseDataSourceFactory,
            object : ResolvingDataSource.Resolver {
                override fun resolveDataSpec(dataSpec: DataSpec): DataSpec {
                    val uri = dataSpec.uri
                    if (uri.scheme != Track.PLUGIN_URI_SCHEME) {
                        return dataSpec
                    }
                    val parsed = Track.parsePluginUri(uri.toString())
                        ?: throw IOException("无效的在线曲目 URI: $uri")
                    val (pluginId, sourceTrackId) = parsed
                    val trackId = Track.pluginTrackId(pluginId, sourceTrackId)

                    val resolved = runBlocking {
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
                        val quality = locator.flavorCapabilities.onlineSourceEngine.getPreferredQuality()
                        withTimeoutOrNull(15_000L) {
                            locator.flavorCapabilities.onlineSourceEngine.resolveStream(track, quality)
                        }
                    } ?: throw IOException("音源「$pluginId」未返回可播放链接")

                    return dataSpec.buildUpon()
                        .setUri(resolved.url.toUri())
                        .setHttpRequestHeaders(resolved.headers)
                        .build()
                }
            }
        )

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        val player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(resolvingFactory))
            .setAudioAttributes(audioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()

        player.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: androidx.media3.common.MediaItem?, reason: Int) {
                loadLyricsForCurrentItem(player)
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) {
                    startStatusBarLyricTicker(player)
                } else {
                    stopStatusBarLyricTicker(clearNotification = true)
                }
            }

            override fun onPlayerError(error: PlaybackException) {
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
                locator.flavorCapabilities.onlineSourceEngine.invalidateStreamCache(track.id)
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

        mediaSession = MediaSession.Builder(this, player)
            .setSessionActivity(sessionIntent)
            .build()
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
        stopStatusBarLyricTicker(clearNotification = true)
        serviceScope.cancel()
        mediaSession?.run {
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
            lastPublishedLine = null
            CairnServiceLocator.get(this).statusBarLyricController.clear()
            return
        }
        val track = CairnMediaItemMapper.fromMediaItem(mediaItem)
        if (track.id == currentTrackId) return
        currentTrackId = track.id
        currentLyrics = ParsedLyrics()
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
                    val active = currentLyrics.getActiveLine(player.currentPosition)?.text
                    if (!active.isNullOrBlank() && active != lastPublishedLine) {
                        lastPublishedLine = active
                        locator.statusBarLyricController.showLine(active)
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
            error.errorCode == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND
    }

    companion object {
        private const val RETRY_COOLDOWN_MS = 15_000L
        private val EXPIRED_HTTP_CODES = setOf(401, 403, 404, 410)
    }
}
