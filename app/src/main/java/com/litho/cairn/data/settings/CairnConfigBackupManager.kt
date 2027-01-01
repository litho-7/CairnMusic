package com.litho.cairn.data.settings

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import com.litho.cairn.BuildConfig
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.data.local.ScanPreferences
import com.litho.cairn.flavor.PluginBackupEntry
import com.litho.cairn.player.AudioEffectsConfig
import com.litho.cairn.player.EqPreset
import com.litho.cairn.player.LoudnessTarget
import com.litho.cairn.player.LyricAlignment
import com.litho.cairn.player.LyricFontSize
import com.litho.cairn.player.PlayMode
import com.litho.cairn.player.ShufflePreference
import com.litho.cairn.player.WaveformDisplayMode
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnTypography
import com.litho.cairn.ui.me.MeFragment
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

data class CairnConfigSnapshot(
    val formatVersion: Int = CURRENT_FORMAT_VERSION,
    val edition: String = "",
    val exportedAt: String = "",
    val nightMode: Int? = null,
    val themeSource: Int? = null,
    val customSeed: Int? = null,
    val coverThemeEnabled: Boolean? = null,
    val fontMode: Int? = null,
    val dynamicBackground: Boolean? = null,
    val waveformDisplayMode: String? = null,
    val showTranslation: Boolean? = null,
    val lyricFontSize: String? = null,
    val lyricAlignment: String? = null,
    val pullToDismissEnabled: Boolean? = null,
    val tapLyricToSeek: Boolean? = null,
    val lyricDepth: Boolean? = null,
    val lyricKaraokeLift: Boolean? = null,
    val lyricVerbatimGradient: Boolean? = null,
    val lyricsCompactControls: Boolean? = null,
    val lyricOffsetMs: Long? = null,
    val playMode: String? = null,
    val shuffleFamiliarity: Float? = null,
    val shuffleSimilarity: Float? = null,
    val statusBarLyricEnabled: Boolean? = null,
    val audioVolumePercent: Int? = null,
    val audioLoudnessEnabled: Boolean? = null,
    val audioLoudnessTargetLufs: Float? = null,
    val audioEqEnabled: Boolean? = null,
    val audioEqPresetId: String? = null,
    val audioEqBands: List<Float>? = null,
    val audioEqCustomPresetsJson: String? = null,
    val scanMinDurationSec: Int? = null,
    val scanExcludedFolders: List<String>? = null,
    val scanExcludedKeywords: List<String>? = null,
    val onlinePreferredQuality: String? = null,
    val onlineMetadataServicesJson: String? = null,
    val onlineSourceHubJson: String? = null
) {
    companion object {
        const val APP_SIGNATURE = "Cairn"
        const val CURRENT_FORMAT_VERSION = 2
    }
}

enum class BackupSection(val isOnlineOnly: Boolean) {
    APPEARANCE(isOnlineOnly = false),
    PLAYBACK_AND_LYRICS(isOnlineOnly = false),
    SCAN_RULES(isOnlineOnly = false),
    FAVORITES_AND_PLAYLISTS(isOnlineOnly = false),
    PLAY_STATS(isOnlineOnly = false),
    ONLINE_SOURCES(isOnlineOnly = true),
    SOURCE_HUB(isOnlineOnly = true),
    METADATA_SERVICES(isOnlineOnly = true);

    companion object {
        fun allFor(onlineEnabled: Boolean): Set<BackupSection> =
            entries.filter { onlineEnabled || !it.isOnlineOnly }.toSet()
    }
}

data class BackupSectionPreview(
    val section: BackupSection,
    val title: String,
    val summary: String,
    val hasData: Boolean,
    val availableInCurrentEdition: Boolean
)

data class ConfigBackupBundle(
    val snapshot: CairnConfigSnapshot,
    val plugins: List<PluginBackupEntry> = emptyList(),
    val userData: UserDataBackup? = null
)

data class ConfigImportResult(
    val appliedSections: List<String>,
    val skippedOnlineSection: Boolean = false,
    val importedPluginCount: Int = 0
)

/**
 * Dependency-free JSON serializer, parser, and applier for exporting/importing Cairn settings.
 * Works identically on Android runtime and pure JVM unit tests.
 */
object CairnConfigBackupManager {

    private const val ZIP_ENTRY_CONFIG = "config.json"
    private const val ZIP_ENTRY_USER_DATA = "user_data.json"
    private const val ZIP_ENTRY_PLUGIN_MANIFEST = "plugins/manifest.json"
    private const val ZIP_PLUGIN_PREFIX = "plugins/"
    private const val MAX_ZIP_ENTRY_BYTES = 2 * 1024 * 1024
    private const val MAX_ZIP_TOTAL_BYTES = 12 * 1024 * 1024
    private const val MAX_PLUGIN_ENTRIES = 64

    fun buildExportFileName(now: Date = Date()): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(now)
        return "CairnConfig_$stamp.zip"
    }

    fun captureSnapshot(context: Context, locator: CairnServiceLocator): CairnConfigSnapshot {
        val prefs = context.getSharedPreferences(MeFragment.PREFS_NAME, Context.MODE_PRIVATE)
        val nightMode = prefs.getInt(MeFragment.KEY_THEME_MODE, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        val playerPrefs = locator.playerPreferences
        val audioCfg = locator.audioEffectsPreferences.config.value
        val scanCfg = locator.scanPreferences.config.value
        val onlineEngine = locator.flavorCapabilities.onlineSourceEngine
        val isOnlineEnabled = locator.flavorCapabilities.isOnlineEnabled
        return CairnConfigSnapshot(
            formatVersion = CairnConfigSnapshot.CURRENT_FORMAT_VERSION,
            edition = if (BuildConfig.IS_FULL) "full" else "store",
            exportedAt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US).format(Date()),
            nightMode = nightMode,
            themeSource = CairnTheme.source.code,
            customSeed = CairnTheme.customSeed,
            coverThemeEnabled = CairnTheme.coverEnabled,
            fontMode = CairnTypography.mode.code,
            dynamicBackground = playerPrefs.dynamicBackground.value,
            waveformDisplayMode = playerPrefs.waveformDisplayMode.value.name,
            showTranslation = playerPrefs.showTranslation.value,
            lyricFontSize = playerPrefs.lyricFontSize.value.name,
            lyricAlignment = playerPrefs.lyricAlignment.value.name,
            pullToDismissEnabled = playerPrefs.pullToDismissEnabled.value,
            tapLyricToSeek = playerPrefs.tapLyricToSeek.value,
            lyricDepth = playerPrefs.lyricDepth.value,
            lyricKaraokeLift = playerPrefs.lyricKaraokeLift.value,
            lyricVerbatimGradient = playerPrefs.lyricVerbatimGradient.value,
            lyricsCompactControls = playerPrefs.lyricsCompactControls.value,
            lyricOffsetMs = playerPrefs.lyricOffsetMs.value,
            playMode = playerPrefs.playMode.value.name,
            shuffleFamiliarity = playerPrefs.shufflePreference.value.familiarity,
            shuffleSimilarity = playerPrefs.shufflePreference.value.similarity,
            statusBarLyricEnabled = locator.statusBarLyricController.isEnabled,
            audioVolumePercent = audioCfg.musicVolumePercent,
            audioLoudnessEnabled = audioCfg.loudnessEnabled,
            audioLoudnessTargetLufs = audioCfg.loudnessTargetLufs,
            audioEqEnabled = audioCfg.equalizerEnabled,
            audioEqPresetId = audioCfg.eqPresetId,
            audioEqBands = audioCfg.normalizedBands,
            audioEqCustomPresetsJson = locator.audioEffectsPreferences.exportCustomPresetsJson(),
            scanMinDurationSec = scanCfg.minDurationSec,
            scanExcludedFolders = scanCfg.excludedFolders.sortedWith { a, b -> a.compareTo(b, ignoreCase = true) },
            scanExcludedKeywords = scanCfg.excludedKeywords.sortedWith { a, b -> a.compareTo(b, ignoreCase = true) },
            onlinePreferredQuality = if (isOnlineEnabled) onlineEngine.getPreferredQuality() else null,
            onlineMetadataServicesJson = if (isOnlineEnabled) onlineEngine.exportMetadataServicesJson() else null,
            onlineSourceHubJson = if (isOnlineEnabled) onlineEngine.exportSourceHubBackupJson() else null
        )
    }

    internal fun parseJsonObject(jsonText: String): Map<String, Any?>? =
        SimpleJsonParser(jsonText).parseRootObject()

    suspend fun captureBundle(context: Context, locator: CairnServiceLocator): ConfigBackupBundle {
        val snapshot = captureSnapshot(context, locator)
        val plugins = if (locator.flavorCapabilities.isOnlineEnabled) {
            locator.flavorCapabilities.onlineSourceEngine.exportInstalledPluginsBackup()
        } else {
            emptyList()
        }
        val userData = locator.repository.exportUserDataBackup().takeIf { !it.isEmpty }
        return ConfigBackupBundle(snapshot = snapshot, plugins = plugins, userData = userData)
    }

    fun exportToJson(context: Context, locator: CairnServiceLocator): String {
        return encodeSnapshot(captureSnapshot(context, locator))
    }

    suspend fun exportToZipBytes(
        context: Context,
        locator: CairnServiceLocator,
        selectedSections: Set<BackupSection> = BackupSection.allFor(locator.flavorCapabilities.isOnlineEnabled)
    ): ByteArray {
        val fullBundle = captureBundle(context, locator)
        val filtered = filterBundle(fullBundle, selectedSections)
        return encodeZipBundle(filtered)
    }

    fun inspectBundle(
        bundle: ConfigBackupBundle,
        onlineEnabled: Boolean
    ): List<BackupSectionPreview> {
        val s = bundle.snapshot
        val userData = bundle.userData
        val previews = ArrayList<BackupSectionPreview>(BackupSection.entries.size)

        val hasAppearance = s.nightMode != null ||
            s.themeSource != null ||
            s.customSeed != null ||
            s.coverThemeEnabled != null ||
            s.fontMode != null
        previews.add(
            BackupSectionPreview(
                section = BackupSection.APPEARANCE,
                title = "外观与主题",
                summary = if (hasAppearance) describeAppearance(s) else "无",
                hasData = hasAppearance,
                availableInCurrentEdition = true
            )
        )

        val hasPlayback = s.dynamicBackground != null ||
            s.waveformDisplayMode != null ||
            s.showTranslation != null ||
            s.lyricFontSize != null ||
            s.lyricAlignment != null ||
            s.pullToDismissEnabled != null ||
            s.tapLyricToSeek != null ||
            s.lyricDepth != null ||
            s.lyricKaraokeLift != null ||
            s.lyricVerbatimGradient != null ||
            s.lyricsCompactControls != null ||
            s.lyricOffsetMs != null ||
            s.playMode != null ||
            s.shuffleFamiliarity != null ||
            s.shuffleSimilarity != null ||
            s.statusBarLyricEnabled != null ||
            s.audioVolumePercent != null ||
            s.audioLoudnessEnabled != null ||
            s.audioEqEnabled != null ||
            !s.audioEqCustomPresetsJson.isNullOrBlank()
        previews.add(
            BackupSectionPreview(
                section = BackupSection.PLAYBACK_AND_LYRICS,
                title = "播放页、歌词与音效",
                summary = if (hasPlayback) "播放模式、背景、歌词与音效" else "无",
                hasData = hasPlayback,
                availableInCurrentEdition = true
            )
        )

        val hasScan = s.scanMinDurationSec != null ||
            s.scanExcludedFolders != null ||
            s.scanExcludedKeywords != null
        previews.add(
            BackupSectionPreview(
                section = BackupSection.SCAN_RULES,
                title = "扫描规则",
                summary = if (hasScan) describeScanRules(s) else "无",
                hasData = hasScan,
                availableInCurrentEdition = true
            )
        )

        val favTrackCount = userData?.playlists
            ?.filter { it.isSystemFavorites }
            ?.sumOf { it.entries.size }
            ?: 0
        val customPlaylists = userData?.playlists?.filterNot { it.isSystemFavorites }.orEmpty()
        val customTrackCount = customPlaylists.sumOf { it.entries.size }
        val linkCount = userData?.localOnlineLinks?.size ?: 0
        val hasPlaylistsOrLinks = favTrackCount > 0 || customPlaylists.isNotEmpty() || linkCount > 0
        val playlistSummary = if (hasPlaylistsOrLinks) {
            buildList {
                if (favTrackCount > 0) add("收藏 $favTrackCount 首")
                if (customPlaylists.isNotEmpty()) add("${customPlaylists.size} 个歌单（$customTrackCount 首）")
                if (linkCount > 0) add("$linkCount 条挂接")
            }.joinToString(" · ")
        } else {
            "暂无"
        }
        previews.add(
            BackupSectionPreview(
                section = BackupSection.FAVORITES_AND_PLAYLISTS,
                title = "收藏与歌单",
                summary = playlistSummary,
                hasData = hasPlaylistsOrLinks,
                availableInCurrentEdition = true
            )
        )

        val statCount = userData?.playStats?.size ?: 0
        val appOpens = userData?.appUsage?.appOpenCount ?: 0
        val hasPlayStats = statCount > 0 || userData?.hasAppUsage == true
        val statsSummary = if (hasPlayStats) {
            buildList {
                if (appOpens > 0) add("打开 $appOpens 次")
                if (statCount > 0) add("$statCount 首记录")
            }.joinToString(" · ").ifEmpty { "已记录" }
        } else {
            "暂无"
        }
        previews.add(
            BackupSectionPreview(
                section = BackupSection.PLAY_STATS,
                title = "听歌统计",
                summary = statsSummary,
                hasData = hasPlayStats,
                availableInCurrentEdition = true
            )
        )

        val pluginCount = bundle.plugins.size
        val quality = s.onlinePreferredQuality?.takeIf { it.isNotBlank() }
        val hasOnlineSources = pluginCount > 0 || quality != null
        val onlineSourceSummary = if (hasOnlineSources) {
            buildList {
                if (pluginCount > 0) add("$pluginCount 个插件")
                if (quality != null) add(formatQualityName(quality))
            }.joinToString(" · ")
        } else {
            "暂无"
        }
        previews.add(
            BackupSectionPreview(
                section = BackupSection.ONLINE_SOURCES,
                title = "在线音源与音质",
                summary = onlineSourceSummary,
                hasData = hasOnlineSources,
                availableInCurrentEdition = onlineEnabled
            )
        )

        val hubRaw = s.onlineSourceHubJson?.takeIf { it.isNotBlank() }
        val hubRepoCount = hubRaw?.let { raw ->
            runCatching { (parseJsonObject(raw)?.get("repos") as? List<*>)?.size }.getOrNull()
        }
        val hasSourceHub = hubRaw != null && (hubRepoCount == null || hubRepoCount > 0)
        val hubSummary = when {
            hubRepoCount != null && hubRepoCount > 0 -> "$hubRepoCount 个仓库"
            hasSourceHub -> "已配置"
            else -> "暂无"
        }
        previews.add(
            BackupSectionPreview(
                section = BackupSection.SOURCE_HUB,
                title = "汇总仓库",
                summary = hubSummary,
                hasData = hasSourceHub,
                availableInCurrentEdition = onlineEnabled
            )
        )

        val metaRaw = s.onlineMetadataServicesJson?.takeIf { it.isNotBlank() }
        val metaCount = metaRaw?.let { raw ->
            runCatching { SimpleJsonParser(raw).parseRootArray()?.size }.getOrNull()
        }
        val hasMeta = metaRaw != null && (metaCount == null || metaCount > 0)
        val metaSummary = when {
            metaCount != null && metaCount > 0 -> "$metaCount 个服务"
            hasMeta -> "已配置"
            else -> "暂无"
        }
        previews.add(
            BackupSectionPreview(
                section = BackupSection.METADATA_SERVICES,
                title = "元数据服务",
                summary = metaSummary,
                hasData = hasMeta,
                availableInCurrentEdition = onlineEnabled
            )
        )

        return previews
    }

    fun filterBundle(
        bundle: ConfigBackupBundle,
        selectedSections: Set<BackupSection>
    ): ConfigBackupBundle {
        val keepAppearance = BackupSection.APPEARANCE in selectedSections
        val keepPlayback = BackupSection.PLAYBACK_AND_LYRICS in selectedSections
        val keepScan = BackupSection.SCAN_RULES in selectedSections
        val keepPlaylists = BackupSection.FAVORITES_AND_PLAYLISTS in selectedSections
        val keepStats = BackupSection.PLAY_STATS in selectedSections
        val keepOnlineSources = BackupSection.ONLINE_SOURCES in selectedSections
        val keepSourceHub = BackupSection.SOURCE_HUB in selectedSections
        val keepMetadata = BackupSection.METADATA_SERVICES in selectedSections

        val src = bundle.snapshot
        val filteredSnapshot = CairnConfigSnapshot(
            formatVersion = src.formatVersion,
            edition = src.edition,
            exportedAt = src.exportedAt,
            nightMode = if (keepAppearance) src.nightMode else null,
            themeSource = if (keepAppearance) src.themeSource else null,
            customSeed = if (keepAppearance) src.customSeed else null,
            coverThemeEnabled = if (keepAppearance) src.coverThemeEnabled else null,
            fontMode = if (keepAppearance) src.fontMode else null,
            dynamicBackground = if (keepPlayback) src.dynamicBackground else null,
            waveformDisplayMode = if (keepPlayback) src.waveformDisplayMode else null,
            showTranslation = if (keepPlayback) src.showTranslation else null,
            lyricFontSize = if (keepPlayback) src.lyricFontSize else null,
            lyricAlignment = if (keepPlayback) src.lyricAlignment else null,
            pullToDismissEnabled = if (keepPlayback) src.pullToDismissEnabled else null,
            tapLyricToSeek = if (keepPlayback) src.tapLyricToSeek else null,
            lyricDepth = if (keepPlayback) src.lyricDepth else null,
            lyricKaraokeLift = if (keepPlayback) src.lyricKaraokeLift else null,
            lyricVerbatimGradient = if (keepPlayback) src.lyricVerbatimGradient else null,
            lyricsCompactControls = if (keepPlayback) src.lyricsCompactControls else null,
            lyricOffsetMs = if (keepPlayback) src.lyricOffsetMs else null,
            playMode = if (keepPlayback) src.playMode else null,
            shuffleFamiliarity = if (keepPlayback) src.shuffleFamiliarity else null,
            shuffleSimilarity = if (keepPlayback) src.shuffleSimilarity else null,
            statusBarLyricEnabled = if (keepPlayback) src.statusBarLyricEnabled else null,
            audioVolumePercent = if (keepPlayback) src.audioVolumePercent else null,
            audioLoudnessEnabled = if (keepPlayback) src.audioLoudnessEnabled else null,
            audioLoudnessTargetLufs = if (keepPlayback) src.audioLoudnessTargetLufs else null,
            audioEqEnabled = if (keepPlayback) src.audioEqEnabled else null,
            audioEqPresetId = if (keepPlayback) src.audioEqPresetId else null,
            audioEqBands = if (keepPlayback) src.audioEqBands else null,
            audioEqCustomPresetsJson = if (keepPlayback) src.audioEqCustomPresetsJson else null,
            scanMinDurationSec = if (keepScan) src.scanMinDurationSec else null,
            scanExcludedFolders = if (keepScan) src.scanExcludedFolders else null,
            scanExcludedKeywords = if (keepScan) src.scanExcludedKeywords else null,
            onlinePreferredQuality = if (keepOnlineSources) src.onlinePreferredQuality else null,
            onlineMetadataServicesJson = if (keepMetadata) src.onlineMetadataServicesJson else null,
            onlineSourceHubJson = if (keepSourceHub) src.onlineSourceHubJson else null
        )

        val filteredPlugins = if (keepOnlineSources) bundle.plugins else emptyList()

        val filteredUserData = bundle.userData?.let { u ->
            val playlists = if (keepPlaylists) u.playlists else emptyList()
            val links = if (keepPlaylists) u.localOnlineLinks else emptyList()
            val stats = if (keepStats) u.playStats else emptyList()
            val appUsage = if (keepStats) u.appUsage else null
            val referencedIds = if (keepPlaylists) {
                playlists.flatMapTo(HashSet()) { p -> p.entries.map { it.trackId } }
            } else {
                emptySet()
            }
            val tracks = if (referencedIds.isNotEmpty()) {
                u.tracks.filter { it.id in referencedIds }
            } else {
                emptyList()
            }
            UserDataBackup(
                formatVersion = u.formatVersion,
                playStats = stats,
                playlists = playlists,
                tracks = tracks,
                localOnlineLinks = links,
                appUsage = appUsage
            ).takeIf { !it.isEmpty }
        }

        return ConfigBackupBundle(
            snapshot = filteredSnapshot,
            plugins = filteredPlugins,
            userData = filteredUserData
        )
    }

    fun formatExportedAtDisplay(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.length >= 16 && trimmed[10] == 'T') {
            return "${trimmed.substring(0, 10)} ${trimmed.substring(11, 16)}"
        }
        return trimmed
    }

    private fun describeAppearance(s: CairnConfigSnapshot): String {
        val parts = ArrayList<String>(2)
        when (s.nightMode) {
            AppCompatDelegate.MODE_NIGHT_NO -> parts.add("浅色")
            AppCompatDelegate.MODE_NIGHT_YES -> parts.add("深色")
            AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM -> parts.add("跟随系统")
        }
        val colorPart = when {
            s.coverThemeEnabled == true -> "封面取色"
            s.themeSource == CairnTheme.Source.SYSTEM.code -> "系统色"
            s.themeSource == CairnTheme.Source.NEW_YEAR.code -> "新年朱红"
            s.themeSource == CairnTheme.Source.MID_AUTUMN.code -> "中秋桂金"
            s.themeSource == CairnTheme.Source.CUSTOM.code -> "自定义色"
            s.themeSource == CairnTheme.Source.BRAND.code -> "默认色"
            else -> null
        }
        if (colorPart != null) parts.add(colorPart)
        when (s.fontMode) {
            CairnTypography.FontMode.EDITORIAL.code -> parts.add("思源混排")
            CairnTypography.FontMode.SYSTEM.code -> parts.add("系统字体")
        }
        return if (parts.isEmpty()) "明暗与配色" else parts.joinToString(" · ")
    }

    private fun describeScanRules(s: CairnConfigSnapshot): String {
        val parts = ArrayList<String>(3)
        s.scanMinDurationSec?.let { sec ->
            parts.add(if (sec <= 0) "不限时长" else "<${sec}秒")
        }
        val folderCount = s.scanExcludedFolders?.size ?: 0
        if (folderCount > 0) parts.add("$folderCount 个排除目录")
        val keywordCount = s.scanExcludedKeywords?.size ?: 0
        if (keywordCount > 0) parts.add("$keywordCount 个排除词")
        return if (parts.isEmpty()) "已配置" else parts.joinToString(" · ")
    }

    private fun formatQualityName(code: String): String = when (code.lowercase(Locale.ROOT)) {
        "low", "128k" -> "流畅音质"
        "standard", "192k" -> "标准音质"
        "high", "320k" -> "高品音质"
        "super", "flac", "lossless" -> "无损音质"
        else -> code
    }

    fun encodeZipBundle(bundle: ConfigBackupBundle): ByteArray {
        val out = ByteArrayOutputStream(4096)
        ZipOutputStream(out).use { zos ->
            val configBytes = encodeSnapshot(bundle.snapshot).toByteArray(Charsets.UTF_8)
            zos.putNextEntry(ZipEntry(ZIP_ENTRY_CONFIG))
            zos.write(configBytes)
            zos.closeEntry()

            bundle.userData?.takeIf { !it.isEmpty }?.let { userData ->
                val userDataBytes = UserDataBackupCodec.encode(userData).toByteArray(Charsets.UTF_8)
                if (userDataBytes.size <= MAX_ZIP_ENTRY_BYTES) {
                    zos.putNextEntry(ZipEntry(ZIP_ENTRY_USER_DATA))
                    zos.write(userDataBytes)
                    zos.closeEntry()
                }
            }

            if (bundle.plugins.isNotEmpty()) {
                val manifestEntries = ArrayList<String>(bundle.plugins.size)
                val usedNames = HashSet<String>()
                for ((index, plugin) in bundle.plugins.take(MAX_PLUGIN_ENTRIES).withIndex()) {
                    if (plugin.scriptBytes.isEmpty() || plugin.scriptBytes.size > MAX_ZIP_ENTRY_BYTES) continue
                    var safeName = sanitizePluginFileName(plugin.fileName, fallback = "plugin_$index.js")
                    while (!usedNames.add(safeName.lowercase(Locale.ROOT))) {
                        safeName = "${index}_$safeName"
                    }
                    zos.putNextEntry(ZipEntry("$ZIP_PLUGIN_PREFIX$safeName"))
                    zos.write(plugin.scriptBytes)
                    zos.closeEntry()

                    val fields = listOfNotNull(
                        "    \"id\": ${quote(plugin.id)}",
                        "    \"fileName\": ${quote(safeName)}",
                        "    \"enabled\": ${plugin.enabled}",
                        "    \"priority\": ${plugin.priority}",
                        plugin.sourceUrl?.takeIf { it.isNotBlank() }?.let { "    \"sourceUrl\": ${quote(it)}" }
                    )
                    manifestEntries.add("  {\n${fields.joinToString(",\n")}\n  }")
                }
                if (manifestEntries.isNotEmpty()) {
                    val manifestJson = "[\n${manifestEntries.joinToString(",\n")}\n]\n"
                    zos.putNextEntry(ZipEntry(ZIP_ENTRY_PLUGIN_MANIFEST))
                    zos.write(manifestJson.toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
            }
        }
        return out.toByteArray()
    }

    fun decodeBackupBytes(bytes: ByteArray): Result<ConfigBackupBundle> = runCatching {
        if (isZipMagic(bytes)) {
            decodeZipBundle(bytes).getOrThrow()
        } else {
            val snapshot = decodeSnapshot(String(bytes, Charsets.UTF_8)).getOrThrow()
            ConfigBackupBundle(snapshot = snapshot, plugins = emptyList())
        }
    }

    fun decodeZipBundle(zipBytes: ByteArray): Result<ConfigBackupBundle> = runCatching {
        var configJson: String? = null
        var userDataJson: String? = null
        var manifestJson: String? = null
        val scriptFiles = LinkedHashMap<String, ByteArray>()
        var totalBytes = 0L

        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (entry.isDirectory) {
                    zis.closeEntry()
                    continue
                }
                val name = entry.name.replace('\\', '/')
                if (name.startsWith("/") || name.contains("..")) {
                    throw IllegalArgumentException("备份压缩包包含非法路径：$name")
                }
                val entryBytes = readBoundedEntry(zis, MAX_ZIP_ENTRY_BYTES)
                totalBytes += entryBytes.size
                if (totalBytes > MAX_ZIP_TOTAL_BYTES) {
                    throw IllegalArgumentException("备份压缩包解压后体积超过上限")
                }
                when {
                    name == ZIP_ENTRY_CONFIG -> configJson = String(entryBytes, Charsets.UTF_8)
                    name == ZIP_ENTRY_USER_DATA -> userDataJson = String(entryBytes, Charsets.UTF_8)
                    name == ZIP_ENTRY_PLUGIN_MANIFEST -> manifestJson = String(entryBytes, Charsets.UTF_8)
                    name.startsWith(ZIP_PLUGIN_PREFIX) &&
                        name.endsWith(".js", ignoreCase = true) &&
                        scriptFiles.size < MAX_PLUGIN_ENTRIES -> {
                        val fileName = name.removePrefix(ZIP_PLUGIN_PREFIX)
                        if (!fileName.contains('/')) {
                            scriptFiles[fileName] = entryBytes
                        }
                    }
                }
                zis.closeEntry()
            }
        }

        val snapshot = decodeSnapshot(
            configJson ?: throw IllegalArgumentException("备份压缩包中缺少 config.json")
        ).getOrThrow()

        val plugins = ArrayList<PluginBackupEntry>()
        val manifestItems = manifestJson?.let { raw ->
            runCatching { SimpleJsonParser(raw).parseRootArray() }.getOrNull()
        }
        val matchedFiles = HashSet<String>()
        if (manifestItems != null) {
            for (item in manifestItems) {
                val map = item as? Map<*, *> ?: continue
                val fileName = (map["fileName"] as? String)?.trim().orEmpty()
                val bytes = scriptFiles[fileName] ?: continue
                matchedFiles.add(fileName)
                plugins.add(
                    PluginBackupEntry(
                        id = (map["id"] as? String)?.takeIf { it.isNotBlank() }
                            ?: fileName.removeSuffix(".js"),
                        fileName = fileName,
                        scriptBytes = bytes,
                        enabled = map.boolValue("enabled") ?: true,
                        priority = map.intValue("priority") ?: plugins.size,
                        sourceUrl = (map["sourceUrl"] as? String)?.takeIf { it.isNotBlank() }
                    )
                )
            }
        }
        for ((fileName, bytes) in scriptFiles) {
            if (fileName in matchedFiles) continue
            plugins.add(
                PluginBackupEntry(
                    id = fileName.removeSuffix(".js"),
                    fileName = fileName,
                    scriptBytes = bytes,
                    enabled = true,
                    priority = plugins.size
                )
            )
        }
        val userData = userDataJson?.let { raw ->
            UserDataBackupCodec.decode(raw).getOrNull()
        }
        ConfigBackupBundle(snapshot = snapshot, plugins = plugins, userData = userData)
    }

    suspend fun applyBundle(
        context: Context,
        locator: CairnServiceLocator,
        bundle: ConfigBackupBundle,
        selectedSections: Set<BackupSection> = BackupSection.entries.toSet()
    ): ConfigImportResult {
        val filtered = filterBundle(bundle, selectedSections)
        val base = applySnapshot(context, locator, filtered.snapshot)
        val sections = base.appliedSections.toMutableList()
        var skippedOnline = base.skippedOnlineSection
        var importedCount = 0

        filtered.userData?.takeIf { !it.isEmpty }?.let { userData ->
            locator.repository.importUserDataBackup(userData)
            val hasPlaylists = userData.playlists.any { it.entries.isNotEmpty() || !it.isSystemFavorites } ||
                userData.localOnlineLinks.isNotEmpty()
            val hasStats = userData.playStats.isNotEmpty()
            if (hasPlaylists) sections.add("收藏与歌单")
            if (hasStats) sections.add("听歌统计")
            if (!hasPlaylists && !hasStats) sections.add("听歌数据与歌单")
        }

        if (filtered.plugins.isNotEmpty()) {
            if (!locator.flavorCapabilities.isOnlineEnabled) {
                skippedOnline = true
            } else {
                importedCount = locator.flavorCapabilities.onlineSourceEngine.importInstalledPluginsBackup(filtered.plugins)
                if (importedCount > 0 && "音源插件" !in sections) {
                    sections.add("音源插件($importedCount)")
                }
            }
        }
        return base.copy(
            appliedSections = sections,
            skippedOnlineSection = skippedOnline,
            importedPluginCount = importedCount
        )
    }

    fun applySnapshot(
        context: Context,
        locator: CairnServiceLocator,
        snapshot: CairnConfigSnapshot
    ): ConfigImportResult {
        val applied = ArrayList<String>(5)

        // 1. Appearance & theme
        var appearanceApplied = false
        snapshot.nightMode?.let { rawMode ->
            val mode = when (rawMode) {
                AppCompatDelegate.MODE_NIGHT_NO,
                AppCompatDelegate.MODE_NIGHT_YES,
                AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM -> rawMode
                else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            }
            val prefs = context.getSharedPreferences(MeFragment.PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putInt(MeFragment.KEY_THEME_MODE, mode).apply()
            AppCompatDelegate.setDefaultNightMode(mode)
            appearanceApplied = true
        }
        snapshot.customSeed?.let { seed ->
            CairnTheme.setCustomSeed(null, 0f, 0f, seed)
            appearanceApplied = true
        }
        if (snapshot.themeSource != null || snapshot.coverThemeEnabled != null) {
            val targetSource = snapshot.themeSource?.let(CairnTheme.Source::fromCode) ?: CairnTheme.source
            val targetCover = snapshot.coverThemeEnabled ?: CairnTheme.coverEnabled
            CairnTheme.setThemeColorMode(null, 0f, 0f, targetSource, targetCover)
            appearanceApplied = true
        }
        snapshot.fontMode?.let { modeCode ->
            CairnTypography.setMode(context, CairnTypography.FontMode.fromCode(modeCode))
            appearanceApplied = true
        }
        if (appearanceApplied) applied.add("外观与主题")

        // 2. Player & lyrics preferences
        val playerPrefs = locator.playerPreferences
        var playerApplied = false
        snapshot.dynamicBackground?.let { playerPrefs.setDynamicBackground(it); playerApplied = true }
        snapshot.waveformDisplayMode?.let { name ->
            WaveformDisplayMode.fromName(name)?.let { playerPrefs.setWaveformDisplayMode(it); playerApplied = true }
        }
        snapshot.showTranslation?.let { playerPrefs.setShowTranslation(it); playerApplied = true }
        snapshot.lyricFontSize?.let { name ->
            LyricFontSize.entries.firstOrNull { it.name == name }?.let {
                playerPrefs.setLyricFontSize(it); playerApplied = true
            }
        }
        snapshot.lyricAlignment?.let { name ->
            LyricAlignment.entries.firstOrNull { it.name == name }?.let {
                playerPrefs.setLyricAlignment(it); playerApplied = true
            }
        }
        snapshot.pullToDismissEnabled?.let { playerPrefs.setPullToDismissEnabled(it); playerApplied = true }
        snapshot.tapLyricToSeek?.let { playerPrefs.setTapLyricToSeek(it); playerApplied = true }
        snapshot.lyricDepth?.let { playerPrefs.setLyricDepth(it); playerApplied = true }
        snapshot.lyricKaraokeLift?.let { playerPrefs.setLyricKaraokeLift(it); playerApplied = true }
        snapshot.lyricVerbatimGradient?.let { playerPrefs.setLyricVerbatimGradient(it); playerApplied = true }
        snapshot.lyricsCompactControls?.let { playerPrefs.setLyricsCompactControls(it); playerApplied = true }
        snapshot.lyricOffsetMs?.let { playerPrefs.setLyricOffsetMs(it); playerApplied = true }
        snapshot.playMode?.let { name ->
            PlayMode.entries.firstOrNull { it.name == name }?.let {
                playerPrefs.setPlayMode(it); playerApplied = true
            }
        }
        if (snapshot.shuffleFamiliarity != null || snapshot.shuffleSimilarity != null) {
            val prev = playerPrefs.shufflePreference.value
            playerPrefs.setShufflePreference(
                ShufflePreference(
                    familiarity = snapshot.shuffleFamiliarity ?: prev.familiarity,
                    similarity = snapshot.shuffleSimilarity ?: prev.similarity
                )
            )
            playerApplied = true
        }
        snapshot.statusBarLyricEnabled?.let {
            locator.statusBarLyricController.setEnabled(it)
            playerApplied = true
        }
        snapshot.audioEqCustomPresetsJson?.takeIf { it.isNotBlank() }?.let { raw ->
            locator.audioEffectsPreferences.importCustomPresetsJson(raw)
            playerApplied = true
        }
        if (snapshot.audioVolumePercent != null ||
            snapshot.audioLoudnessEnabled != null ||
            snapshot.audioLoudnessTargetLufs != null ||
            snapshot.audioEqEnabled != null ||
            snapshot.audioEqPresetId != null ||
            snapshot.audioEqBands != null
        ) {
            val prevAudio = locator.audioEffectsPreferences.config.value
            val restoredPreset = snapshot.audioEqPresetId?.let { id ->
                if (EqPreset.isCustomPresetId(id)) id else EqPreset.fromId(id).id
            } ?: prevAudio.eqPresetId
            val restoredBands = snapshot.audioEqBands
                ?.takeIf { it.size == AudioEffectsConfig.BAND_COUNT }
                ?: prevAudio.normalizedBands
            locator.audioEffectsPreferences.replaceConfig(
                AudioEffectsConfig(
                    musicVolumePercent = snapshot.audioVolumePercent ?: prevAudio.musicVolumePercent,
                    loudnessEnabled = snapshot.audioLoudnessEnabled ?: prevAudio.loudnessEnabled,
                    loudnessTargetLufs = snapshot.audioLoudnessTargetLufs
                        ?.let(LoudnessTarget::fromLufs)?.lufs ?: prevAudio.loudnessTargetLufs,
                    equalizerEnabled = snapshot.audioEqEnabled ?: prevAudio.equalizerEnabled,
                    eqPresetId = restoredPreset,
                    eqBandGainsDb = restoredBands
                )
            )
            playerApplied = true
        }
        if (playerApplied) applied.add("播放页与音效")

        // 3. Library scan rules
        val scanPrefs = locator.scanPreferences
        var scanApplied = false
        snapshot.scanMinDurationSec?.let {
            scanPrefs.setMinDurationSec(it.coerceIn(0, ScanPreferences.MAX_MIN_DURATION_SEC))
            scanApplied = true
        }
        snapshot.scanExcludedFolders?.let {
            scanPrefs.setExcludedFolders(it.toSet())
            scanApplied = true
        }
        snapshot.scanExcludedKeywords?.let {
            scanPrefs.setExcludedKeywords(it.toSet())
            scanApplied = true
        }
        if (scanApplied) applied.add("曲库扫描规则")

        // 4. Online settings (full flavor only)
        val hasQuality = !snapshot.onlinePreferredQuality.isNullOrBlank()
        val hasMetadata = !snapshot.onlineMetadataServicesJson.isNullOrBlank()
        val hasSourceHub = !snapshot.onlineSourceHubJson.isNullOrBlank()
        val hasOnlineFields = hasQuality || hasMetadata || hasSourceHub
        var skippedOnline = false
        if (hasOnlineFields) {
            if (locator.flavorCapabilities.isOnlineEnabled) {
                val engine = locator.flavorCapabilities.onlineSourceEngine
                snapshot.onlinePreferredQuality?.takeIf { it.isNotBlank() }?.let {
                    engine.setPreferredQuality(it)
                    applied.add("音质偏好")
                }
                snapshot.onlineSourceHubJson?.takeIf { it.isNotBlank() }?.let {
                    if (engine.importSourceHubBackupJson(it)) {
                        applied.add("音源汇总仓库")
                    }
                }
                snapshot.onlineMetadataServicesJson?.takeIf { it.isNotBlank() }?.let {
                    engine.importMetadataServicesJsonBackup(it)
                    applied.add("元数据服务")
                }
            } else {
                skippedOnline = true
            }
        }

        return ConfigImportResult(
            appliedSections = applied,
            skippedOnlineSection = skippedOnline
        )
    }

    fun encodeSnapshot(s: CairnConfigSnapshot): String = buildString(1024) {
        append("{\n")
        val blocks = ArrayList<String>(8)
        blocks.add("  \"app\": ${quote(CairnConfigSnapshot.APP_SIGNATURE)}")
        blocks.add("  \"formatVersion\": ${s.formatVersion}")
        blocks.add("  \"edition\": ${quote(s.edition)}")
        blocks.add("  \"exportedAt\": ${quote(s.exportedAt)}")

        val appEntries = listOfNotNull(
            s.nightMode?.let { "    \"nightMode\": $it" },
            s.themeSource?.let { "    \"themeSource\": $it" },
            s.customSeed?.let { "    \"customSeed\": $it" },
            s.coverThemeEnabled?.let { "    \"coverThemeEnabled\": $it" },
            s.fontMode?.let { "    \"fontMode\": $it" }
        )
        if (appEntries.isNotEmpty()) {
            blocks.add("  \"appearance\": {\n${appEntries.joinToString(",\n")}\n  }")
        }

        val playerEntries = listOfNotNull(
            s.dynamicBackground?.let { "    \"dynamicBackground\": $it" },
            s.waveformDisplayMode?.let { "    \"waveformDisplayMode\": ${quote(it)}" },
            s.showTranslation?.let { "    \"showTranslation\": $it" },
            s.lyricFontSize?.let { "    \"lyricFontSize\": ${quote(it)}" },
            s.lyricAlignment?.let { "    \"lyricAlignment\": ${quote(it)}" },
            s.pullToDismissEnabled?.let { "    \"pullToDismissEnabled\": $it" },
            s.tapLyricToSeek?.let { "    \"tapLyricToSeek\": $it" },
            s.lyricDepth?.let { "    \"lyricDepth\": $it" },
            s.lyricKaraokeLift?.let { "    \"lyricKaraokeLift\": $it" },
            s.lyricVerbatimGradient?.let { "    \"lyricVerbatimGradient\": $it" },
            s.lyricsCompactControls?.let { "    \"lyricsCompactControls\": $it" },
            s.lyricOffsetMs?.let { "    \"lyricOffsetMs\": $it" },
            s.playMode?.let { "    \"playMode\": ${quote(it)}" },
            s.shuffleFamiliarity?.let { "    \"shuffleFamiliarity\": $it" },
            s.shuffleSimilarity?.let { "    \"shuffleSimilarity\": $it" },
            s.statusBarLyricEnabled?.let { "    \"statusBarLyricEnabled\": $it" },
            s.audioVolumePercent?.let { "    \"audioVolumePercent\": $it" },
            s.audioLoudnessEnabled?.let { "    \"audioLoudnessEnabled\": $it" },
            s.audioLoudnessTargetLufs?.let { "    \"audioLoudnessTargetLufs\": $it" },
            s.audioEqEnabled?.let { "    \"audioEqEnabled\": $it" },
            s.audioEqPresetId?.let { "    \"audioEqPresetId\": ${quote(it)}" },
            s.audioEqBands?.let { list ->
                "    \"audioEqBands\": [${list.joinToString(", ") { it.toString() }}]"
            },
            s.audioEqCustomPresetsJson?.let { "    \"audioEqCustomPresetsJson\": ${quote(it)}" }
        )
        if (playerEntries.isNotEmpty()) {
            blocks.add("  \"player\": {\n${playerEntries.joinToString(",\n")}\n  }")
        }

        val scanEntries = listOfNotNull(
            s.scanMinDurationSec?.let { "    \"minDurationSec\": $it" },
            s.scanExcludedFolders?.let { list ->
                "    \"excludedFolders\": [${list.joinToString(", ") { quote(it) }}]"
            },
            s.scanExcludedKeywords?.let { list ->
                "    \"excludedKeywords\": [${list.joinToString(", ") { quote(it) }}]"
            }
        )
        if (scanEntries.isNotEmpty()) {
            blocks.add("  \"libraryScan\": {\n${scanEntries.joinToString(",\n")}\n  }")
        }

        val onlineEntries = listOfNotNull(
            s.onlinePreferredQuality?.let { "    \"preferredQuality\": ${quote(it)}" },
            s.onlineMetadataServicesJson?.let { "    \"metadataServicesJson\": ${quote(it)}" },
            s.onlineSourceHubJson?.let { "    \"sourceHubJson\": ${quote(it)}" }
        )
        if (onlineEntries.isNotEmpty()) {
            blocks.add("  \"online\": {\n${onlineEntries.joinToString(",\n")}\n  }")
        }

        append(blocks.joinToString(",\n"))
        append("\n}\n")
    }

    fun decodeSnapshot(jsonText: String): Result<CairnConfigSnapshot> = runCatching {
        val root = SimpleJsonParser(jsonText).parseRootObject()
            ?: throw IllegalArgumentException("配置文件格式不正确，无法解析 JSON")
        val app = root["app"] as? String
        if (!app.isNullOrBlank() && !app.equals(CairnConfigSnapshot.APP_SIGNATURE, ignoreCase = true)) {
            throw IllegalArgumentException("不是 Cairn 导出的配置文件")
        }
        val appearance = root["appearance"] as? Map<*, *>
        val player = root["player"] as? Map<*, *>
        val scan = root["libraryScan"] as? Map<*, *>
        val online = root["online"] as? Map<*, *>

        CairnConfigSnapshot(
            formatVersion = root.intValue("formatVersion") ?: CairnConfigSnapshot.CURRENT_FORMAT_VERSION,
            edition = (root["edition"] as? String).orEmpty(),
            exportedAt = (root["exportedAt"] as? String).orEmpty(),
            nightMode = appearance?.intValue("nightMode"),
            themeSource = appearance?.intValue("themeSource"),
            customSeed = appearance?.intValue("customSeed"),
            coverThemeEnabled = appearance?.boolValue("coverThemeEnabled"),
            fontMode = appearance?.intValue("fontMode"),
            dynamicBackground = player?.boolValue("dynamicBackground"),
            waveformDisplayMode = player?.get("waveformDisplayMode") as? String,
            showTranslation = player?.boolValue("showTranslation"),
            lyricFontSize = player?.get("lyricFontSize") as? String,
            lyricAlignment = player?.get("lyricAlignment") as? String,
            pullToDismissEnabled = player?.boolValue("pullToDismissEnabled"),
            tapLyricToSeek = player?.boolValue("tapLyricToSeek"),
            lyricDepth = player?.boolValue("lyricDepth"),
            lyricKaraokeLift = player?.boolValue("lyricKaraokeLift"),
            lyricVerbatimGradient = player?.boolValue("lyricVerbatimGradient"),
            lyricsCompactControls = player?.boolValue("lyricsCompactControls"),
            lyricOffsetMs = player?.longValue("lyricOffsetMs"),
            playMode = player?.get("playMode") as? String,
            shuffleFamiliarity = player?.floatValue("shuffleFamiliarity"),
            shuffleSimilarity = player?.floatValue("shuffleSimilarity"),
            statusBarLyricEnabled = player?.boolValue("statusBarLyricEnabled"),
            audioVolumePercent = player?.intValue("audioVolumePercent"),
            audioLoudnessEnabled = player?.boolValue("audioLoudnessEnabled"),
            audioLoudnessTargetLufs = player?.floatValue("audioLoudnessTargetLufs"),
            audioEqEnabled = player?.boolValue("audioEqEnabled"),
            audioEqPresetId = player?.get("audioEqPresetId") as? String,
            audioEqBands = player?.floatList("audioEqBands"),
            audioEqCustomPresetsJson = player?.get("audioEqCustomPresetsJson") as? String,
            scanMinDurationSec = scan?.intValue("minDurationSec"),
            scanExcludedFolders = scan?.stringList("excludedFolders"),
            scanExcludedKeywords = scan?.stringList("excludedKeywords"),
            onlinePreferredQuality = online?.get("preferredQuality") as? String,
            onlineMetadataServicesJson = online?.get("metadataServicesJson") as? String,
            onlineSourceHubJson = online?.get("sourceHubJson") as? String
        )
    }

    private fun isZipMagic(bytes: ByteArray): Boolean =
        bytes.size >= 4 &&
            bytes[0] == 0x50.toByte() &&
            bytes[1] == 0x4B.toByte() &&
            (bytes[2] == 0x03.toByte() || bytes[2] == 0x05.toByte() || bytes[2] == 0x07.toByte()) &&
            (bytes[3] == 0x04.toByte() || bytes[3] == 0x06.toByte() || bytes[3] == 0x08.toByte())

    private fun sanitizePluginFileName(raw: String, fallback: String): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\').trim()
        val cleaned = base.replace(Regex("""[^\w.\-]"""), "_").trimStart('.')
        val withExt = if (cleaned.endsWith(".js", ignoreCase = true)) cleaned else "$cleaned.js"
        return if (cleaned.isBlank() || withExt == ".js") fallback else withExt
    }

    private fun readBoundedEntry(zis: ZipInputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = zis.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) {
                throw IllegalArgumentException("备份压缩包单个文件超过上限")
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun Map<*, *>.intValue(key: String): Int? = when (val v = this[key]) {
        is Number -> v.toInt()
        is String -> v.trim().toIntOrNull()
        else -> null
    }

    private fun Map<*, *>.longValue(key: String): Long? = when (val v = this[key]) {
        is Number -> v.toLong()
        is String -> v.trim().toLongOrNull()
        else -> null
    }

    private fun Map<*, *>.floatValue(key: String): Float? = when (val v = this[key]) {
        is Number -> v.toFloat()
        is String -> v.trim().toFloatOrNull()
        else -> null
    }

    private fun Map<*, *>.boolValue(key: String): Boolean? = when (val v = this[key]) {
        is Boolean -> v
        is String -> when {
            v.equals("true", ignoreCase = true) -> true
            v.equals("false", ignoreCase = true) -> false
            else -> null
        }
        else -> null
    }

    private fun Map<*, *>.stringList(key: String): List<String>? {
        val raw = this[key] as? List<*> ?: return null
        return raw.mapNotNull { it as? String }
    }

    private fun Map<*, *>.floatList(key: String): List<Float>? {
        val raw = this[key] as? List<*> ?: return null
        return raw.mapNotNull { elem ->
            when (elem) {
                is Number -> elem.toFloat()
                is String -> elem.trim().toFloatOrNull()
                else -> null
            }
        }
    }

    private fun quote(value: String): String = buildString(value.length + 2) {
        append('"')
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) {
                    append(String.format(Locale.US, "\\u%04x", ch.code))
                } else {
                    append(ch)
                }
            }
        }
        append('"')
    }

    private class SimpleJsonParser(private val text: String) {
        private var pos = 0

        fun parseRootObject(): Map<String, Any?>? {
            skipWhitespace()
            if (pos >= text.length || text[pos] != '{') return null
            val obj = parseObject()
            skipWhitespace()
            if (pos != text.length) return null
            return obj
        }

        fun parseRootArray(): List<Any?>? {
            skipWhitespace()
            if (pos >= text.length || text[pos] != '[') return null
            val arr = parseArray()
            skipWhitespace()
            if (pos != text.length) return null
            return arr
        }

        private fun parseValue(): Any? {
            skipWhitespace()
            if (pos >= text.length) throw IllegalArgumentException("Unexpected end of JSON")
            return when (text[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> parseLiteral("true", true)
                'f' -> parseLiteral("false", false)
                'n' -> parseLiteral("null", null)
                '-', in '0'..'9' -> parseNumber()
                else -> throw IllegalArgumentException("Unexpected token at index $pos")
            }
        }

        private fun parseObject(): Map<String, Any?> {
            pos++ // '{'
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (pos < text.length && text[pos] == '}') {
                pos++
                return map
            }
            while (pos < text.length) {
                skipWhitespace()
                if (pos >= text.length || text[pos] != '"') {
                    throw IllegalArgumentException("Expected string key at index $pos")
                }
                val key = parseString()
                skipWhitespace()
                if (pos >= text.length || text[pos] != ':') {
                    throw IllegalArgumentException("Expected ':' at index $pos")
                }
                pos++
                val value = parseValue()
                map[key] = value
                skipWhitespace()
                when {
                    pos < text.length && text[pos] == ',' -> pos++
                    pos < text.length && text[pos] == '}' -> {
                        pos++
                        return map
                    }
                    else -> throw IllegalArgumentException("Expected ',' or '}' at index $pos")
                }
            }
            throw IllegalArgumentException("Unterminated object")
        }

        private fun parseArray(): List<Any?> {
            pos++ // '['
            val list = ArrayList<Any?>()
            skipWhitespace()
            if (pos < text.length && text[pos] == ']') {
                pos++
                return list
            }
            while (pos < text.length) {
                list.add(parseValue())
                skipWhitespace()
                when {
                    pos < text.length && text[pos] == ',' -> pos++
                    pos < text.length && text[pos] == ']' -> {
                        pos++
                        return list
                    }
                    else -> throw IllegalArgumentException("Expected ',' or ']' at index $pos")
                }
            }
            throw IllegalArgumentException("Unterminated array")
        }

        private fun parseString(): String {
            pos++ // '"'
            val sb = StringBuilder()
            while (pos < text.length) {
                val ch = text[pos++]
                if (ch == '"') return sb.toString()
                if (ch == '\\') {
                    if (pos >= text.length) throw IllegalArgumentException("Unterminated escape")
                    when (val esc = text[pos++]) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (pos + 4 > text.length) throw IllegalArgumentException("Invalid unicode escape")
                            val code = text.substring(pos, pos + 4).toInt(16)
                            sb.append(code.toChar())
                            pos += 4
                        }
                        else -> throw IllegalArgumentException("Invalid escape '\\$esc'")
                    }
                } else {
                    sb.append(ch)
                }
            }
            throw IllegalArgumentException("Unterminated string")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (text[pos] == '-') pos++
            while (pos < text.length && text[pos] in '0'..'9') pos++
            var isFloat = false
            if (pos < text.length && text[pos] == '.') {
                isFloat = true
                pos++
                while (pos < text.length && text[pos] in '0'..'9') pos++
            }
            if (pos < text.length && (text[pos] == 'e' || text[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < text.length && (text[pos] == '+' || text[pos] == '-')) pos++
                while (pos < text.length && text[pos] in '0'..'9') pos++
            }
            val raw = text.substring(start, pos)
            return if (isFloat) raw.toDouble() else raw.toLong()
        }

        private fun parseLiteral(literal: String, result: Any?): Any? {
            if (text.startsWith(literal, pos)) {
                pos += literal.length
                return result
            }
            throw IllegalArgumentException("Invalid literal at index $pos")
        }

        private fun skipWhitespace() {
            while (pos < text.length) {
                when (text[pos]) {
                    ' ', '\t', '\r', '\n' -> pos++
                    else -> return
                }
            }
        }
    }
}
