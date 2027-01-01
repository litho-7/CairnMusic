package com.litho.cairn.core

import android.content.Context
import com.litho.cairn.artwork.ArtworkLoader
import com.litho.cairn.data.db.CairnDatabaseHelper
import com.litho.cairn.data.local.LocalMediaScanner
import com.litho.cairn.data.local.ScanPreferences
import com.litho.cairn.data.local.TrashManager
import com.litho.cairn.data.repository.MusicRepository
import com.litho.cairn.flavor.FlavorCapabilities
import com.litho.cairn.flavor.FlavorCapabilitiesProvider
import com.litho.cairn.lyrics.LocalLyricStorage
import com.litho.cairn.lyrics.LyricsLoader
import com.litho.cairn.lyrics.StatusBarLyricController
import com.litho.cairn.player.AudioEffectsPreferences
import com.litho.cairn.player.AudioWaveformBus
import com.litho.cairn.player.CairnAudioDspEngine
import com.litho.cairn.player.PlaybackController
import com.litho.cairn.player.PlayerPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Zero-reflection, strictly lazy dependency container.
 * Keeps `Application.onCreate()` virtually empty for minimal cold-start latency.
 */
class CairnServiceLocator private constructor(private val appContext: Context) {

    val database: CairnDatabaseHelper by lazy { CairnDatabaseHelper(appContext) }

    val scanPreferences: ScanPreferences by lazy { ScanPreferences(appContext) }

    val trashManager: TrashManager by lazy { TrashManager(appContext) }

    val localScanner: LocalMediaScanner by lazy { LocalMediaScanner(appContext) }

    val repository: MusicRepository by lazy { MusicRepository(database, localScanner, scanPreferences, trashManager) }

    val flavorCapabilities: FlavorCapabilities by lazy {
        FlavorCapabilitiesProvider.create(appContext, database)
    }

    val artworkLoader: ArtworkLoader by lazy {
        ArtworkLoader(appContext, flavorCapabilities.remoteArtworkFetcher)
    }

    val localLyricStorage: LocalLyricStorage by lazy {
        LocalLyricStorage(appContext)
    }

    val lyricsLoader: LyricsLoader by lazy {
        LyricsLoader(flavorCapabilities.onlineSourceEngine, appContext, localLyricStorage)
    }

    val statusBarLyricController: StatusBarLyricController by lazy {
        StatusBarLyricController(appContext)
    }

    val playerPreferences: PlayerPreferences by lazy {
        PlayerPreferences(appContext)
    }

    private val backgroundIoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val audioEffectsPreferences: AudioEffectsPreferences by lazy {
        AudioEffectsPreferences(appContext)
    }

    val audioDspEngine: CairnAudioDspEngine by lazy {
        CairnAudioDspEngine(audioEffectsPreferences.config.value) { measured ->
            backgroundIoScope.launch {
                repository.saveCachedTrackLoudness(
                    trackId = measured.trackId,
                    integratedLufs = measured.integratedLufs,
                    observedPeak = measured.observedPeak
                )
            }
        }
    }

    val waveformBus: AudioWaveformBus by lazy {
        AudioWaveformBus()
    }

    val playbackController: PlaybackController by lazy {
        PlaybackController(
            appContext,
            repository,
            lyricsLoader,
            flavorCapabilities.onlineSourceEngine,
            flavorCapabilities.audioDiskCache,
            playerPreferences
        )
    }

    fun onUiBackgrounded() {
        artworkLoader.clearMemoryCache()
        flavorCapabilities.onlineSourceEngine.releaseIdleRuntime()
    }

    companion object {
        @Volatile
        private var instance: CairnServiceLocator? = null

        fun peekIfInitialized(): CairnServiceLocator? = instance

        fun get(context: Context): CairnServiceLocator {
            return instance ?: synchronized(this) {
                instance ?: CairnServiceLocator(context.applicationContext).also { instance = it }
            }
        }
    }
}
