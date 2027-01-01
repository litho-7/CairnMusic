package com.litho.cairn.ui.player

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.litho.cairn.R
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.data.local.AudioTechnicalInfo
import com.litho.cairn.data.local.CairnOnlineMarker
import com.litho.cairn.data.local.CairnTrackMetadataTag
import com.litho.cairn.data.local.isManuallyLinkedLocal
import com.litho.cairn.data.local.isPairedOnlineLocal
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
import com.litho.cairn.ui.common.CairnFeedback
import com.litho.cairn.ui.common.CairnMotion
import com.litho.cairn.ui.common.TrackActionsHelper
import com.litho.cairn.ui.common.enableSeamlessEdgeToEdge
import com.litho.cairn.ui.common.formatDurationMs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Standalone MD2 screen displaying sectioned track metadata, technical audio specs,
 * file/pairing details, and local listening statistics.
 */
class TrackInfoActivity : AppCompatActivity() {

    private lateinit var binding: ActivityTrackInfoBinding
    private lateinit var locator: CairnServiceLocator
    private var displayedTrack: Track? = null
    private var preferredQuality: String = ""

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

    private fun applyThemeColors() {
        val primary = CairnTheme.color(this, R.color.cairn_primary)
        binding.headerListeningStats.setTextColor(primary)
        binding.headerBasicInfo.setTextColor(primary)
        binding.headerAudioSpecs.setTextColor(primary)
        binding.headerFileInfo.setTextColor(primary)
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
        binding.infoHeaderTitle.text = track.title.ifBlank { getString(R.string.not_playing) }
        binding.infoHeaderArtist.text = track.artist.ifBlank { "未知歌手" }
        val sourceLabel = formatSourceLabel(track)
        val durationLabel = if (track.durationMs > 0L) formatDurationMs(track.durationMs) else ""
        binding.infoHeaderMeta.text = listOf(sourceLabel, durationLabel)
            .filter { it.isNotBlank() }
            .joinToString(" · ")
        locator.artworkLoader.loadInto(binding.infoCover, track, sizePx = 256)
    }

    private fun loadDetails(track: Track) {
        lifecycleScope.launch {
            val (techInfo, playStats) = withContext(Dispatchers.IO) {
                val tech = valTechInfo(track)
                val stats = runCatching {
                    locator.repository.getTrackPlayStats(listOf(track.id))[track.id]
                }.getOrNull() ?: TrackPlayStats(track.id)
                tech to stats
            }
            if (isDestroyed || isFinishing) return@launch
            bindListeningStats(track, playStats)
            bindBasicInfo(track)
            bindAudioSpecs(track, techInfo)
            bindFileAndPairing(track, techInfo)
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

    private fun bindListeningStats(track: Track, stats: TrackPlayStats) {
        val playCount = stats.completeCount
        binding.containerStatsRows.removeAllViews()

        val countSummary = if (playCount > 0) {
            val meters = estimatePoeticMeters(track.durationMs, playCount)
            "累计播放 $playCount 次 · 如同风筝飞翔了 $meters 米"
        } else {
            "累计播放 0 次"
        }
        addInfoRow(binding.containerStatsRows, "播放次数", countSummary)

        val firstListenText = if (stats.firstListenAtMs > 0L) {
            ListeningStatsFormatter.formatTimestamp(stats.firstListenAtMs)
        } else {
            getString(R.string.stats_first_listen_unknown)
        }
        addInfoRow(binding.containerStatsRows, getString(R.string.stats_first_listen), firstListenText)

        val lastPlayedText = if (stats.lastPlayedAtMs > 0L) {
            ListeningStatsFormatter.formatTimestamp(stats.lastPlayedAtMs)
        } else {
            "暂无播放记录"
        }
        addInfoRow(binding.containerStatsRows, "最近播放", lastPlayedText)

        val timeSlotText = if (stats.lastPlayedAtMs > 0L) {
            formatListeningTimeSlot(stats.lastPlayedAtMs)
        } else {
            "暂无偏好时段"
        }
        addInfoRow(binding.containerStatsRows, "常听时段", timeSlotText)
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
            if (techInfo.channelCount > 0) {
                addInfoRow(binding.containerAudioRows, "声道", "${techInfo.channelCount} ch")
            }
        }
        binding.cardAudioSpecs.visibility =
            if (binding.containerAudioRows.childCount > 0) View.VISIBLE else View.GONE
    }

    private fun bindFileAndPairing(track: Track, techInfo: AudioTechnicalInfo) {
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
                            binding.containerFileRows,
                            "提升音质",
                            "点击选择更高音质重新下载"
                        ) {
                            showUpgradeQualityDialog(track, marker, allQualities.subList(curIdx.coerceAtLeast(-1) + 1, allQualities.size))
                        }
                    }
                    if (marker.manualLink) {
                        val onlineProxy = track.toOnlineTrackIdentity()
                        if (onlineProxy != null) {
                            addActionRow(
                                binding.containerFileRows,
                                "更换挂接",
                                "重新选择对应的本地音频文件"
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
                            binding.containerFileRows,
                            "解除挂接",
                            "恢复为纯本地曲目样式"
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
            val matchedLocal = locator.repository.findMatchedLocalTrack(track)
            if (matchedLocal != null) {
                if (!matchedLocal.filePath.isNullOrBlank()) {
                    addInfoRow(binding.containerFileRows, "已配对本地文件", matchedLocal.filePath)
                }
                if (matchedLocal.isManuallyLinkedLocal()) {
                    addActionRow(
                        binding.containerFileRows,
                        "解除挂接",
                        "解除与本地文件「${matchedLocal.title}」的挂接"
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
                    binding.containerFileRows,
                    "挂接本地歌曲",
                    "选择已有本地音源关联到此在线歌曲"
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
        binding.cardFileInfo.visibility =
            if (binding.containerFileRows.childCount > 0) View.VISIBLE else View.GONE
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
                    val res = locator.flavorCapabilities.onlineSourceEngine.downloadTrack(onlineProxy, targetQuality)
                    res.onSuccess {
                        locator.repository.scanLocalLibrary()
                        if (!isDestroyed && !isFinishing) {
                            CairnFeedback.show(this@TrackInfoActivity, "已升级至${TrackInfoDialog.qualityDisplayName(targetQuality)}并保存至 Music/Cairn")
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
        onClick: () -> Unit
    ) {
        val row = LayoutInflater.from(this).inflate(R.layout.item_track_info_row, container, false)
        val labelView = row.findViewById<TextView>(R.id.textLabel)
        val valueView = row.findViewById<TextView>(R.id.textValue)
        labelView.text = label
        labelView.setTextColor(CairnTheme.color(this, R.color.cairn_text_secondary))
        valueView.text = value
        valueView.setTextColor(CairnTheme.color(this, R.color.cairn_primary))
        row.setOnClickListener { onClick() }
        container.addView(row)
    }

    private fun addInfoRow(container: LinearLayout, label: String, value: String) {
        val row = LayoutInflater.from(this).inflate(R.layout.item_track_info_row, container, false)
        val labelView = row.findViewById<TextView>(R.id.textLabel)
        val valueView = row.findViewById<TextView>(R.id.textValue)
        labelView.text = label
        labelView.setTextColor(CairnTheme.color(this, R.color.cairn_text_secondary))
        valueView.text = value
        valueView.setTextColor(CairnTheme.color(this, R.color.cairn_text_primary))
        row.setOnLongClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            clipboard?.setPrimaryClip(ClipData.newPlainText(label, value))
            CairnFeedback.show(this, "已复制$label")
            true
        }
        container.addView(row)
    }

    override fun finish() {
        super.finish()
        CairnMotion.finishSlidePage(this)
    }

    override fun onDestroy() {
        CairnTheme.removeListener(themeListener)
        super.onDestroy()
    }

    companion object {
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
