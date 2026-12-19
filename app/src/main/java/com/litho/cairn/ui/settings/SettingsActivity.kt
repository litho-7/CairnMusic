package com.litho.cairn.ui.settings

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.text.format.Formatter
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.litho.cairn.BuildConfig
import com.litho.cairn.R
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.databinding.ActivitySettingsBinding
import com.litho.cairn.diagnostics.CairnLogger
import com.litho.cairn.diagnostics.CrashBundleZipper
import com.litho.cairn.diagnostics.CrashDiagnosticsCollector
import com.litho.cairn.diagnostics.CrashRecordStore
import com.litho.cairn.diagnostics.CrashReportFormatter
import com.litho.cairn.flavor.OnlineSourceEngine
import com.litho.cairn.theme.CairnAlertDialogBuilder
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.ui.common.CairnFeedback
import com.litho.cairn.ui.common.CairnMotion
import com.litho.cairn.ui.common.enableSeamlessEdgeToEdge
import com.litho.cairn.ui.crash.CrashReportActivity
import com.litho.cairn.ui.me.MeFragment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream

/**
 * Settings hub organized into clear categories that route customizable areas
 * (Theme, Player, Lyrics) to dedicated sub-pages with sticky live previews.
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var locator: CairnServiceLocator

    private lateinit var personalizeHandle: SettingsRowHandle
    private var pluginsHandle: SettingsRowHandle? = null
    private lateinit var scanHandle: SettingsRowHandle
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

    private val diagnosticZipLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        exportDiagnosticZipToUri(uri)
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

        SettingsUi.addDivider(container)

        // Group 3: Storage & About
        SettingsUi.addHeader(container, R.string.settings_group_system_about)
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
            showDiagnosticsDialog()
        }
        SettingsUi.addRow(
            container = container,
            iconRes = R.drawable.ic_info_outline,
            title = getString(R.string.settings_cat_about_title),
            summary = "版本 ${BuildConfig.VERSION_NAME}",
            showChevron = false
        ) {
            val edition = if (BuildConfig.IS_FULL) "Full" else "Store"
            CairnAlertDialogBuilder(this)
                .setTitle(R.string.app_name)
                .setMessage("Cairn 轻量级音乐播放器\n版本：${BuildConfig.VERSION_NAME} ($edition)")
                .setPositiveButton(R.string.action_confirm, null)
                .show()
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

    private fun showDiagnosticsDialog() {
        val latestCrashDir = CrashRecordStore.getLatestCrashDir(this)
        val actions = ArrayList<Pair<String, () -> Unit>>()
        actions += getString(R.string.settings_diagnostics_export) to {
            val fileName = CrashBundleZipper.buildDiagnosticZipFileName()
            try {
                diagnosticZipLauncher.launch(fileName)
            } catch (_: ActivityNotFoundException) {
                exportDiagnosticZipFallback(fileName)
            }
        }
        actions += getString(R.string.settings_diagnostics_share) to {
            shareDiagnosticZip()
        }
        if (latestCrashDir != null) {
            actions += getString(R.string.settings_diagnostics_last_crash) to {
                val intent = Intent(this, CrashReportActivity::class.java)
                    .putExtra(CrashReportActivity.EXTRA_CRASH_DIR, latestCrashDir.absolutePath)
                    .putExtra(CrashReportActivity.EXTRA_VIEW_ONLY, true)
                CairnMotion.startSlidePage(this, intent)
            }
        }
        actions += getString(R.string.settings_diagnostics_clear) to {
            lifecycleScope.launch {
                withContext(Dispatchers.IO) {
                    CairnLogger.clearLogs()
                    CrashRecordStore.clearAll(this@SettingsActivity)
                }
                refreshDiagnosticsSummary()
                CairnFeedback.show(this@SettingsActivity, getString(R.string.settings_diagnostics_cleared))
            }
        }
        if (BuildConfig.DEBUG) {
            actions += getString(R.string.settings_diagnostics_test_crash) to {
                CairnAlertDialogBuilder(this)
                    .setTitle(R.string.settings_diagnostics_test_crash)
                    .setMessage("将主动抛出未捕获异常以验证崩溃捕获、日志落盘与错误导出页。")
                    .setNegativeButton(R.string.action_cancel, null)
                    .setPositiveButton(R.string.action_confirm) { _, _ ->
                        throw IllegalStateException("Cairn debug test crash triggered from Settings")
                    }
                    .show()
            }
        }

        val labels = actions.map { it.first }.toTypedArray()
        CairnAlertDialogBuilder(this)
            .setTitle(R.string.settings_diagnostics_title)
            .setItems(labels) { _, which ->
                actions.getOrNull(which)?.second?.invoke()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun exportDiagnosticZipToUri(uri: Uri) {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openOutputStream(uri)?.use { out ->
                        writeCurrentDiagnosticZip(out)
                    } ?: error("无法打开导出目标文件")
                }
            }
            result.onSuccess {
                CairnFeedback.show(this@SettingsActivity, getString(R.string.settings_diagnostics_export_success))
            }.onFailure { err ->
                CairnFeedback.show(
                    this@SettingsActivity,
                    getString(R.string.crash_export_failed, err.message ?: "未知错误"),
                    longDuration = true
                )
            }
        }
    }

    private fun exportDiagnosticZipFallback(fileName: String) {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val base = getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: filesDir
                    val outDir = File(base, "CairnCrashExports").apply { mkdirs() }
                    val outFile = File(outDir, fileName)
                    FileOutputStream(outFile).use { fos ->
                        writeCurrentDiagnosticZip(fos)
                    }
                    outFile
                }
            }
            result.onSuccess { outFile ->
                CairnFeedback.show(
                    this@SettingsActivity,
                    getString(R.string.crash_export_fallback, outFile.absolutePath),
                    longDuration = true
                )
            }.onFailure { err ->
                CairnFeedback.show(
                    this@SettingsActivity,
                    getString(R.string.crash_export_failed, err.message ?: "未知错误"),
                    longDuration = true
                )
            }
        }
    }

    private fun shareDiagnosticZip() {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val fileName = CrashBundleZipper.buildDiagnosticZipFileName()
                    val zipFile = CrashBundleZipper.createShareableZipFile(cacheDir, fileName) { out ->
                        writeCurrentDiagnosticZip(out)
                    }
                    FileProvider.getUriForFile(
                        this@SettingsActivity,
                        "${packageName}.fileprovider",
                        zipFile
                    )
                }
            }
            result.onSuccess { uri ->
                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "application/zip"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_SUBJECT, "Cairn Diagnostic Logs")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(shareIntent, getString(R.string.crash_share_chooser)))
            }.onFailure { err ->
                CairnFeedback.show(
                    this@SettingsActivity,
                    getString(R.string.crash_export_failed, err.message ?: "未知错误"),
                    longDuration = true
                )
            }
        }
    }

    private fun writeCurrentDiagnosticZip(out: OutputStream) {
        CairnLogger.flushBlocking(1000L)
        val snapshot = CrashDiagnosticsCollector.collectDiagnosticSnapshot(this)
        val latestCrashDir = CrashRecordStore.getLatestCrashDir(this)
        val latestSummary = latestCrashDir?.let(CrashRecordStore::loadRecord)?.let { rec ->
            "- Crash ID: `${rec.meta.crashId}`\n- Exception: `${rec.meta.exceptionClass}`: ${rec.meta.message}\n- Location: `${rec.meta.probableSourcePath}`"
        }
        val markdown = CrashReportFormatter.formatDiagnosticSummary(snapshot, latestSummary)
        val envText = CrashReportFormatter.formatEnvironmentText(
            snapshot.appInfo,
            snapshot.deviceInfo,
            snapshot.memoryAndStorage,
            snapshot.appState,
            snapshot.exitReasons
        )
        val breadcrumbsText = CrashReportFormatter.formatBreadcrumbsText(snapshot.breadcrumbs)
        val logsText = CrashReportFormatter.formatLogsText(snapshot.recentLogs)
        CrashBundleZipper.writeDiagnosticZip(
            markdownReport = markdown,
            environmentText = envText,
            breadcrumbsText = breadcrumbsText,
            recentLogsText = logsText,
            logcatText = snapshot.logcatTail,
            logDir = CairnLogger.getLogDir() ?: File(filesDir, "logs"),
            latestCrashDir = latestCrashDir,
            output = out
        )
    }
}
