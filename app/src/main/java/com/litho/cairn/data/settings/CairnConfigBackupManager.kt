package com.litho.cairn.data.settings

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import com.litho.cairn.BuildConfig
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.data.local.ScanPreferences
import com.litho.cairn.flavor.PluginBackupEntry
import com.litho.cairn.player.LyricAlignment
import com.litho.cairn.player.LyricFontSize
import com.litho.cairn.player.PlayMode
import com.litho.cairn.player.ShufflePreference
import com.litho.cairn.player.WaveformDisplayMode
import com.litho.cairn.theme.CairnTheme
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
    val dynamicBackground: Boolean? = null,
    val waveformDisplayMode: String? = null,
    val showTranslation: Boolean? = null,
    val lyricFontSize: String? = null,
    val lyricAlignment: String? = null,
    val pullToDismissEnabled: Boolean? = null,
    val tapLyricToSeek: Boolean? = null,
    val lyricsCompactControls: Boolean? = null,
    val lyricOffsetMs: Long? = null,
    val playMode: String? = null,
    val shuffleFamiliarity: Float? = null,
    val shuffleSimilarity: Float? = null,
    val statusBarLyricEnabled: Boolean? = null,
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
            dynamicBackground = playerPrefs.dynamicBackground.value,
            waveformDisplayMode = playerPrefs.waveformDisplayMode.value.name,
            showTranslation = playerPrefs.showTranslation.value,
            lyricFontSize = playerPrefs.lyricFontSize.value.name,
            lyricAlignment = playerPrefs.lyricAlignment.value.name,
            pullToDismissEnabled = playerPrefs.pullToDismissEnabled.value,
            tapLyricToSeek = playerPrefs.tapLyricToSeek.value,
            lyricsCompactControls = playerPrefs.lyricsCompactControls.value,
            lyricOffsetMs = playerPrefs.lyricOffsetMs.value,
            playMode = playerPrefs.playMode.value.name,
            shuffleFamiliarity = playerPrefs.shufflePreference.value.familiarity,
            shuffleSimilarity = playerPrefs.shufflePreference.value.similarity,
            statusBarLyricEnabled = locator.statusBarLyricController.isEnabled,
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

    suspend fun exportToZipBytes(context: Context, locator: CairnServiceLocator): ByteArray {
        return encodeZipBundle(captureBundle(context, locator))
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
        bundle: ConfigBackupBundle
    ): ConfigImportResult {
        val base = applySnapshot(context, locator, bundle.snapshot)
        val sections = base.appliedSections.toMutableList()
        var skippedOnline = base.skippedOnlineSection
        var importedCount = 0

        bundle.userData?.takeIf { !it.isEmpty }?.let { userData ->
            locator.repository.importUserDataBackup(userData)
            sections.add("听歌数据与歌单")
        }

        if (bundle.plugins.isNotEmpty()) {
            if (!locator.flavorCapabilities.isOnlineEnabled) {
                skippedOnline = true
            } else {
                importedCount = locator.flavorCapabilities.onlineSourceEngine.importInstalledPluginsBackup(bundle.plugins)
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
        if (playerApplied) applied.add("播放页与歌词")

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
        val hasOnlineFields = !snapshot.onlinePreferredQuality.isNullOrBlank() ||
            !snapshot.onlineMetadataServicesJson.isNullOrBlank() ||
            !snapshot.onlineSourceHubJson.isNullOrBlank()
        var skippedOnline = false
        if (hasOnlineFields) {
            if (locator.flavorCapabilities.isOnlineEnabled) {
                val engine = locator.flavorCapabilities.onlineSourceEngine
                snapshot.onlinePreferredQuality?.takeIf { it.isNotBlank() }?.let {
                    engine.setPreferredQuality(it)
                }
                snapshot.onlineMetadataServicesJson?.takeIf { it.isNotBlank() }?.let {
                    engine.importMetadataServicesJsonBackup(it)
                }
                snapshot.onlineSourceHubJson?.takeIf { it.isNotBlank() }?.let {
                    engine.importSourceHubBackupJson(it)
                }
                applied.add("在线音源设置")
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
        append("  \"app\": ").append(quote(CairnConfigSnapshot.APP_SIGNATURE)).append(",\n")
        append("  \"formatVersion\": ").append(s.formatVersion).append(",\n")
        append("  \"edition\": ").append(quote(s.edition)).append(",\n")
        append("  \"exportedAt\": ").append(quote(s.exportedAt)).append(",\n")

        append("  \"appearance\": {\n")
        val appEntries = listOfNotNull(
            s.nightMode?.let { "    \"nightMode\": $it" },
            s.themeSource?.let { "    \"themeSource\": $it" },
            s.customSeed?.let { "    \"customSeed\": $it" },
            s.coverThemeEnabled?.let { "    \"coverThemeEnabled\": $it" }
        )
        append(appEntries.joinToString(",\n"))
        append("\n  },\n")

        append("  \"player\": {\n")
        val playerEntries = listOfNotNull(
            s.dynamicBackground?.let { "    \"dynamicBackground\": $it" },
            s.waveformDisplayMode?.let { "    \"waveformDisplayMode\": ${quote(it)}" },
            s.showTranslation?.let { "    \"showTranslation\": $it" },
            s.lyricFontSize?.let { "    \"lyricFontSize\": ${quote(it)}" },
            s.lyricAlignment?.let { "    \"lyricAlignment\": ${quote(it)}" },
            s.pullToDismissEnabled?.let { "    \"pullToDismissEnabled\": $it" },
            s.tapLyricToSeek?.let { "    \"tapLyricToSeek\": $it" },
            s.lyricsCompactControls?.let { "    \"lyricsCompactControls\": $it" },
            s.lyricOffsetMs?.let { "    \"lyricOffsetMs\": $it" },
            s.playMode?.let { "    \"playMode\": ${quote(it)}" },
            s.shuffleFamiliarity?.let { "    \"shuffleFamiliarity\": $it" },
            s.shuffleSimilarity?.let { "    \"shuffleSimilarity\": $it" },
            s.statusBarLyricEnabled?.let { "    \"statusBarLyricEnabled\": $it" }
        )
        append(playerEntries.joinToString(",\n"))
        append("\n  },\n")

        append("  \"libraryScan\": {\n")
        val scanEntries = listOfNotNull(
            s.scanMinDurationSec?.let { "    \"minDurationSec\": $it" },
            s.scanExcludedFolders?.let { list ->
                "    \"excludedFolders\": [${list.joinToString(", ") { quote(it) }}]"
            },
            s.scanExcludedKeywords?.let { list ->
                "    \"excludedKeywords\": [${list.joinToString(", ") { quote(it) }}]"
            }
        )
        append(scanEntries.joinToString(",\n"))
        append("\n  }")

        val onlineEntries = listOfNotNull(
            s.onlinePreferredQuality?.let { "    \"preferredQuality\": ${quote(it)}" },
            s.onlineMetadataServicesJson?.let { "    \"metadataServicesJson\": ${quote(it)}" },
            s.onlineSourceHubJson?.let { "    \"sourceHubJson\": ${quote(it)}" }
        )
        if (onlineEntries.isNotEmpty()) {
            append(",\n  \"online\": {\n")
            append(onlineEntries.joinToString(",\n"))
            append("\n  }")
        }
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
            dynamicBackground = player?.boolValue("dynamicBackground"),
            waveformDisplayMode = player?.get("waveformDisplayMode") as? String,
            showTranslation = player?.boolValue("showTranslation"),
            lyricFontSize = player?.get("lyricFontSize") as? String,
            lyricAlignment = player?.get("lyricAlignment") as? String,
            pullToDismissEnabled = player?.boolValue("pullToDismissEnabled"),
            tapLyricToSeek = player?.boolValue("tapLyricToSeek"),
            lyricsCompactControls = player?.boolValue("lyricsCompactControls"),
            lyricOffsetMs = player?.longValue("lyricOffsetMs"),
            playMode = player?.get("playMode") as? String,
            shuffleFamiliarity = player?.floatValue("shuffleFamiliarity"),
            shuffleSimilarity = player?.floatValue("shuffleSimilarity"),
            statusBarLyricEnabled = player?.boolValue("statusBarLyricEnabled"),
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
