package com.litho.cairn.ui.player

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.litho.cairn.R
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.data.local.AudioTechnicalInfo
import com.litho.cairn.data.local.CairnTrackMetadataTag
import com.litho.cairn.data.model.Track
import com.litho.cairn.databinding.ActivityPlayerBinding
import com.litho.cairn.flavor.OnlineSourceEngine
import com.litho.cairn.player.PlaybackAudioFormat
import com.litho.cairn.player.PlaybackUiState
import com.litho.cairn.theme.CairnTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

internal class PlayerAudioBadgeController(
    private val context: Context,
    private val binding: ActivityPlayerBinding,
    private val locator: CairnServiceLocator,
    private val scope: CoroutineScope,
    private val isActive: () -> Boolean
) {

    private var loadedTechInfoTrackId: String? = null
    private var loadedTechInfoQuality: String? = null
    private var probedOnlineBadgeKey: String? = null
    private var loadedTechInfo: AudioTechnicalInfo? = null
    private var techInfoJob: Job? = null
    private var lastRenderedAudioBadgeKey: String? = null
    private var lastRenderedBadgeSpec: Triple<String, String, Boolean>? = null

    fun loadTrackTechnicalInfo(track: Track?) {
        techInfoJob?.cancel()
        if (track == null) {
            loadedTechInfoTrackId = null
            loadedTechInfoQuality = null
            probedOnlineBadgeKey = null
            loadedTechInfo = null
            return
        }
        if (track.isLocal) {
            val path = track.filePath
            if (path.isNullOrBlank()) {
                loadedTechInfoTrackId = track.id
                loadedTechInfoQuality = null
                loadedTechInfo = null
                return
            }
            if (track.id == loadedTechInfoTrackId && loadedTechInfo != null) return
            loadedTechInfoTrackId = track.id
            loadedTechInfoQuality = null
            loadedTechInfo = null
            techInfoJob = scope.launch {
                val info = withContext(Dispatchers.IO) {
                    CairnTrackMetadataTag.readTechnicalInfo(File(path))
                }
                if (isActive() && loadedTechInfoTrackId == track.id) {
                    loadedTechInfo = info
                    updateCoverAudioBadge(locator.playbackController.state.value)
                }
            }
        } else if (track.isOnline && locator.flavorCapabilities.isOnlineEnabled) {
            val quality = locator.flavorCapabilities.onlineSourceEngine.getPreferredQuality()
            if (track.id == loadedTechInfoTrackId &&
                quality == loadedTechInfoQuality &&
                loadedTechInfo != null
            ) {
                return
            }
            loadedTechInfoTrackId = track.id
            loadedTechInfoQuality = quality
            loadedTechInfo = null
            val probeKey = "${track.id}@$quality"
            probedOnlineBadgeKey = probeKey
            techInfoJob = scope.launch {
                val info = withContext(Dispatchers.IO) {
                    locator.flavorCapabilities.onlineSourceEngine.probeStreamTechnicalInfo(track, quality)
                }
                if (isActive() &&
                    loadedTechInfoTrackId == track.id &&
                    loadedTechInfoQuality == quality
                ) {
                    if (info != null) {
                        loadedTechInfo = info
                        updateCoverAudioBadge(locator.playbackController.state.value)
                    } else if (probedOnlineBadgeKey == probeKey) {
                        // Allow a retry once playback resolves the stream URL if the initial probe ran too early.
                        probedOnlineBadgeKey = null
                    }
                }
            }
        } else {
            loadedTechInfoTrackId = track.id
            loadedTechInfoQuality = null
            loadedTechInfo = null
        }
    }

    fun updateCoverAudioBadge(state: PlaybackUiState) {
        val track = state.displayTrack
        if (track == null) {
            lastRenderedAudioBadgeKey = null
            binding.coverAudioBadge.visibility = View.GONE
            return
        }
        val preferredQuality = if (track.isOnline && locator.flavorCapabilities.isOnlineEnabled) {
            locator.flavorCapabilities.onlineSourceEngine.getPreferredQuality()
        } else {
            ""
        }
        val liveFormat = if (state.isResolving) null else state.audioFormat
        val techInfo = if (loadedTechInfoTrackId == track.id &&
            (!track.isOnline || loadedTechInfoQuality == preferredQuality)
        ) {
            loadedTechInfo
        } else {
            null
        }
        if (track.isOnline &&
            locator.flavorCapabilities.isOnlineEnabled &&
            (liveFormat?.bitDepth ?: 0) == 0 &&
            (techInfo?.bitDepth ?: 0) == 0
        ) {
            val probeKey = "${track.id}@$preferredQuality"
            if (probedOnlineBadgeKey != probeKey) {
                val liveMime = liveFormat?.mimeType?.lowercase(Locale.US).orEmpty()
                if (liveMime.contains("flac") || preferredQuality == OnlineSourceEngine.QUALITY_SUPER) {
                    loadTrackTechnicalInfo(track)
                }
            }
        }
        val badgeKey = "${track.id}|${techInfo?.mimeType}|${techInfo?.sampleRateHz}|${techInfo?.bitDepth}|${techInfo?.bitrateKbps}|" +
            "${liveFormat?.mimeType}|${liveFormat?.sampleRateHz}|${liveFormat?.bitDepth}|${liveFormat?.bitrateKbps}|$preferredQuality"
        if (badgeKey == lastRenderedAudioBadgeKey) return
        lastRenderedAudioBadgeKey = badgeKey

        val badge = resolveAudioBadgeText(track, techInfo, liveFormat, preferredQuality)
        lastRenderedBadgeSpec = badge
        if (badge == null) {
            binding.coverAudioBadge.visibility = View.GONE
            binding.heroTransitionAudioBadge.visibility = View.GONE
            return
        }
        bindAudioBadgeViews(
            container = binding.coverAudioBadge,
            tierView = binding.textCoverAudioTier,
            specView = binding.textCoverAudioSpec,
            badge = badge
        )
    }

    fun syncHeroAudioBadge(visible: Boolean) {
        val badge = lastRenderedBadgeSpec
        if (!visible || badge == null || binding.coverAudioBadge.visibility != View.VISIBLE) {
            binding.heroTransitionAudioBadge.visibility = View.GONE
            binding.heroTransitionAudioBadge.alpha = 1f
            return
        }
        bindAudioBadgeViews(
            container = binding.heroTransitionAudioBadge,
            tierView = binding.heroTextCoverAudioTier,
            specView = binding.heroTextCoverAudioSpec,
            badge = badge
        )
    }

    fun bindAudioBadgeViews(
        container: LinearLayout,
        tierView: TextView,
        specView: TextView,
        badge: Triple<String, String, Boolean>
    ) {
        val (tierText, specText, isHiRes) = badge
        val density = context.resources.displayMetrics.density
        val cornerPx = 4f * density

        container.background = GradientDrawable().apply {
            cornerRadius = cornerPx
            setColor(Color.argb(176, 18, 20, 24))
        }
        tierView.background = GradientDrawable().apply {
            cornerRadius = cornerPx
            setColor(if (isHiRes) Color.rgb(232, 182, 74) else CairnTheme.color(context, R.color.cairn_secondary))
        }
        tierView.setTextColor(
            if (isHiRes) Color.rgb(28, 20, 6) else CairnTheme.color(context, R.color.cairn_on_secondary)
        )
        tierView.text = tierText

        if (specText.isNotEmpty()) {
            specView.visibility = View.VISIBLE
            specView.setTextColor(Color.argb(242, 255, 255, 255))
            specView.text = specText
        } else {
            specView.visibility = View.GONE
        }
        container.visibility = View.VISIBLE
    }

    fun resolveAudioBadgeText(
        track: Track,
        techInfo: AudioTechnicalInfo?,
        liveFormat: PlaybackAudioFormat?,
        preferredQuality: String
    ): Triple<String, String, Boolean>? {
        val mime = liveFormat?.mimeType ?: techInfo?.mimeType ?: track.mimeType
        val sampleRateHz = liveFormat?.sampleRateHz?.takeIf { it > 0 } ?: techInfo?.sampleRateHz ?: 0
        val bitDepth = liveFormat?.bitDepth?.takeIf { it > 0 } ?: techInfo?.bitDepth ?: 0
        val bitrateKbps = liveFormat?.bitrateKbps?.takeIf { it > 0 }
            ?: techInfo?.bitrateKbps?.takeIf { it > 0 }
            ?: track.bitrateKbps

        val codec = resolveAudioCodecLabel(mime, track.filePath)
        val isLossless = codec in LOSSLESS_CODECS
        val isHiRes = isLossless && (sampleRateHz > 48_000 || bitDepth > 16)
        val tier = when {
            isHiRes -> "Hi-Res"
            isLossless || (track.isOnline && preferredQuality == OnlineSourceEngine.QUALITY_SUPER) -> "SQ"
            bitrateKbps >= 256 || (track.isOnline && preferredQuality == OnlineSourceEngine.QUALITY_HIGH) -> "HQ"
            codec.isNotEmpty() || track.isOnline -> "标准"
            else -> return null
        }

        val sampleRateStr = formatSampleRateKhz(sampleRateHz)
        val spec = when {
            isLossless -> listOfNotNull(
                codec,
                sampleRateStr,
                bitDepth.takeIf { it > 0 }?.let { "${it}bit" }
            ).joinToString(" ")
            codec.isNotEmpty() -> when {
                bitrateKbps > 0 -> "$codec ${bitrateKbps}kbps"
                sampleRateStr != null -> "$codec $sampleRateStr"
                else -> codec
            }
            track.isOnline -> TrackInfoDialog.qualityDisplayName(preferredQuality)
            else -> ""
        }
        return Triple(tier, spec, isHiRes)
    }

    fun resolveAudioCodecLabel(mime: String?, filePath: String?): String {
        val m = mime?.lowercase(Locale.US).orEmpty()
        return when {
            m.contains("flac") -> "FLAC"
            m.contains("alac") -> "ALAC"
            m.contains("wav") || m.contains("pcm") || m.contains("audio/raw") -> "WAV"
            m.contains("ape") -> "APE"
            m.contains("dsd") || m.contains("dff") || m.contains("dsf") -> "DSD"
            m.contains("mpeg") || m.contains("mp3") -> "MP3"
            m.contains("mp4a") || m.contains("aac") -> "AAC"
            m.contains("opus") -> "OPUS"
            m.contains("vorbis") || m.contains("ogg") -> "OGG"
            !filePath.isNullOrBlank() -> when (filePath.substringAfterLast('.', "").lowercase(Locale.US)) {
                "flac" -> "FLAC"
                "m4a", "aac" -> "AAC"
                "mp3" -> "MP3"
                "wav" -> "WAV"
                "ogg" -> "OGG"
                "opus" -> "OPUS"
                "ape" -> "APE"
                "dsf", "dff" -> "DSD"
                else -> ""
            }
            else -> ""
        }
    }

    fun formatSampleRateKhz(sampleRateHz: Int): String? {
        if (sampleRateHz <= 0) return null
        return if (sampleRateHz % 1000 == 0) {
            "${sampleRateHz / 1000}kHz"
        } else {
            String.format(Locale.US, "%.1fkHz", sampleRateHz / 1000.0)
        }
    }

    fun clearForQualitySwitch() {
        loadedTechInfo = null
        loadedTechInfoQuality = null
        probedOnlineBadgeKey = null
        lastRenderedAudioBadgeKey = null
    }

    fun onThemeChanged(state: PlaybackUiState) {
        lastRenderedAudioBadgeKey = null
        updateCoverAudioBadge(state)
    }

    fun cancel() {
        techInfoJob?.cancel()
        techInfoJob = null
    }

    companion object {
        private val LOSSLESS_CODECS = setOf("FLAC", "ALAC", "WAV", "APE", "DSD")
    }
}
