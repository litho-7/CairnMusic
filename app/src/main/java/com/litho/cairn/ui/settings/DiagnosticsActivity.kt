package com.litho.cairn.ui.settings

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.text.format.Formatter
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.litho.cairn.BuildConfig
import com.litho.cairn.R
import com.litho.cairn.databinding.ActivityDiagnosticsBinding
import com.litho.cairn.diagnostics.AbnormalExitDetector
import com.litho.cairn.diagnostics.CairnLogger
import com.litho.cairn.diagnostics.CrashBundleZipper
import com.litho.cairn.diagnostics.CrashDiagnosticsCollector
import com.litho.cairn.diagnostics.CrashRecordStore
import com.litho.cairn.diagnostics.CrashReportFormatter
import com.litho.cairn.theme.CairnAlertDialogBuilder
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.ui.common.CairnFeedback
import com.litho.cairn.ui.common.CairnMotion
import com.litho.cairn.ui.common.enableSeamlessEdgeToEdge
import com.litho.cairn.ui.crash.CrashReportActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream

/**
 * Dedicated MD2 screen for inspecting runtime logs, exporting diagnostic ZIP bundles,
 * reviewing crash reports, and clearing diagnostic data.
 */
class DiagnosticsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityDiagnosticsBinding
    private var lastCrashHandle: SettingsRowHandle? = null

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
        binding = ActivityDiagnosticsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        CairnTheme.markAmbientHost(binding.rootDiagnostics)

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootDiagnostics) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.appBarLayout.updatePadding(top = bars.top)
            binding.scrollDiagnostics.updatePadding(bottom = bars.bottom)
            insets
        }

        binding.toolbar.setNavigationOnClickListener { finish() }

        buildActionRows()
        refreshSummary()
        lifecycleScope.launch {
            val detected = withContext(Dispatchers.IO) {
                runCatching { AbnormalExitDetector.detectAndArchiveIfNeeded(applicationContext) }.getOrNull()
            }
            if (detected != null && !isFinishing && !isDestroyed) {
                refreshSummary()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshSummary()
    }

    private fun buildActionRows() {
        val container = binding.diagnosticsListContainer
        SettingsUi.addHeader(container, "诊断包操作")
        SettingsUi.addRow(
            container = container,
            iconRes = R.drawable.ic_export,
            title = getString(R.string.settings_diagnostics_export),
            summary = "导出包含运行日志、轨迹、环境与最近崩溃的 ZIP 包",
            showChevron = false
        ) {
            val fileName = CrashBundleZipper.buildDiagnosticZipFileName()
            try {
                diagnosticZipLauncher.launch(fileName)
            } catch (_: ActivityNotFoundException) {
                exportDiagnosticZipFallback(fileName)
            }
        }
        SettingsUi.addRow(
            container = container,
            iconRes = R.drawable.ic_share,
            title = getString(R.string.settings_diagnostics_share),
            summary = "通过系统分享菜单发送诊断 ZIP 包",
            showChevron = false
        ) {
            shareDiagnosticZip()
        }

        SettingsUi.addDivider(container)
        SettingsUi.addHeader(container, "记录管理")
        lastCrashHandle = SettingsUi.addRow(
            container = container,
            iconRes = R.drawable.ic_bug_report,
            title = getString(R.string.settings_diagnostics_last_crash),
            showChevron = true
        ) {
            val latestCrashDir = CrashRecordStore.getLatestCrashDir(this)
            if (latestCrashDir == null) {
                CairnFeedback.show(this, getString(R.string.crash_empty_record))
                return@addRow
            }
            val intent = Intent(this, CrashReportActivity::class.java)
                .putExtra(CrashReportActivity.EXTRA_CRASH_DIR, latestCrashDir.absolutePath)
                .putExtra(CrashReportActivity.EXTRA_VIEW_ONLY, true)
            CairnMotion.startSlidePage(this, intent)
        }
        SettingsUi.addRow(
            container = container,
            iconRes = R.drawable.ic_delete,
            title = getString(R.string.settings_diagnostics_clear),
            summary = "清理已保存的软件日志与历史崩溃报告",
            showChevron = false
        ) {
            lifecycleScope.launch {
                withContext(Dispatchers.IO) {
                    CairnLogger.clearLogs()
                    CrashRecordStore.clearAll(this@DiagnosticsActivity)
                }
                refreshSummary()
                CairnFeedback.show(this@DiagnosticsActivity, getString(R.string.settings_diagnostics_cleared))
            }
        }

        if (BuildConfig.DEBUG) {
            SettingsUi.addDivider(container)
            SettingsUi.addHeader(container, "调试工具")
            SettingsUi.addRow(
                container = container,
                iconRes = R.drawable.ic_error_outline,
                title = getString(R.string.settings_diagnostics_test_crash),
                summary = "仅 Debug 构建可见：验证崩溃捕获与报告页",
                showChevron = false
            ) {
                CairnAlertDialogBuilder(this)
                    .setTitle(R.string.settings_diagnostics_test_crash)
                    .setMessage("将主动抛出未捕获异常以验证崩溃捕获、日志落盘与错误导出页。")
                    .setNegativeButton(R.string.action_cancel, null)
                    .setPositiveButton(R.string.action_confirm) { _, _ ->
                        throw IllegalStateException("Cairn debug test crash triggered from Diagnostics")
                    }
                    .show()
            }
        }
    }

    private fun refreshSummary() {
        lifecycleScope.launch {
            val (logBytes, crashCount) = withContext(Dispatchers.IO) {
                CairnLogger.getTotalLogBytes() to CrashRecordStore.listCrashDirs(this@DiagnosticsActivity).size
            }
            val sizeText = Formatter.formatShortFileSize(this@DiagnosticsActivity, logBytes)
            binding.textDiagLogSize.text = sizeText
            binding.textDiagCrashCount.text = if (crashCount > 0) "$crashCount 份" else "无"
            lastCrashHandle?.setSummary(
                if (crashCount > 0) "点击查看最近一次崩溃详情（共 $crashCount 份）" else "当前暂无历史崩溃记录"
            )
        }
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
                CairnFeedback.show(this@DiagnosticsActivity, getString(R.string.settings_diagnostics_export_success))
            }.onFailure { err ->
                CairnFeedback.show(
                    this@DiagnosticsActivity,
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
                    this@DiagnosticsActivity,
                    getString(R.string.crash_export_fallback, outFile.absolutePath),
                    longDuration = true
                )
            }.onFailure { err ->
                CairnFeedback.show(
                    this@DiagnosticsActivity,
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
                        this@DiagnosticsActivity,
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
                    this@DiagnosticsActivity,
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

    override fun finish() {
        super.finish()
        CairnMotion.finishSlidePage(this)
    }

    companion object {
        fun createIntent(context: Context): Intent =
            Intent(context, DiagnosticsActivity::class.java)
    }
}
