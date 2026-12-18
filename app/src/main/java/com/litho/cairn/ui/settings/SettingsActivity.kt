package com.litho.cairn.ui.settings

import com.litho.cairn.theme.CairnAlertDialogBuilder
import com.litho.cairn.theme.CairnTheme

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.text.format.Formatter
import android.view.View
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
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.litho.cairn.BuildConfig
import com.litho.cairn.R
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.databinding.ActivitySettingsBinding
import com.litho.cairn.diagnostics.CairnLogger
import com.litho.cairn.diagnostics.CrashBundleZipper
import com.litho.cairn.diagnostics.CrashDiagnosticsCollector
import com.litho.cairn.diagnostics.CrashRecordStore
import com.litho.cairn.diagnostics.CrashReportFormatter
import com.litho.cairn.player.WaveformDisplayMode
import com.litho.cairn.ui.common.CairnFeedback
import com.litho.cairn.ui.common.CairnMotion
import com.litho.cairn.ui.common.enableSeamlessEdgeToEdge
import com.litho.cairn.ui.crash.CrashReportActivity
import com.litho.cairn.ui.me.MeFragment
import com.litho.cairn.ui.player.LyricStyleDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream

/**
 * Dedicated settings screen launched from the Me tab toolbar.
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var locator: CairnServiceLocator
    private var themeBinder: ThemeSettingsBinder? = null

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

    private val lyricFolderTreeLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        val ok = locator.localLyricStorage.addAuthorizedTreeUri(uri)
        updateLyricFoldersSummary()
        if (ok) {
            locator.playbackController.reloadLyrics()
            val name = locator.localLyricStorage.describeAuthorizedTree(uri)
            CairnFeedback.show(this, "已授权歌词目录：$name")
        } else {
            CairnFeedback.show(this, "未能获取目录读取权限")
        }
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

        val isOnlineEnabled = locator.flavorCapabilities.isOnlineEnabled
        binding.settingPlugins.visibility = if (isOnlineEnabled) View.VISIBLE else View.GONE
        if (isOnlineEnabled) {
            binding.settingPlugins.setOnClickListener {
                locator.flavorCapabilities.openPluginManager(this)
            }
        }

        binding.switchStatusLyric.isChecked = locator.statusBarLyricController.isEnabled
        binding.switchStatusLyric.setOnCheckedChangeListener { _, isChecked ->
            if (locator.statusBarLyricController.isEnabled != isChecked) {
                locator.statusBarLyricController.toggle()
            }
        }
        binding.settingStatusLyric.setOnClickListener {
            val enabled = locator.statusBarLyricController.toggle()
            binding.switchStatusLyric.isChecked = enabled
        }

        binding.settingScanLocal.setOnClickListener {
            if (hasAudioPermission()) {
                triggerLocalScan()
            } else {
                audioPermissionLauncher.launch(arrayOf(requiredAudioPermission()))
            }
        }

        updateLyricFoldersSummary()
        binding.settingLyricFolders.setOnClickListener {
            showLyricFoldersDialog()
        }

        val playerPrefs = locator.playerPreferences
        binding.switchDynamicBg.isChecked = playerPrefs.dynamicBackground.value
        binding.switchDynamicBg.setOnCheckedChangeListener { _, isChecked ->
            playerPrefs.setDynamicBackground(isChecked)
        }
        binding.settingDynamicBg.setOnClickListener {
            binding.switchDynamicBg.isChecked = playerPrefs.toggleDynamicBackground()
        }

        updateWaveformSummary()
        binding.settingWaveform.setOnClickListener {
            showWaveformModeDialog()
        }

        binding.switchPullToDismiss.isChecked = playerPrefs.pullToDismissEnabled.value
        binding.switchPullToDismiss.setOnCheckedChangeListener { _, isChecked ->
            playerPrefs.setPullToDismissEnabled(isChecked)
        }
        binding.settingPullToDismiss.setOnClickListener {
            binding.switchPullToDismiss.isChecked = playerPrefs.togglePullToDismissEnabled()
        }

        binding.switchTapLyricSeek.isChecked = playerPrefs.tapLyricToSeek.value
        binding.switchTapLyricSeek.setOnCheckedChangeListener { _, isChecked ->
            playerPrefs.setTapLyricToSeek(isChecked)
        }
        binding.settingTapLyricSeek.setOnClickListener {
            binding.switchTapLyricSeek.isChecked = playerPrefs.toggleTapLyricToSeek()
        }

        updateLyricStyleSummary()
        binding.settingLyricStyle.setOnClickListener {
            LyricStyleDialog.show(this, playerPrefs) {
                updateLyricStyleSummary()
            }
        }

        updateThemeSummary()
        binding.settingTheme.setOnClickListener { showThemeDialog() }
        themeBinder = ThemeSettingsBinder(this, binding).also { it.bind() }

        binding.settingClearCache.setOnClickListener {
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
        refreshCacheSummary()
        refreshDiagnosticsSummary()

        binding.settingDiagnostics.setOnClickListener {
            showDiagnosticsDialog()
        }

        binding.textVersion.text = "版本 ${BuildConfig.VERSION_NAME}"
        binding.settingAbout.setOnClickListener {
            CairnAlertDialogBuilder(this)
                .setTitle(R.string.app_name)
                .setMessage("Cairn 轻量级音乐播放器\n版本：${BuildConfig.VERSION_NAME}")
                .setPositiveButton(R.string.action_confirm, null)
                .show()
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    locator.repository.localTracks.collect { tracks ->
                        binding.textLocalSummary.text = "本地共 ${tracks.size} 首歌曲"
                    }
                }
                if (isOnlineEnabled) {
                    launch {
                        locator.flavorCapabilities.onlineSourceEngine.plugins.collect { plugins ->
                            val enabledCount = plugins.count { it.enabled }
                            binding.textPluginSummary.text = "已启用 $enabledCount / ${plugins.size} 个 LX 音源"
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshDiagnosticsSummary()
        updateLyricFoldersSummary()
        if (locator.flavorCapabilities.isOnlineEnabled) {
            lifecycleScope.launch {
                locator.flavorCapabilities.onlineSourceEngine.reloadPlugins()
            }
            refreshCacheSummary()
        }
    }

    private fun refreshCacheSummary() {
        if (!locator.flavorCapabilities.isOnlineEnabled) {
            binding.textClearCacheSummary.text = "清理封面内存缓存"
            return
        }
        lifecycleScope.launch {
            val bytes = withContext(Dispatchers.IO) {
                runCatching { locator.flavorCapabilities.audioDiskCache?.getCacheSizeBytes() ?: 0L }.getOrDefault(0L)
            }
            val sizeText = Formatter.formatShortFileSize(this@SettingsActivity, bytes)
            binding.textClearCacheSummary.text = "音频磁盘缓存 $sizeText · 封面与在线缓存"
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

    private fun showThemeDialog() {
        val prefs = getSharedPreferences(MeFragment.PREFS_NAME, Context.MODE_PRIVATE)
        val current = prefs.getInt(MeFragment.KEY_THEME_MODE, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        val modes = intArrayOf(
            AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM,
            AppCompatDelegate.MODE_NIGHT_NO,
            AppCompatDelegate.MODE_NIGHT_YES
        )
        val labels = arrayOf("跟随系统", "浅色模式", "深色模式")
        val checkedIndex = modes.indexOf(current).coerceAtLeast(0)

        CairnAlertDialogBuilder(this)
            .setTitle("外观主题")
            .setSingleChoiceItems(labels, checkedIndex) { dialog, which ->
                val selected = modes[which]
                prefs.edit().putInt(MeFragment.KEY_THEME_MODE, selected).apply()
                AppCompatDelegate.setDefaultNightMode(selected)
                updateThemeSummary()
                dialog.dismiss()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun updateThemeSummary() {
        val prefs = getSharedPreferences(MeFragment.PREFS_NAME, Context.MODE_PRIVATE)
        val mode = prefs.getInt(MeFragment.KEY_THEME_MODE, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        binding.textThemeSummary.text = when (mode) {
            AppCompatDelegate.MODE_NIGHT_NO -> "浅色模式"
            AppCompatDelegate.MODE_NIGHT_YES -> "深色模式"
            else -> "跟随系统"
        }
    }

    override fun onDestroy() {
        themeBinder?.release()
        themeBinder = null
        super.onDestroy()
    }

    override fun finish() {
        super.finish()
        CairnMotion.finishSlidePage(this)
    }

    private fun updateLyricFoldersSummary() {
        val trees = locator.localLyricStorage.getAuthorizedTreeUris()
        val hasAllFiles = locator.localLyricStorage.hasAllFilesAccess()
        binding.textLyricFoldersSummary.text = when {
            hasAllFiles && trees.isEmpty() -> "已开启所有文件访问权限（自动读取全部目录 .yrc / .lrc）"
            hasAllFiles -> "已开启所有文件权限 · 另授权 ${trees.size} 个目录"
            trees.isEmpty() -> getString(R.string.settings_lyric_folders_empty)
            else -> {
                val preview = trees.joinToString("、") { locator.localLyricStorage.describeAuthorizedTree(it) }
                "已授权 ${trees.size} 个目录：$preview"
            }
        }
    }

    private fun showLyricFoldersDialog() {
        val trees = locator.localLyricStorage.getAuthorizedTreeUris()
        val canRequestAllFiles = locator.localLyricStorage.supportsAllFilesAccessRequest() &&
            !locator.localLyricStorage.hasAllFilesAccess()

        if (trees.isEmpty() && canRequestAllFiles) {
            CairnAlertDialogBuilder(this)
                .setTitle(R.string.settings_lyric_folders_title)
                .setMessage("受 Android 存储权限限制，读取同目录 .yrc / .qrc / .krc / .lrc 外挂歌词需要开启「所有文件访问权限」或授权指定音乐文件夹。")
                .setNeutralButton("授权指定目录") { _, _ ->
                    lyricFolderTreeLauncher.launch(null)
                }
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton("开启所有文件权限") { _, _ ->
                    openAllFilesAccessSettings()
                }
                .show()
            return
        }

        if (trees.isEmpty()) {
            val statusMsg = if (locator.localLyricStorage.hasAllFilesAccess()) {
                "当前已拥有所有文件访问权限，软件会自动读取音频同目录下的 .yrc / .qrc / .krc / .lrc 文件。你也可以额外指定目录："
            } else {
                "受 Android 存储权限限制，读取同目录 .yrc / .qrc / .krc / .lrc 歌词文件需要授权对应的音乐或歌词文件夹。"
            }
            CairnAlertDialogBuilder(this)
                .setTitle(R.string.settings_lyric_folders_title)
                .setMessage(statusMsg)
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton("选择目录") { _, _ ->
                    lyricFolderTreeLauncher.launch(null)
                }
                .show()
            return
        }
        val names = trees.joinToString("\n• ", prefix = "• ") {
            locator.localLyricStorage.describeAuthorizedTree(it)
        }
        val builder = CairnAlertDialogBuilder(this)
            .setTitle(R.string.settings_lyric_folders_title)
            .setMessage("当前已授权以下目录读取同目录逐字/普通歌词：\n\n$names")
            .setNeutralButton("清空授权") { _, _ ->
                locator.localLyricStorage.clearAuthorizedTreeUris()
                updateLyricFoldersSummary()
                locator.playbackController.reloadLyrics()
                CairnFeedback.show(this, "已清空本地歌词目录授权")
            }
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton("添加目录") { _, _ ->
                lyricFolderTreeLauncher.launch(null)
            }
        builder.show()
    }

    private fun openAllFilesAccessSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val pkgIntent = Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.parse("package:$packageName")
        )
        runCatching { startActivity(pkgIntent) }.onFailure {
            runCatching { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
        }
    }

    private fun showWaveformModeDialog() {
        val playerPrefs = locator.playerPreferences
        val modes = WaveformDisplayMode.entries
        val labels = modes.map { it.label }.toTypedArray()
        val checkedIndex = modes.indexOf(playerPrefs.waveformDisplayMode.value).coerceAtLeast(0)

        CairnAlertDialogBuilder(this)
            .setTitle(R.string.player_waveform_title)
            .setSingleChoiceItems(labels, checkedIndex) { dialog, which ->
                playerPrefs.setWaveformDisplayMode(modes[which])
                updateWaveformSummary()
                dialog.dismiss()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun updateWaveformSummary() {
        binding.textWaveformSummary.text = locator.playerPreferences.waveformDisplayMode.value.label
    }

    private fun updateLyricStyleSummary() {
        val prefs = locator.playerPreferences
        val sizeLabel = prefs.lyricFontSize.value.label
        val alignLabel = prefs.lyricAlignment.value.label
        binding.textLyricStyleSummary.text = "${sizeLabel}字号 · $alignLabel"
    }

    private fun refreshDiagnosticsSummary() {
        lifecycleScope.launch {
            val (logBytes, crashCount) = withContext(Dispatchers.IO) {
                CairnLogger.getTotalLogBytes() to CrashRecordStore.listCrashDirs(this@SettingsActivity).size
            }
            val sizeText = Formatter.formatShortFileSize(this@SettingsActivity, logBytes)
            binding.textDiagnosticsSummary.text = if (crashCount > 0) {
                "软件日志 $sizeText · 保留 $crashCount 份崩溃记录"
            } else {
                "软件日志 $sizeText · 导出诊断包或排查异常"
            }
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
