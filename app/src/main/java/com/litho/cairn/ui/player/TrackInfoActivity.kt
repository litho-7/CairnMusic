package com.litho.cairn.ui.player

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.ImageViewCompat
import androidx.lifecycle.lifecycleScope
import com.litho.cairn.R
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.data.local.AudioTechnicalInfo
import com.litho.cairn.data.local.CairnOnlineMarker
import com.litho.cairn.data.local.CairnTrackMetadataTag
import com.litho.cairn.data.local.isManuallyLinkedLocal
import com.litho.cairn.data.local.pairedOnlineMarker
import com.litho.cairn.data.local.resolvedOnlinePlatformCode
import com.litho.cairn.data.local.toOnlineTrackIdentity
import com.litho.cairn.data.local.usesOnlinePlaybackStyle
import com.litho.cairn.data.model.ListeningStatsFormatter
import com.litho.cairn.data.model.MusicPlatform
import com.litho.cairn.data.model.Track
import com.litho.cairn.data.model.TrackPlayStats
import com.litho.cairn.data.model.TrackSourceType
import com.litho.cairn.databinding.ActivityTrackInfoBinding
import com.litho.cairn.flavor.OnlineSourceEngine
import com.litho.cairn.theme.CairnAlertDialogBuilder
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnTypography
import com.litho.cairn.ui.common.CairnFeedback
import com.litho.cairn.ui.common.CairnMotion
import com.litho.cairn.ui.common.TrackActionsHelper
import com.litho.cairn.ui.common.enableSeamlessEdgeToEdge
import com.litho.cairn.ui.common.formatDurationMs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/**
 * Standalone MD2 liner-notes & technical specification screen displaying editorial track metadata,
 * listening ledger, audio technical specifications, and file/pairing actions.
 */
class TrackInfoActivity : AppCompatActivity() {

    private lateinit var binding: ActivityTrackInfoBinding
    private lateinit var locator: CairnServiceLocator
    private var displayedTrack: Track? = null
    private var preferredQuality: String = ""
    private var loadDetailsJob: Job? = null

    private val themeListener = CairnTheme.Listener {
        applyThemeColors()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableSeamlessEdgeToEdge()
        CairnMotion.configureSlidePageTarget(this)
        binding = ActivityTrackInfoBinding.inflate(layoutInflater)
        setContentView(binding.root)
        CairnTheme.markAmbientHost(binding.rootTrackInfo)
        CairnTheme.addListener(themeListener)

        configureTypography()

        locator = CairnServiceLocator.get(this)
        preferredQuality = intent.getStringExtra(EXTRA_PREFERRED_QUALITY)
            ?: locator.flavorCapabilities.onlineSourceEngine.getPreferredQuality()

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootTrackInfo) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.appBarLayout.updatePadding(top = bars.top)
            binding.scrollTrackInfo.updatePadding(bottom = bars.bottom)
            insets
        }

        binding.toolbar.setNavigationOnClickListener { finish() }

        val track = resolveTrack()
        if (track == null) {
            CairnFeedback.show(this, "未找到歌曲信息")
            finish()
            return
        }
        displayedTrack = track
        applyThemeColors()
        bindHeader(track)
        loadDetails(track)
    }

    private fun configureTypography() {
        with(binding) {
            CairnTypography.markRole(infoHeaderTitle, CairnTypography.Role.SERIF_DISPLAY)
            CairnTypography.markRole(tvPlayCountNumber, CairnTypography.Role.SERIF_DISPLAY)
            listOf(
                headerListeningStats,
                headerBasicInfo,
                headerAudioSpecs,
                headerFileInfo
            ).forEach { header ->
                CairnTypography.markRole(header, CairnTypography.Role.SERIF_DISPLAY)
                ViewCompat.setAccessibilityHeading(header, true)
            }
            listOf(
                tvLinerSourceKicker,
                tvAudioFormatSpec,
                tvAudioFormatTag
            ).forEach { kicker ->
                CairnTypography.markRole(kicker, CairnTypography.Role.SANS_MEDIUM)
            }
            CairnTypography.applyToHierarchy(root)
        }
    }

    private fun applyThemeColors() {
        val primary = CairnTheme.color(this, R.color.cairn_primary)
        val secondaryText = CairnTheme.color(this, R.color.cairn_secondary_text)
        val textPrimary = CairnTheme.color(this, R.color.cairn_text_primary)
        val textSecondary = CairnTheme.color(this, R.color.cairn_text_secondary)
        val divider = CairnTheme.color(this, R.color.cairn_divider)
        val primaryCsl = CairnTheme.colorStateList(this, R.color.cairn_primary)
        val secondaryCsl = CairnTheme.colorStateList(this, R.color.cairn_text_secondary)

        with(binding) {
            tvLinerSourceKicker.setTextColor(secondaryText)
            tvLinerDuration.setTextColor(textSecondary)
            infoHeaderTitle.setTextColor(textPrimary)
            infoHeaderArtist.setTextColor(textSecondary)
            infoHeaderAlbum.setTextColor(textSecondary)

            ruleHeaderThick.setBackgroundColor(primary)
            ruleHeaderThin.setBackgroundColor(primary)

            tvAudioFormatSpec.setTextColor(textPrimary)
            tvAudioFormatTag.setTextColor(secondaryText)
            dividerAudioSummary.setBackgroundColor(divider)

            headerListeningStats.setTextColor(textPrimary)
            headerBasicInfo.setTextColor(textPrimary)
            headerAudioSpecs.setTextColor(textPrimary)
            headerFileInfo.setTextColor(textPrimary)

            indexListeningStats.setTextColor(secondaryText)
            indexBasicInfo.setTextColor(secondaryText)
            indexAudioSpecs.setTextColor(secondaryText)
            indexFileInfo.setTextColor(secondaryText)

            tvPlayCountNumber.setTextColor(primary)
            tvPlayCountUnit.setTextColor(textSecondary)
            tvPlayCountPoetic.setTextColor(textSecondary)
            tvFirstListenLabel.setTextColor(textSecondary)
            tvFirstListenValue.setTextColor(textPrimary)
            tvLastPlayedLabel.setTextColor(textSecondary)
            tvLastPlayedValue.setTextColor(textPrimary)
            tvTimeSlotLabel.setTextColor(textSecondary)
            tvTimeSlotValue.setTextColor(textPrimary)

            dividerLedgerTop.setBackgroundColor(divider)
            dividerLedgerVertical.setBackgroundColor(divider)
            dividerLedgerBottom.setBackgroundColor(divider)
            ruleBasicTop.setBackgroundColor(divider)
            ruleAudioTop.setBackgroundColor(divider)
            ruleFileTop.setBackgroundColor(divider)
            ruleColophon.setBackgroundColor(divider)
            tvLinerColophon.setTextColor(textSecondary)

            rethemeRows(containerBasicRows, primary, textPrimary, textSecondary, divider, primaryCsl, secondaryCsl)
            rethemeRows(containerAudioRows, primary, textPrimary, textSecondary, divider, primaryCsl, secondaryCsl)
            rethemeRows(containerFileRows, primary, textPrimary, textSecondary, divider, primaryCsl, secondaryCsl)
        }
    }

    private fun rethemeRows(
        container: LinearLayout,
        primary: Int,
        textPrimary: Int,
        textSecondary: Int,
        divider: Int,
        primaryCsl: android.content.res.ColorStateList,
        secondaryCsl: android.content.res.ColorStateList
    ) {
        for (i in 0 until container.childCount) {
            val row = container.getChildAt(i)
            row.findViewById<View>(R.id.rowDivider)?.setBackgroundColor(divider)
            if (row.tag == ROW_TYPE_ACTION) {
                row.findViewById<TextView>(R.id.actionTitle)?.setTextColor(primary)
                row.findViewById<TextView>(R.id.actionSubtitle)?.setTextColor(textSecondary)
                row.findViewById<ImageView>(R.id.actionIcon)?.let {
                    ImageViewCompat.setImageTintList(it, primaryCsl)
                }
                row.findViewById<ImageView>(R.id.actionChevron)?.let {
                    ImageViewCompat.setImageTintList(it, secondaryCsl)
                }
            } else {
                row.findViewById<TextView>(R.id.textLabel)?.setTextColor(textSecondary)
                row.findViewById<TextView>(R.id.textValue)?.setTextColor(textPrimary)
            }
        }
    }

    private fun resolveTrack(): Track? {
        val trackId = intent.getStringExtra(EXTRA_TRACK_ID)
        val display = locator.playbackController.state.value.displayTrack
        if (display != null && (trackId == null || display.id == trackId)) {
            return display
        }
        val current = locator.playbackController.state.value.currentTrack
        if (current != null && (trackId == null || current.id == trackId)) {
            return current
        }
        val queued = locator.playbackController.state.value.queue.firstOrNull { it.id == trackId }
        if (queued != null) return queued

        val id = trackId ?: return null
        val sourceType = TrackSourceType.fromValue(intent.getIntExtra(EXTRA_SOURCE_TYPE, 0))
        return Track(
            id = id,
            sourceType = sourceType,
            pluginId = intent.getStringExtra(EXTRA_PLUGIN_ID),
            sourceTrackId = intent.getStringExtra(EXTRA_SOURCE_TRACK_ID).orEmpty(),
            title = intent.getStringExtra(EXTRA_TITLE).orEmpty(),
            artist = intent.getStringExtra(EXTRA_ARTIST).orEmpty(),
            album = intent.getStringExtra(EXTRA_ALBUM).orEmpty(),
            albumId = intent.getLongExtra(EXTRA_ALBUM_ID, 0L),
            durationMs = intent.getLongExtra(EXTRA_DURATION_MS, 0L),
            filePath = intent.getStringExtra(EXTRA_FILE_PATH),
            artworkUri = intent.getStringExtra(EXTRA_ARTWORK_URI),
            bitrateKbps = intent.getIntExtra(EXTRA_BITRATE_KBPS, 0),
            mimeType = intent.getStringExtra(EXTRA_MIME_TYPE),
            extraJson = intent.getStringExtra(EXTRA_EXTRA_JSON)
        )
    }

    private fun formatSourceLabel(track: Track): String {
        val onlineEnabled = locator.flavorCapabilities.isOnlineEnabled
        val onlineStyle = track.usesOnlinePlaybackStyle(onlineEnabled)
        if (!onlineStyle) return "本地曲库"
        val platformName = MusicPlatform.displayName(track.resolvedOnlinePlatformCode())
        val marker = track.pairedOnlineMarker()
        return when {
            marker != null && marker.manualLink -> "在线 · $platformName（已挂接本地）"
            marker != null -> "在线 · $platformName（已下载）"
            locator.repository.findMatchedLocalTrack(track) != null -> "在线 · $platformName（已下载）"
            else -> "在线 · $platformName"
        }
    }

    private fun bindHeader(track: Track) {
        binding.tvLinerSourceKicker.text = formatSourceLabel(track)
        if (track.durationMs > 0L) {
            binding.tvLinerDuration.text = formatDurationMs(track.durationMs)
            binding.tvLinerDuration.isVisible = true
        } else {
            binding.tvLinerDuration.isVisible = false
        }
        binding.infoHeaderTitle.text = track.title.ifBlank { getString(R.string.not_playing) }
        binding.infoHeaderArtist.text = track.artist.ifBlank { "未知歌手" }
        if (track.album.isNotBlank()) {
            binding.infoHeaderAlbum.text = track.album
            binding.infoHeaderAlbum.isVisible = true
        } else {
            binding.infoHeaderAlbum.isVisible = false
        }
        locator.artworkLoader.loadInto(binding.infoCover, track, sizePx = 384)
    }

    private fun loadDetails(track: Track) {
        loadDetailsJob?.cancel()
        loadDetailsJob = lifecycleScope.launch {
            val (techInfo, playStats, matchedLocal) = withContext(Dispatchers.IO) {
                val tech = valTechInfo(track)
                val stats = runCatching {
                    locator.repository.getTrackPlayStats(listOf(track.id))[track.id]
                }.getOrNull() ?: TrackPlayStats(track.id)
                val matched = if (track.isOnline && locator.flavorCapabilities.isOnlineEnabled) {
                    locator.repository.findMatchedLocalTrack(track)
                } else {
                    null
                }
                Triple(tech, stats, matched)
            }
            if (isDestroyed || isFinishing) return@launch
            bindAudioSummaryStrip(track, techInfo, matchedLocal)
            bindListeningStats(track, playStats)
            bindBasicInfo(track)
            bindAudioSpecs(track, techInfo)
            bindFileAndPairing(track, techInfo, matchedLocal)
            updateSectionIndices()
            applyThemeColors()
        }
    }

    private fun valTechInfo(track: Track): AudioTechnicalInfo {
        val path = track.filePath
        return if (track.isLocal && !path.isNullOrBlank()) {
            CairnTrackMetadataTag.readTechnicalInfo(File(path))
        } else {
            AudioTechnicalInfo()
        }
    }

    private fun bindAudioSummaryStrip(
        track: Track,
        techInfo: AudioTechnicalInfo,
        matchedLocal: Track?
    ) {
        val specText: String
        val rightTag: String

        if (track.isOnline) {
            val platformName = MusicPlatform.displayName(
                MusicPlatform.normalizeCode(track.platformCode, track.extraJson)
            )
            val qualityName = TrackInfoDialog.qualityDisplayName(preferredQuality)
            specText = listOf(qualityName, platformName)
                .filter { it.isNotBlank() }
                .joinToString(" · ")
            rightTag = when {
                matchedLocal != null && matchedLocal.isManuallyLinkedLocal() -> getString(R.string.home_linked)
                matchedLocal != null -> getString(R.string.home_downloaded)
                else -> getString(R.string.track_info_stream_online)
            }
        } else {
            val parts = ArrayList<String>(4)
            formatShortAudioCodec(techInfo.mimeType ?: track.mimeType, track.filePath)?.let {
                parts.add(it)
            }
            if (techInfo.sampleRateHz > 0) {
                parts.add(formatSampleRateKHz(techInfo.sampleRateHz))
            }
            if (techInfo.bitDepth > 0) {
                parts.add("${techInfo.bitDepth}-bit")
            }
            val bitrate = techInfo.bitrateKbps.takeIf { it > 0 } ?: track.bitrateKbps
            if (bitrate > 0) {
                parts.add("$bitrate kbps")
            }
            specText = parts.joinToString(" · ")
            rightTag = when {
                techInfo.fileSizeBytes > 0L -> Formatter.formatShortFileSize(this, techInfo.fileSizeBytes)
                techInfo.channelCount > 0 -> formatShortChannel(techInfo.channelCount)
                else -> ""
            }
        }

        val visible = specText.isNotBlank() || rightTag.isNotBlank()
        binding.stripAudioSummary.isVisible = visible
        binding.dividerAudioSummary.isVisible = visible
        if (!visible) return

        binding.tvAudioFormatSpec.text = specText.ifBlank { rightTag }
        val showRightTag = specText.isNotBlank() && rightTag.isNotBlank()
        binding.tvAudioFormatTag.text = rightTag
        binding.tvAudioFormatTag.isVisible = showRightTag

        val copyPayload = listOf(specText, rightTag).filter { it.isNotBlank() }.joinToString(" · ")
        binding.stripAudioSummary.setOnLongClickListener {
            copyToClipboard(getString(R.string.track_info_audio_summary_label), copyPayload)
            true
        }
    }

    private fun bindListeningStats(track: Track, stats: TrackPlayStats) {
        val playCount = stats.completeCount
        val countCopyLabel = getString(R.string.track_info_play_count_label)
        val countSummary: String

        binding.tvPlayCountNumber.text = playCount.toString()
        if (playCount > 0) {
            val meters = estimatePoeticMeters(track.durationMs, playCount)
            binding.tvPlayCountPoetic.text = getString(R.string.track_info_kite_distance, meters)
            countSummary = "累计播放 $playCount 次 · 如同风筝飞翔了 $meters 米"
        } else {
            binding.tvPlayCountPoetic.text = getString(R.string.track_info_no_plays_yet)
            countSummary = "累计播放 0 次"
        }
        binding.rowListeningHero.setOnLongClickListener {
            copyToClipboard(countCopyLabel, countSummary)
            true
        }

        val firstListenLabel = getString(R.string.stats_first_listen)
        val firstListenText = if (stats.firstListenAtMs > 0L) {
            ListeningStatsFormatter.formatTimestamp(stats.firstListenAtMs)
        } else {
            getString(R.string.stats_first_listen_unknown)
        }
        binding.tvFirstListenValue.text = firstListenText
        binding.cellFirstListen.setOnLongClickListener {
            copyToClipboard(firstListenLabel, firstListenText)
            true
        }

        val lastPlayedLabel = getString(R.string.track_info_last_played)
        val lastPlayedText = if (stats.lastPlayedAtMs > 0L) {
            ListeningStatsFormatter.formatTimestamp(stats.lastPlayedAtMs)
        } else {
            getString(R.string.track_info_no_play_record)
        }
        binding.tvLastPlayedValue.text = lastPlayedText
        binding.cellLastPlayed.setOnLongClickListener {
            copyToClipboard(lastPlayedLabel, lastPlayedText)
            true
        }

        val timeSlotLabel = getString(R.string.track_info_time_slot)
        val timeSlotText = if (stats.lastPlayedAtMs > 0L) {
            formatListeningTimeSlot(stats.lastPlayedAtMs)
        } else {
            getString(R.string.track_info_no_time_slot)
        }
        binding.tvTimeSlotValue.text = timeSlotText
        binding.rowTimeSlot.setOnLongClickListener {
            copyToClipboard(timeSlotLabel, timeSlotText)
            true
        }
    }

    private fun estimatePoeticMeters(durationMs: Long, playCount: Int): Int {
        val effectiveSeconds = if (durationMs > 0L) {
            (durationMs / 1000L).toInt().coerceAtLeast(30)
        } else {
            180
        }
        return ((effectiveSeconds * playCount) * 0.6f).toInt().coerceAtLeast(playCount * 20)
    }

    private fun formatListeningTimeSlot(timeMs: Long): String {
        val cal = java.util.Calendar.getInstance().apply { timeInMillis = timeMs }
        val hour = cal.get(java.util.Calendar.HOUR_OF_DAY)
        return when (hour) {
            in 5..8 -> "清晨（05:00–08:59）"
            in 9..11 -> "上午（09:00–11:59）"
            in 12..13 -> "午间（12:00–13:59）"
            in 14..17 -> "午后（14:00–17:59）"
            in 18..22 -> "夜晚（18:00–22:59）"
            else -> "深夜（23:00–04:59）"
        }
    }

    private fun formatShortAudioCodec(mime: String?, filePath: String?): String? {
        val lowerMime = mime?.lowercase(Locale.ROOT).orEmpty()
        val fromMime = when {
            lowerMime.contains("flac") -> "FLAC"
            lowerMime.contains("mpeg") || lowerMime.contains("mp3") -> "MP3"
            lowerMime.contains("mp4a") || lowerMime.contains("aac") -> "AAC"
            lowerMime.contains("opus") -> "OPUS"
            lowerMime.contains("vorbis") || lowerMime.contains("ogg") -> "OGG"
            lowerMime.contains("alac") -> "ALAC"
            lowerMime.contains("wav") || lowerMime.contains("x-wav") -> "WAV"
            lowerMime.contains("ape") -> "APE"
            lowerMime.contains("dsd") || lowerMime.contains("dsf") -> "DSD"
            lowerMime.contains("aiff") -> "AIFF"
            else -> null
        }
        if (fromMime != null) return fromMime
        val ext = filePath?.substringAfterLast('.', "")?.trim()?.uppercase(Locale.ROOT).orEmpty()
        return ext.takeIf { it.length in 2..5 && it.all { ch -> ch.isLetterOrDigit() } }
    }

    private fun formatSampleRateKHz(sampleRateHz: Int): String {
        if (sampleRateHz % 1000 == 0) {
            return "${sampleRateHz / 1000} kHz"
        }
        return String.format(Locale.US, "%.1f kHz", sampleRateHz / 1000.0).replace(".0 ", " ")
    }

    private fun formatShortChannel(channelCount: Int): String = when (channelCount) {
        1 -> getString(R.string.track_info_channel_mono)
        2 -> getString(R.string.track_info_channel_stereo)
        else -> getString(R.string.track_info_channel_multi, channelCount)
    }

    private fun formatDetailedChannel(channelCount: Int): String = when (channelCount) {
        1 -> "1 ch（${getString(R.string.track_info_channel_mono)}）"
        2 -> "2 ch（${getString(R.string.track_info_channel_stereo)}）"
        else -> "$channelCount ch"
    }

    private fun bindBasicInfo(track: Track) {
        binding.containerBasicRows.removeAllViews()
        addInfoRow(binding.containerBasicRows, "歌名", track.title.ifBlank { "未知" })
        addInfoRow(binding.containerBasicRows, "歌手", track.artist.ifBlank { "未知" })
        if (track.album.isNotBlank()) {
            addInfoRow(binding.containerBasicRows, "专辑", track.album)
        }
        if (track.durationMs > 0L) {
            addInfoRow(binding.containerBasicRows, "时长", formatDurationMs(track.durationMs))
        }
        val sourceText = formatSourceLabel(track)
        addInfoRow(binding.containerBasicRows, "来源", sourceText)
        finalizeSectionDividers(binding.containerBasicRows)
    }

    private fun bindAudioSpecs(track: Track, techInfo: AudioTechnicalInfo) {
        binding.containerAudioRows.removeAllViews()
        if (track.isOnline) {
            val platformName = MusicPlatform.displayName(
                MusicPlatform.normalizeCode(track.platformCode, track.extraJson)
            )
            addInfoRow(binding.containerAudioRows, "当前音质", TrackInfoDialog.qualityDisplayName(preferredQuality))
            addInfoRow(binding.containerAudioRows, "来源平台", platformName)
            if (track.sourceTrackId.isNotBlank()) {
                addInfoRow(binding.containerAudioRows, "歌曲 ID", track.sourceTrackId)
            }
        } else {
            val mime = techInfo.mimeType ?: track.mimeType
            if (!mime.isNullOrBlank()) {
                addInfoRow(binding.containerAudioRows, "格式", mime)
            }
            val bitrate = techInfo.bitrateKbps.takeIf { it > 0 } ?: track.bitrateKbps
            if (bitrate > 0) {
                addInfoRow(binding.containerAudioRows, "码率", "$bitrate kbps")
            }
            if (techInfo.sampleRateHz > 0) {
                addInfoRow(binding.containerAudioRows, "采样率", "${techInfo.sampleRateHz} Hz")
            }
            if (techInfo.bitDepth > 0) {
                addInfoRow(binding.containerAudioRows, getString(R.string.track_info_bit_depth), "${techInfo.bitDepth}-bit")
            }
            if (techInfo.channelCount > 0) {
                addInfoRow(binding.containerAudioRows, "声道", formatDetailedChannel(techInfo.channelCount))
            }
        }
        finalizeSectionDividers(binding.containerAudioRows)
        binding.cardAudioSpecs.visibility =
            if (binding.containerAudioRows.childCount > 0) View.VISIBLE else View.GONE
    }

    private fun bindFileAndPairing(
        track: Track,
        techInfo: AudioTechnicalInfo,
        matchedLocal: Track?
    ) {
        binding.containerFileRows.removeAllViews()
        if (track.isLocal) {
            if (techInfo.fileSizeBytes > 0L) {
                addInfoRow(
                    binding.containerFileRows,
                    "文件大小",
                    Formatter.formatShortFileSize(this, techInfo.fileSizeBytes)
                )
            }
            if (!track.filePath.isNullOrBlank()) {
                addInfoRow(binding.containerFileRows, "文件路径", track.filePath)
            }
            val marker = CairnOnlineMarker.parseExtraJson(track.extraJson) ?: techInfo.marker
            if (marker != null) {
                val pName = MusicPlatform.displayName(marker.platform)
                val pairingKind = if (marker.manualLink) "手动挂接" else "在线下载"
                addInfoRow(
                    binding.containerFileRows,
                    "在线配对",
                    "$pName · ID ${marker.sourceId}（$pairingKind · ${TrackInfoDialog.qualityDisplayName(marker.quality)}）"
                )
                if (locator.flavorCapabilities.isOnlineEnabled) {
                    val allQualities = listOf(
                        OnlineSourceEngine.QUALITY_LOW,
                        OnlineSourceEngine.QUALITY_STANDARD,
                        OnlineSourceEngine.QUALITY_HIGH,
                        OnlineSourceEngine.QUALITY_SUPER
                    )
                    val normalizedMarkerQuality = TrackInfoDialog.normalizeQualityCode(marker.quality)
                    val curIdx = allQualities.indexOf(normalizedMarkerQuality)
                    if (curIdx < allQualities.lastIndex) {
                        addActionRow(
                            container = binding.containerFileRows,
                            label = "提升音质",
                            value = "点击选择更高音质重新下载",
                            iconRes = R.drawable.ic_download
                        ) {
                            showUpgradeQualityDialog(
                                track,
                                marker,
                                allQualities.subList(curIdx.coerceAtLeast(-1) + 1, allQualities.size)
                            )
                        }
                    }
                    if (marker.manualLink) {
                        val onlineProxy = track.toOnlineTrackIdentity()
                        if (onlineProxy != null) {
                            addActionRow(
                                container = binding.containerFileRows,
                                label = "更换挂接",
                                value = "重新选择对应的本地音频文件",
                                iconRes = R.drawable.ic_link
                            ) {
                                TrackActionsHelper.showLinkLocalTrackSheet(
                                    context = this,
                                    scope = lifecycleScope,
                                    onlineTrack = onlineProxy,
                                    onLinked = { updated ->
                                        locator.playbackController.replaceTrackInQueue(track.id, updated)
                                        displayedTrack = updated
                                        bindHeader(updated)
                                        loadDetails(updated)
                                    }
                                )
                            }
                        }
                        addActionRow(
                            container = binding.containerFileRows,
                            label = "解除挂接",
                            value = "恢复为纯本地曲目样式",
                            iconRes = R.drawable.ic_link_off
                        ) {
                            lifecycleScope.launch {
                                val restored = locator.repository.unlinkLocalTrack(track.id)
                                if (restored != null) {
                                    locator.playbackController.replaceTrackInQueue(track.id, restored)
                                    if (!isDestroyed && !isFinishing) {
                                        displayedTrack = restored
                                        bindHeader(restored)
                                        loadDetails(restored)
                                        CairnFeedback.show(this@TrackInfoActivity, "已解除在线挂接")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } else if (track.isOnline && locator.flavorCapabilities.isOnlineEnabled) {
            if (matchedLocal != null) {
                if (!matchedLocal.filePath.isNullOrBlank()) {
                    addInfoRow(binding.containerFileRows, "已配对本地文件", matchedLocal.filePath)
                }
                if (matchedLocal.isManuallyLinkedLocal()) {
                    addActionRow(
                        container = binding.containerFileRows,
                        label = "解除挂接",
                        value = "解除与本地文件「${matchedLocal.title}」的挂接",
                        iconRes = R.drawable.ic_link_off
                    ) {
                        lifecycleScope.launch {
                            val restored = locator.repository.unlinkLocalTrack(matchedLocal.id)
                            if (restored != null) {
                                locator.playbackController.replaceTrackInQueue(matchedLocal.id, restored)
                            }
                            if (!isDestroyed && !isFinishing) {
                                bindHeader(track)
                                loadDetails(track)
                                CairnFeedback.show(this@TrackInfoActivity, "已解除在线挂接")
                            }
                        }
                    }
                }
            } else {
                addActionRow(
                    container = binding.containerFileRows,
                    label = "挂接本地歌曲",
                    value = "选择已有本地音源关联到此在线歌曲",
                    iconRes = R.drawable.ic_link
                ) {
                    TrackActionsHelper.showLinkLocalTrackSheet(
                        context = this,
                        scope = lifecycleScope,
                        onlineTrack = track,
                        onLinked = { updatedLocal ->
                            locator.playbackController.replaceTrackInQueue(track.id, updatedLocal)
                            if (!isDestroyed && !isFinishing) {
                                displayedTrack = updatedLocal
                                bindHeader(updatedLocal)
                                loadDetails(updatedLocal)
                            }
                        }
                    )
                }
            }
        }
        finalizeSectionDividers(binding.containerFileRows)
        binding.cardFileInfo.visibility =
            if (binding.containerFileRows.childCount > 0) View.VISIBLE else View.GONE
    }

    private fun updateSectionIndices() {
        var nextIndex = 1
        binding.indexListeningStats.text = String.format(Locale.US, "%02d", nextIndex++)
        binding.indexBasicInfo.text = String.format(Locale.US, "%02d", nextIndex++)
        if (binding.cardAudioSpecs.isVisible) {
            binding.indexAudioSpecs.text = String.format(Locale.US, "%02d", nextIndex++)
        }
        if (binding.cardFileInfo.isVisible) {
            binding.indexFileInfo.text = String.format(Locale.US, "%02d", nextIndex)
        }
    }

    private fun showUpgradeQualityDialog(
        localTrack: Track,
        marker: CairnOnlineMarker,
        candidates: List<String>
    ) {
        val labels = candidates.map { TrackInfoDialog.qualityDisplayName(it) }.toTypedArray()
        CairnAlertDialogBuilder(this)
            .setTitle("提升下载音质（当前：${TrackInfoDialog.qualityDisplayName(marker.quality)}）")
            .setItems(labels) { _, which ->
                val targetQuality = candidates[which]
                val onlineProxy = Track(
                    id = Track.pluginTrackId(marker.platform, marker.sourceId),
                    sourceType = TrackSourceType.PLUGIN,
                    pluginId = marker.platform,
                    sourceTrackId = marker.sourceId,
                    title = localTrack.title,
                    artist = localTrack.artist,
                    album = localTrack.album,
                    durationMs = localTrack.durationMs,
                    artworkUri = localTrack.artworkUri
                )
                CairnFeedback.show(this, "开始升级至${TrackInfoDialog.qualityDisplayName(targetQuality)}…")
                lifecycleScope.launch {
                    val res = locator.flavorCapabilities.onlineSourceEngine.downloadTrack(
                        track = onlineProxy,
                        quality = targetQuality,
                        replaceTrack = localTrack
                    )
                    res.onSuccess { result ->
                        locator.repository.scanLocalLibrary()
                        val updatedLocal = locator.repository.localTracks.value.firstOrNull { local ->
                            (result.contentUri != null && local.contentUri == result.contentUri) ||
                                (result.filePath.startsWith("/") && local.filePath == result.filePath)
                        } ?: locator.repository.findMatchedLocalTrack(onlineProxy)
                        if (updatedLocal != null) {
                            locator.playbackController.replaceTrackInQueue(localTrack.id, updatedLocal)
                        }
                        if (!isDestroyed && !isFinishing) {
                            CairnFeedback.show(
                                this@TrackInfoActivity,
                                "已覆盖升级至${TrackInfoDialog.qualityDisplayName(targetQuality)}"
                            )
                        }
                    }.onFailure { err ->
                        if (!isDestroyed && !isFinishing) {
                            CairnFeedback.show(this@TrackInfoActivity, err.message ?: "提升音质失败")
                        }
                    }
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun addActionRow(
        container: LinearLayout,
        label: String,
        value: String,
        @DrawableRes iconRes: Int,
        onClick: () -> Unit
    ) {
        val row = LayoutInflater.from(this).inflate(R.layout.item_track_info_row, container, false)
        row.tag = ROW_TYPE_ACTION
        val content = row.findViewById<View>(R.id.rowContent)
        row.findViewById<View>(R.id.specContainer).isVisible = false
        row.findViewById<View>(R.id.actionContainer).isVisible = true

        val iconView = row.findViewById<ImageView>(R.id.actionIcon)
        val titleView = row.findViewById<TextView>(R.id.actionTitle)
        val subtitleView = row.findViewById<TextView>(R.id.actionSubtitle)
        val chevronView = row.findViewById<ImageView>(R.id.actionChevron)

        iconView.setImageResource(iconRes)
        ImageViewCompat.setImageTintList(iconView, CairnTheme.colorStateList(this, R.color.cairn_primary))
        titleView.text = label
        titleView.setTextColor(CairnTheme.color(this, R.color.cairn_primary))
        CairnTypography.markRole(titleView, CairnTypography.Role.SANS_MEDIUM)
        subtitleView.text = value
        subtitleView.setTextColor(CairnTheme.color(this, R.color.cairn_text_secondary))
        ImageViewCompat.setImageTintList(chevronView, CairnTheme.colorStateList(this, R.color.cairn_text_secondary))

        content.setOnClickListener { onClick() }
        CairnTypography.applyToHierarchy(row)
        container.addView(row)
    }

    private fun addInfoRow(container: LinearLayout, label: String, value: String) {
        val row = LayoutInflater.from(this).inflate(R.layout.item_track_info_row, container, false)
        row.tag = ROW_TYPE_SPEC
        val content = row.findViewById<View>(R.id.rowContent)
        row.findViewById<View>(R.id.specContainer).isVisible = true
        row.findViewById<View>(R.id.actionContainer).isVisible = false

        val labelView = row.findViewById<TextView>(R.id.textLabel)
        val valueView = row.findViewById<TextView>(R.id.textValue)
        labelView.text = label
        labelView.setTextColor(CairnTheme.color(this, R.color.cairn_text_secondary))
        valueView.text = value
        valueView.setTextColor(CairnTheme.color(this, R.color.cairn_text_primary))

        content.setOnLongClickListener {
            copyToClipboard(label, value)
            true
        }
        CairnTypography.applyToHierarchy(row)
        container.addView(row)
    }

    private fun finalizeSectionDividers(container: LinearLayout) {
        val lastIndex = container.childCount - 1
        for (i in 0..lastIndex) {
            val divider = container.getChildAt(i).findViewById<View>(R.id.rowDivider)
            divider?.isVisible = i < lastIndex
        }
    }

    private fun copyToClipboard(label: String, value: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(ClipData.newPlainText(label, value))
        CairnFeedback.show(this, "已复制$label")
    }

    override fun finish() {
        super.finish()
        CairnMotion.finishSlidePage(this)
    }

    override fun onDestroy() {
        loadDetailsJob?.cancel()
        CairnTheme.removeListener(themeListener)
        super.onDestroy()
    }

    companion object {
        private const val ROW_TYPE_SPEC = "spec"
        private const val ROW_TYPE_ACTION = "action"

        private const val EXTRA_TRACK_ID = "extra_track_id"
        private const val EXTRA_SOURCE_TYPE = "extra_source_type"
        private const val EXTRA_PLUGIN_ID = "extra_plugin_id"
        private const val EXTRA_SOURCE_TRACK_ID = "extra_source_track_id"
        private const val EXTRA_TITLE = "extra_title"
        private const val EXTRA_ARTIST = "extra_artist"
        private const val EXTRA_ALBUM = "extra_album"
        private const val EXTRA_ALBUM_ID = "extra_album_id"
        private const val EXTRA_DURATION_MS = "extra_duration_ms"
        private const val EXTRA_FILE_PATH = "extra_file_path"
        private const val EXTRA_ARTWORK_URI = "extra_artwork_uri"
        private const val EXTRA_BITRATE_KBPS = "extra_bitrate_kbps"
        private const val EXTRA_MIME_TYPE = "extra_mime_type"
        private const val EXTRA_EXTRA_JSON = "extra_extra_json"
        private const val EXTRA_PREFERRED_QUALITY = "extra_preferred_quality"

        fun createIntent(context: Context, track: Track, preferredQuality: String): Intent =
            Intent(context, TrackInfoActivity::class.java)
                .putExtra(EXTRA_TRACK_ID, track.id)
                .putExtra(EXTRA_SOURCE_TYPE, track.sourceType.value)
                .putExtra(EXTRA_PLUGIN_ID, track.pluginId)
                .putExtra(EXTRA_SOURCE_TRACK_ID, track.sourceTrackId)
                .putExtra(EXTRA_TITLE, track.title)
                .putExtra(EXTRA_ARTIST, track.artist)
                .putExtra(EXTRA_ALBUM, track.album)
                .putExtra(EXTRA_ALBUM_ID, track.albumId)
                .putExtra(EXTRA_DURATION_MS, track.durationMs)
                .putExtra(EXTRA_FILE_PATH, track.filePath)
                .putExtra(EXTRA_ARTWORK_URI, track.artworkUri)
                .putExtra(EXTRA_BITRATE_KBPS, track.bitrateKbps)
                .putExtra(EXTRA_MIME_TYPE, track.mimeType)
                .putExtra(EXTRA_EXTRA_JSON, track.extraJson)
                .putExtra(EXTRA_PREFERRED_QUALITY, preferredQuality)

        fun start(context: Context, track: Track, preferredQuality: String) {
            val intent = createIntent(context, track, preferredQuality)
            if (context is AppCompatActivity) {
                CairnMotion.startSlidePage(context, intent)
            } else {
                context.startActivity(intent)
            }
        }
    }
}
