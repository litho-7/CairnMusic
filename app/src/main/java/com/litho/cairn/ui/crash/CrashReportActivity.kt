package com.litho.cairn.ui.crash

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.google.android.material.tabs.TabLayout
import com.litho.cairn.R
import com.litho.cairn.databinding.ActivityCrashReportBinding
import com.litho.cairn.diagnostics.CrashBundleZipper
import com.litho.cairn.diagnostics.CrashRecordStore
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.ui.common.CairnFeedback
import com.litho.cairn.ui.common.CairnMotion
import com.litho.cairn.ui.common.TrackActionsHelper
import com.litho.cairn.ui.common.enableSeamlessEdgeToEdge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import kotlin.system.exitProcess

/**
 * Isolated crash recovery & diagnostic export screen (MD2 + CairnTheme compatible).
 * Runs in `:crash` so it remains responsive even when the main process crashed due to OOM or theme state.
 */
class CrashReportActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCrashReportBinding
    private var currentRecord: CrashRecordStore.SavedCrashRecord? = null
    private var stackExpanded = false
    private var isViewOnly = false
    private var isExporting = false

    private val createZipLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        exportZipToUri(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableSeamlessEdgeToEdge()
        isViewOnly = intent.getBooleanExtra(EXTRA_VIEW_ONLY, false)
        if (isViewOnly) {
            CairnMotion.configureSlidePageTarget(this)
        }

        binding = ActivityCrashReportBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val skipDynamicTheme = intent.getBooleanExtra(EXTRA_SKIP_DYNAMIC_THEME, false)
        if (!skipDynamicTheme) {
            runCatching { CairnTheme.markAmbientHost(binding.rootCrash) }
        }

        applyInsets()
        setupToolbar()
        loadCrashRecord()
        setupActions()
    }

    private fun applyInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootCrash) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.appBarLayout.updatePadding(top = bars.top)
            val baseBottomPad = (12 * resources.displayMetrics.density).toInt()
            binding.bottomActionBar.updatePadding(bottom = bars.bottom + baseBottomPad)
            insets
        }
    }

    private fun setupToolbar() {
        if (isViewOnly) {
            binding.toolbar.setTitle(R.string.crash_page_title_history)
            binding.toolbar.navigationIcon = ContextCompat.getDrawable(this, R.drawable.ic_arrow_back)
            binding.toolbar.setNavigationContentDescription(R.string.cd_back)
            binding.toolbar.setNavigationOnClickListener { finish() }
        } else {
            binding.toolbar.setTitle(R.string.crash_page_title)
            binding.toolbar.navigationIcon = null
        }

        binding.toolbar.setOnMenuItemClickListener { item ->
            if (item.itemId == R.id.action_crash_more) {
                val anchor = binding.toolbar.findViewById<View>(R.id.action_crash_more) ?: binding.toolbar
                TrackActionsHelper.createOverflowMenu(this, anchor).apply {
                    addItem(R.string.crash_action_copy_summary, iconRes = R.drawable.ic_copy) {
                        val text = currentRecord?.summary.orEmpty()
                        if (text.isNotEmpty()) {
                            copyToClipboard("Cairn Crash Summary", text)
                            CairnFeedback.showOnView(binding.rootCrash, getString(R.string.crash_copied_summary))
                        }
                    }
                    if (!isViewOnly) {
                        addItem(R.string.crash_action_restart, iconRes = R.drawable.ic_refresh) {
                            restartMainApp()
                        }
                        addDivider()
                        addItem(R.string.crash_action_exit, iconRes = R.drawable.ic_close, destructive = true) {
                            finishAffinity()
                            exitProcess(0)
                        }
                    }
                    show()
                }
                true
            } else {
                false
            }
        }
    }

    private fun loadCrashRecord() {
        val requestedPath = intent.getStringExtra(EXTRA_CRASH_DIR)
        val dir = requestedPath?.let(::File)?.takeIf { it.isDirectory }
            ?: CrashRecordStore.getLatestCrashDir(this)

        val record = dir?.let(CrashRecordStore::loadRecord)
        currentRecord = record

        if (record == null) {
            binding.textMetaTime.text = getString(R.string.crash_empty_record)
            binding.textExceptionClass.text = getString(R.string.crash_empty_record)
            binding.textExceptionMessage.text = ""
            binding.textStackTrace.text = ""
            binding.textDetailPreview.text = ""
            binding.btnExportZip.isEnabled = false
            binding.btnShareZip.isEnabled = false
            binding.btnCopyStack.isEnabled = false
            binding.btnToggleStack.isEnabled = false
            return
        }

        val m = record.meta
        binding.textMetaTime.text = "${getString(R.string.crash_label_time)}：${m.localTimeDisplay.ifBlank { m.timestampIso }}"
        binding.textMetaException.text = "${getString(R.string.crash_label_exception)}：${m.simpleName}"
        val mainTag = if (m.isMainThread) "主线程" else "后台线程"
        binding.textMetaThread.text = "${getString(R.string.crash_label_thread)}：${m.threadName} ($mainTag)"
        binding.textMetaApp.text = "${getString(R.string.crash_label_app)}：${m.appVersion} (${m.flavor})"

        binding.textExceptionClass.text = m.exceptionClass
        binding.textExceptionMessage.text = m.message.ifBlank { "(无异常描述)" }

        if (m.rootCauseClass.isNotBlank() && m.rootCauseClass != m.exceptionClass) {
            binding.textRootCause.visibility = View.VISIBLE
            val rootDetail = if (m.rootCauseMessage.isNotBlank()) {
                "${m.rootCauseClass}: ${m.rootCauseMessage}"
            } else {
                m.rootCauseClass
            }
            binding.textRootCause.text = "${getString(R.string.crash_label_root_cause)}：$rootDetail"
        } else {
            binding.textRootCause.visibility = View.GONE
        }

        binding.textStackTrace.text = record.stacktrace.ifBlank { "(无堆栈信息)" }
        updateDetailPreview(binding.tabLayoutDetail.selectedTabPosition.coerceAtLeast(0))
    }

    private fun setupActions() {
        binding.btnToggleStack.setOnClickListener {
            stackExpanded = !stackExpanded
            binding.textStackTrace.maxLines = if (stackExpanded) Int.MAX_VALUE else COLLAPSED_STACK_LINES
            binding.btnToggleStack.setText(
                if (stackExpanded) R.string.crash_collapse_stack else R.string.crash_expand_stack
            )
        }

        binding.btnCopyStack.setOnClickListener {
            val stack = currentRecord?.stacktrace.orEmpty()
            if (stack.isNotEmpty()) {
                copyToClipboard("Cairn Stack Trace", stack)
                CairnFeedback.showOnView(binding.rootCrash, getString(R.string.crash_copied_stack))
            }
        }

        runCatching {
            val primary = CairnTheme.color(this, R.color.cairn_primary)
            val secondary = CairnTheme.color(this, R.color.cairn_text_secondary)
            binding.tabLayoutDetail.setSelectedTabIndicatorColor(primary)
            binding.tabLayoutDetail.setTabTextColors(secondary, primary)
            binding.tabLayoutDetail.tabRippleColor =
                ColorStateList.valueOf(ColorUtils.setAlphaComponent(primary, 0x24))
        }
        binding.tabLayoutDetail.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) = updateDetailPreview(tab.position)
            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) = Unit
        })

        binding.btnExportZip.setOnClickListener {
            val record = currentRecord ?: return@setOnClickListener
            if (isExporting) return@setOnClickListener
            val fileName = CrashBundleZipper.buildCrashZipFileName(record.meta)
            try {
                createZipLauncher.launch(fileName)
            } catch (_: ActivityNotFoundException) {
                exportZipToFallbackDir(record, fileName)
            }
        }

        binding.btnShareZip.setOnClickListener {
            val record = currentRecord ?: return@setOnClickListener
            if (isExporting) return@setOnClickListener
            shareCrashZip(record)
        }
    }

    private fun updateDetailPreview(tabIndex: Int) {
        val record = currentRecord ?: return
        val content = when (tabIndex) {
            1 -> record.breadcrumbs.ifBlank { "(暂无操作轨迹)" }
            2 -> record.environment.ifBlank { "(暂无环境信息)" }
            else -> record.appLogs.ifBlank { "(暂无软件运行日志)" }
        }
        binding.textDetailPreview.text = content
    }

    private fun exportZipToUri(uri: Uri) {
        val record = currentRecord ?: return
        setExportBusy(true)
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val logDir = File(filesDir, "logs")
                    contentResolver.openOutputStream(uri)?.use { out ->
                        CrashBundleZipper.writeCrashZip(record.dir, logDir, out)
                    } ?: error("无法打开导出目标文件")
                }
            }
            setExportBusy(false)
            result.onSuccess {
                CairnFeedback.showOnView(binding.rootCrash, getString(R.string.crash_export_success))
            }.onFailure { err ->
                CairnFeedback.showOnView(
                    binding.rootCrash,
                    getString(R.string.crash_export_failed, err.message ?: "未知错误"),
                    longDuration = true
                )
            }
        }
    }

    private fun exportZipToFallbackDir(record: CrashRecordStore.SavedCrashRecord, fileName: String) {
        setExportBusy(true)
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val base = getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: filesDir
                    val outDir = File(base, "CairnCrashExports").apply { mkdirs() }
                    val outFile = File(outDir, fileName)
                    val logDir = File(filesDir, "logs")
                    FileOutputStream(outFile).use { fos ->
                        CrashBundleZipper.writeCrashZip(record.dir, logDir, fos)
                    }
                    outFile
                }
            }
            setExportBusy(false)
            result.onSuccess { outFile ->
                CairnFeedback.showOnView(
                    binding.rootCrash,
                    getString(R.string.crash_export_fallback, outFile.absolutePath),
                    longDuration = true
                )
            }.onFailure { err ->
                CairnFeedback.showOnView(
                    binding.rootCrash,
                    getString(R.string.crash_export_failed, err.message ?: "未知错误"),
                    longDuration = true
                )
            }
        }
    }

    private fun shareCrashZip(record: CrashRecordStore.SavedCrashRecord) {
        setExportBusy(true)
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val fileName = CrashBundleZipper.buildCrashZipFileName(record.meta)
                    val logDir = File(filesDir, "logs")
                    val zipFile = CrashBundleZipper.createShareableZipFile(cacheDir, fileName) { out ->
                        CrashBundleZipper.writeCrashZip(record.dir, logDir, out)
                    }
                    FileProvider.getUriForFile(
                        this@CrashReportActivity,
                        "${packageName}.fileprovider",
                        zipFile
                    )
                }
            }
            setExportBusy(false)
            result.onSuccess { uri ->
                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "application/zip"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_SUBJECT, "Cairn Crash Report (${record.meta.simpleName})")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(shareIntent, getString(R.string.crash_share_chooser)))
            }.onFailure { err ->
                CairnFeedback.showOnView(
                    binding.rootCrash,
                    getString(R.string.crash_export_failed, err.message ?: "未知错误"),
                    longDuration = true
                )
            }
        }
    }

    private fun setExportBusy(busy: Boolean) {
        isExporting = busy
        binding.btnExportZip.isEnabled = !busy && currentRecord != null
        binding.btnShareZip.isEnabled = !busy && currentRecord != null
    }

    private fun copyToClipboard(label: String, text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    private fun restartMainApp() {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
        if (launchIntent != null) {
            startActivity(launchIntent)
        }
        finishAffinity()
        exitProcess(0)
    }

    override fun finish() {
        super.finish()
        if (isViewOnly) {
            CairnMotion.finishSlidePage(this)
        }
    }

    companion object {
        const val EXTRA_CRASH_DIR = "extra_crash_dir"
        const val EXTRA_SKIP_DYNAMIC_THEME = "extra_skip_dynamic_theme"
        const val EXTRA_VIEW_ONLY = "extra_view_only"
        private const val COLLAPSED_STACK_LINES = 14
    }
}
