package com.litho.cairn.ui.settings

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.format.Formatter
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.litho.cairn.BuildConfig
import com.litho.cairn.R
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.data.local.ScanConfig
import com.litho.cairn.data.settings.CairnConfigBackupManager
import com.litho.cairn.databinding.ActivitySettingsBinding
import com.litho.cairn.diagnostics.CairnLogger
import com.litho.cairn.diagnostics.CrashRecordStore
import com.litho.cairn.flavor.OnlineSourceEngine
import com.litho.cairn.theme.CairnAlertDialogBuilder
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.ui.common.CairnFeedback
import com.litho.cairn.ui.common.CairnMotion
import com.litho.cairn.ui.common.TrackActionsHelper
import com.litho.cairn.ui.common.enableSeamlessEdgeToEdge
import com.litho.cairn.ui.me.MeFragment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Settings hub organized into clear categories that route customizable areas
 * (Theme, Player, Lyrics, Scan Rules, Diagnostics, About) to dedicated screens.
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var locator: CairnServiceLocator

    private lateinit var personalizeHandle: SettingsRowHandle
    private var pluginsHandle: SettingsRowHandle? = null
    private lateinit var scanHandle: SettingsRowHandle
    private lateinit var scanRulesHandle: SettingsRowHandle
    private lateinit var trashHandle: SettingsRowHandle
    private lateinit var clearCacheHandle: SettingsRowHandle
    private lateinit var diagnosticsHandle: SettingsRowHandle

    private var cachedAudioBytes: Long = 0L

    private val themeListener = CairnTheme.Listener {
        refreshPersonalizeSummary()
    }

    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val granted = results[requiredAudioPermission()] == true || hasAudioPermission()
        if (granted) {
            triggerLocalScan()
        } else {
            CairnFeedback.show(this, "未授予音频读取权限，无法扫描本地音乐")
        }
    }

    private val exportConfigLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        exportConfigToUri(uri)
    }

    private val importConfigLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        importConfigFromUri(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableSeamlessEdgeToEdge()
        CairnMotion.configureSlidePageTarget(this)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        CairnTheme.markAmbientHost(binding.rootSettings)

        locator = CairnServiceLocator.get(this)

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootSettings) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.appBarLayout.updatePadding(top = bars.top)
            binding.scrollSettings.updatePadding(bottom = bars.bottom)
            insets
        }

        binding.toolbar.setNavigationOnClickListener { finish() }

        buildSettingsList()
        CairnTheme.addListener(themeListener)
        refreshAllSummaries()

        val isOnlineEnabled = locator.flavorCapabilities.isOnlineEnabled
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    locator.repository.localTracks.collect { tracks ->
                        scanHandle.setSummary("本地共 ${tracks.size} 首歌曲 · 点击重新扫描")
                    }
                }
                launch {
                    locator.scanPreferences.config.collect { config ->
                        refreshScanRulesSummary(config)
                    }
                }
                launch {
                    locator.trashManager.items.collect { items ->
                        refreshTrashSummary(items.size)
                    }
                }
                if (isOnlineEnabled) {
                    launch {
                        locator.flavorCapabilities.onlineSourceEngine.plugins.collect { plugins ->
                            refreshPluginsSummary(plugins.count { it.enabled }, plugins.size)
                        }
                    }
                }
            }
        }
    }

    private fun buildSettingsList() {
        val container = binding.settingsListContainer
        val isOnlineEnabled = locator.flavorCapabilities.isOnlineEnabled

        // Group 1: Personalize (unified tabbed screen with sticky phone preview)
        SettingsUi.addHeader(container, R.string.settings_group_personalize)
        personalizeHandle = SettingsUi.addRow(
            container = container,
            iconRes = R.drawable.ic_palette,
            title = getString(R.string.settings_cat_personalize_title),
            showChevron = true
        ) {
            CairnMotion.startSlidePage(this, PersonalizeSettingsActivity.createIntent(this))
        }

        SettingsUi.addDivider(container)

        // Group 2: Library & Sources
        SettingsUi.addHeader(container, R.string.settings_group_library_source)
        if (isOnlineEnabled) {
            pluginsHandle = SettingsUi.addRow(
                container = container,
                iconRes = R.drawable.ic_extension,
                title = getString(R.string.action_plugins),
                summary = getString(R.string.settings_cat_plugins_summary),
                showChevron = true
            ) {
                locator.flavorCapabilities.openPluginManager(this)
            }
        }
        scanHandle = SettingsUi.addRow(
            container = container,
            iconRes = R.drawable.ic_refresh,
            title = getString(R.string.settings_cat_scan_title),
            summary = "本地共 0 首歌曲",
            showChevron = false
        ) {
            if (hasAudioPermission()) {
                triggerLocalScan()
            } else {
                audioPermissionLauncher.launch(arrayOf(requiredAudioPermission()))
            }
        }
        scanRulesHandle = SettingsUi.addRow(
            container = container,
            iconRes = R.drawable.ic_filter_list,
            title = getString(R.string.settings_cat_scan_rules_title),
            showChevron = true
        ) {
            CairnMotion.startSlidePage(this, LibraryScanSettingsActivity.createIntent(this))
        }
        trashHandle = SettingsUi.addRow(
            container = container,
            iconRes = R.drawable.ic_delete,
            title = getString(R.string.title_trash_bin),
            summary = "暂无已移入回收站的歌曲",
            showChevron = false
        ) {
            TrackActionsHelper.showTrashDialog(
                context = this,
                scope = lifecycleScope,
                hasAudioPermission = ::hasAudioPermission
            )
        }

        SettingsUi.addDivider(container)

        // Group 3: Storage & About
        SettingsUi.addHeader(container, R.string.settings_group_system_about)
        SettingsUi.addRow(
            container = container,
            iconRes = R.drawable.ic_export,
            title = getString(R.string.settings_config_export_title),
            summary = getString(R.string.settings_config_export_summary),
            showChevron = false
        ) {
            val fileName = CairnConfigBackupManager.buildExportFileName()
            try {
                exportConfigLauncher.launch(fileName)
            } catch (err: ActivityNotFoundException) {
                CairnFeedback.show(this, getString(R.string.settings_config_export_failed, err.message ?: "无可用的文件选择器"))
            }
        }
        SettingsUi.addRow(
            container = container,
            iconRes = R.drawable.ic_import,
            title = getString(R.string.settings_config_import_title),
            summary = getString(R.string.settings_config_import_summary),
            showChevron = false
        ) {
            try {
                importConfigLauncher.launch(arrayOf("application/json", "text/*", "*/*"))
            } catch (err: ActivityNotFoundException) {
                CairnFeedback.show(this, getString(R.string.settings_config_import_failed, err.message ?: "无可用的文件选择器"))
            }
        }
        clearCacheHandle = SettingsUi.addRow(
            container = container,
            iconRes = R.drawable.ic_delete,
            title = getString(R.string.settings_cat_clear_cache_title),
            showChevron = false
        ) {
            showClearCacheConfirmDialog()
        }
        diagnosticsHandle = SettingsUi.addRow(
            container = container,
            iconRes = R.drawable.ic_bug_report,
            title = getString(R.string.settings_diagnostics_title),
            summary = "导出软件运行日志或查看崩溃报告",
            showChevron = true
        ) {
            CairnMotion.startSlidePage(this, DiagnosticsActivity.createIntent(this))
        }
        SettingsUi.addRow(
            container = container,
            iconRes = R.drawable.ic_info_outline,
            title = getString(R.string.settings_cat_about_title),
            summary = "版本 ${BuildConfig.VERSION_NAME}",
            showChevron = true
        ) {
            CairnMotion.startSlidePage(this, AboutActivity.createIntent(this))
        }
    }

    override fun onResume() {
        super.onResume()
        refreshAllSummaries()
        if (locator.flavorCapabilities.isOnlineEnabled) {
            lifecycleScope.launch {
                locator.flavorCapabilities.onlineSourceEngine.reloadPlugins()
            }
        }
    }

    override fun onDestroy() {
        CairnTheme.removeListener(themeListener)
        super.onDestroy()
    }

    private fun refreshAllSummaries() {
        refreshPersonalizeSummary()
        if (locator.flavorCapabilities.isOnlineEnabled) {
            val plugins = locator.flavorCapabilities.onlineSourceEngine.plugins.value
            refreshPluginsSummary(plugins.count { it.enabled }, plugins.size)
        }
        refreshCacheSummary()
        refreshDiagnosticsSummary()
        refreshScanRulesSummary(locator.scanPreferences.config.value)
        refreshTrashSummary(locator.trashManager.items.value.size)
    }

    private fun refreshTrashSummary(count: Int) {
        trashHandle.setSummary(
            if (count <= 0) "暂无已移入回收站的歌曲" else "已存放 $count 首歌曲 · 点击还原或彻底删除"
        )
    }

    private fun refreshPersonalizeSummary() {
        val prefs = getSharedPreferences(MeFragment.PREFS_NAME, Context.MODE_PRIVATE)
        val modeLabel = when (prefs.getInt(MeFragment.KEY_THEME_MODE, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)) {
            AppCompatDelegate.MODE_NIGHT_NO -> getString(R.string.settings_theme_mode_light)
            AppCompatDelegate.MODE_NIGHT_YES -> getString(R.string.settings_theme_mode_dark)
            else -> getString(R.string.settings_theme_mode_system)
        }
        val colorLabel = when {
            CairnTheme.coverEnabled -> getString(R.string.settings_theme_mode_cover)
            CairnTheme.source == CairnTheme.Source.SYSTEM -> getString(R.string.settings_theme_source_system)
            CairnTheme.source == CairnTheme.Source.CUSTOM -> getString(R.string.settings_theme_source_custom)
            else -> getString(R.string.settings_theme_source_brand)
        }
        personalizeHandle.setSummary("外观、播放页与歌词 · $modeLabel · $colorLabel")
        personalizeHandle.setSwatchColor(CairnTheme.accent(this))
    }

    private fun refreshPluginsSummary(enabledCount: Int, totalCount: Int) {
        val handle = pluginsHandle ?: return
        val qualityLabel = when (locator.flavorCapabilities.onlineSourceEngine.getPreferredQuality()) {
            OnlineSourceEngine.QUALITY_LOW -> "流畅音质"
            OnlineSourceEngine.QUALITY_HIGH -> "高品音质"
            OnlineSourceEngine.QUALITY_SUPER -> "无损音质"
            else -> "标准音质"
        }
        handle.setSummary("已启用 $enabledCount / $totalCount 个音源 · $qualityLabel")
    }

    private fun showClearCacheConfirmDialog() {
        val isOnlineEnabled = locator.flavorCapabilities.isOnlineEnabled
        val message = if (isOnlineEnabled) {
            val sizeText = Formatter.formatShortFileSize(this, cachedAudioBytes)
            getString(R.string.settings_clear_cache_confirm_message_full, sizeText)
        } else {
            getString(R.string.settings_clear_cache_confirm_message_store)
        }
        CairnAlertDialogBuilder(this)
            .setTitle(R.string.settings_clear_cache_confirm_title)
            .setMessage(message)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.settings_clear_cache_action) { _, _ ->
                clearCachesNow(isOnlineEnabled)
            }
            .show()
    }

    private fun clearCachesNow(isOnlineEnabled: Boolean) {
        locator.artworkLoader.clearMemoryCache()
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                locator.flavorCapabilities.onlineSourceEngine.clearCaches()
                locator.flavorCapabilities.audioDiskCache?.clear()
            }
            refreshCacheSummary()
            CairnFeedback.show(
                this@SettingsActivity,
                if (isOnlineEnabled) "已清理音频、封面与在线缓存" else "已清理封面缓存"
            )
        }
    }

    private fun refreshCacheSummary() {
        if (!locator.flavorCapabilities.isOnlineEnabled) {
            clearCacheHandle.setSummary("清理封面内存缓存")
            return
        }
        lifecycleScope.launch {
            val bytes = withContext(Dispatchers.IO) {
                runCatching { locator.flavorCapabilities.audioDiskCache?.getCacheSizeBytes() ?: 0L }.getOrDefault(0L)
            }
            cachedAudioBytes = bytes
            val sizeText = Formatter.formatShortFileSize(this@SettingsActivity, bytes)
            clearCacheHandle.setSummary("音频磁盘缓存 $sizeText · 封面与在线缓存")
        }
    }

    private fun triggerLocalScan() {
        lifecycleScope.launch {
            val count = locator.repository.scanLocalLibrary()
            CairnFeedback.show(this@SettingsActivity, "扫描完成，共发现 $count 首本地歌曲")
        }
    }

    private fun exportConfigToUri(uri: Uri) {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val json = CairnConfigBackupManager.exportToJson(this@SettingsActivity, locator)
                    contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(json.toByteArray(Charsets.UTF_8))
                    } ?: error("无法写入所选文件")
                }
            }
            result.onSuccess {
                CairnFeedback.show(this@SettingsActivity, getString(R.string.settings_config_export_success))
            }.onFailure { err ->
                CairnFeedback.show(
                    this@SettingsActivity,
                    getString(R.string.settings_config_export_failed, err.message ?: "未知错误"),
                    longDuration = true
                )
            }
        }
    }

    private fun importConfigFromUri(uri: Uri) {
        lifecycleScope.launch {
            val readResult = withContext(Dispatchers.IO) {
                runCatching {
                    val text = contentResolver.openInputStream(uri)?.use { input ->
                        val bytes = input.readBytes()
                        if (bytes.size > MAX_CONFIG_BACKUP_BYTES) {
                            throw IllegalArgumentException("备份文件过大")
                        }
                        String(bytes, Charsets.UTF_8)
                    } ?: error("无法读取所选文件")
                    CairnConfigBackupManager.decodeSnapshot(text).getOrThrow()
                }
            }
            readResult.onSuccess { snapshot ->
                val applied = CairnConfigBackupManager.applySnapshot(this@SettingsActivity, locator, snapshot)
                refreshAllSummaries()
                if (snapshot.scanMinDurationSec != null ||
                    snapshot.scanExcludedFolders != null ||
                    snapshot.scanExcludedKeywords != null
                ) {
                    if (hasAudioPermission()) {
                        locator.repository.scanLocalLibrary()
                    }
                }
                val message = buildString {
                    if (applied.appliedSections.isEmpty()) {
                        append("未检测到可应用的配置项")
                    } else {
                        append("已导入：").append(applied.appliedSections.joinToString("、"))
                    }
                    if (applied.skippedOnlineSection) {
                        append("（当前版本不支持在线配置，已自动跳过）")
                    }
                }
                CairnFeedback.show(this@SettingsActivity, message, longDuration = true)
            }.onFailure { err ->
                CairnFeedback.show(
                    this@SettingsActivity,
                    getString(R.string.settings_config_import_failed, err.message ?: "文件无效"),
                    longDuration = true
                )
            }
        }
    }

    private fun refreshScanRulesSummary(config: ScanConfig) {
        val durationPart = if (config.minDurationSec <= 0) {
            "不限制时长"
        } else {
            "过滤 <${config.minDurationSec}秒"
        }
        val excludeParts = ArrayList<String>(2)
        if (config.excludedFolders.isNotEmpty()) {
            excludeParts.add("排除 ${config.excludedFolders.size} 个文件夹")
        }
        if (config.excludedKeywords.isNotEmpty()) {
            excludeParts.add("排除 ${config.excludedKeywords.size} 个关键词")
        }
        val summary = if (excludeParts.isEmpty()) {
            "$durationPart · 未设置排除项"
        } else {
            "$durationPart · ${excludeParts.joinToString(" / ")}"
        }
        scanRulesHandle.setSummary(summary)
    }

    private fun refreshDiagnosticsSummary() {
        lifecycleScope.launch {
            val (logBytes, crashCount) = withContext(Dispatchers.IO) {
                CairnLogger.getTotalLogBytes() to CrashRecordStore.listCrashDirs(this@SettingsActivity).size
            }
            val sizeText = Formatter.formatShortFileSize(this@SettingsActivity, logBytes)
            diagnosticsHandle.setSummary(
                if (crashCount > 0) {
                    "软件日志 $sizeText · 保留 $crashCount 份崩溃记录"
                } else {
                    "软件日志 $sizeText · 导出诊断包或排查异常"
                }
            )
        }
    }

    private fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, requiredAudioPermission()) == PackageManager.PERMISSION_GRANTED

    private fun requiredAudioPermission(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }

    override fun finish() {
        super.finish()
        CairnMotion.finishSlidePage(this)
    }

    companion object {
        private const val MAX_CONFIG_BACKUP_BYTES = 2 * 1024 * 1024
    }
}
