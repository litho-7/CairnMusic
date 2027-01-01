package com.litho.cairn.plugin

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.litho.cairn.R
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.databinding.ActivityMetadataServiceBinding
import com.litho.cairn.databinding.ItemMetadataServiceBinding
import com.litho.cairn.plugin.metadata.CustomMetadataProvider
import com.litho.cairn.plugin.metadata.MetadataServiceConfig
import com.litho.cairn.theme.CairnAlertDialogBuilder
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.ui.common.CairnFeedback
import com.litho.cairn.ui.common.CairnMotion
import com.litho.cairn.ui.common.CairnThemeControls
import com.litho.cairn.ui.common.TrackActionsHelper
import com.litho.cairn.ui.common.enableSeamlessEdgeToEdge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MetadataServiceActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMetadataServiceBinding
    private lateinit var fullEngine: FullOnlineSourceEngine
    private lateinit var adapter: MetadataServiceAdapter

    private var pendingExportJson: String? = null
    private var pendingEditorCallback: ((String) -> Unit)? = null

    private val openJsonFileLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            importJsonFromUri(uri)
        }
    }

    private val exportJsonFileLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri: Uri? ->
        val json = pendingExportJson
        pendingExportJson = null
        if (uri != null && json != null) {
            writeExportJsonToUri(uri, json)
        }
    }

    private val fullPageEditorLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = pendingEditorCallback
        pendingEditorCallback = null
        if (result.resultCode == Activity.RESULT_OK && callback != null) {
            val updated = TextEditorActivity.consumeResultText(result.data) ?: return@registerForActivityResult
            callback(updated)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableSeamlessEdgeToEdge()
        CairnMotion.configureSlidePageTarget(this)
        binding = ActivityMetadataServiceBinding.inflate(layoutInflater)
        setContentView(binding.root)
        CairnTheme.markAmbientHost(binding.metadataRoot)

        val baseFabMargin = dp(16)
        val baseListBottomPad = dp(88)
        ViewCompat.setOnApplyWindowInsetsListener(binding.metadataRoot) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.appBarLayout.updatePadding(top = bars.top)
            binding.metadataRecyclerView.updatePadding(bottom = baseListBottomPad + bars.bottom)
            binding.fabAddService.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                bottomMargin = baseFabMargin + bars.bottom
            }
            insets
        }

        val engine = CairnServiceLocator.get(this).flavorCapabilities.onlineSourceEngine
        val resolved = engine as? FullOnlineSourceEngine
        if (resolved == null) {
            finish()
            return
        }
        fullEngine = resolved

        binding.metadataToolbar.setNavigationOnClickListener { finish() }
        binding.btnExportAllServices.setOnClickListener {
            val list = fullEngine.getMetadataServices()
            if (list.isEmpty()) {
                CairnFeedback.show(this, "暂无可导出配置")
            } else {
                showExportDialog(
                    title = "导出全部（${list.size}）",
                    json = CustomMetadataProvider.exportAllConfigsJson(list),
                    fileName = "cairn_metadata_services.json",
                    hasHeaders = list.any { it.headers.isNotEmpty() }
                )
            }
        }

        adapter = MetadataServiceAdapter(
            onToggle = { cfg, enabled ->
                fullEngine.setMetadataServiceEnabled(cfg.id, enabled)
                refreshList()
            },
            onExport = { cfg ->
                val safeName = cfg.provider.ifBlank { "custom" }.replace(Regex("[^a-zA-Z0-9_-]+"), "_")
                showExportDialog(
                    title = "导出「${cfg.name}」",
                    json = CustomMetadataProvider.exportSingleConfigJson(cfg),
                    fileName = "cairn_metadata_${safeName}.json",
                    hasHeaders = cfg.headers.isNotEmpty()
                )
            },
            onEdit = { cfg -> showServiceEditorDialog(cfg) },
            onDelete = { cfg -> confirmDeleteService(cfg) }
        )
        binding.metadataRecyclerView.layoutManager = LinearLayoutManager(this)
        binding.metadataRecyclerView.adapter = adapter

        binding.btnImportJson.setOnClickListener {
            openFullPageEditor(
                title = "导入 JSON",
                hint = "单对象 / 数组 / { \"services\": [...] }",
                initialText = "",
                actionLabel = "导入"
            ) { rawJson ->
                importRawJson(rawJson)
            }
        }
        binding.btnImportJsonFile.setOnClickListener {
            openJsonFileLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
        }
        binding.fabAddService.setOnClickListener {
            showServiceEditorDialog(existing = null)
        }

        refreshList()
    }

    private fun refreshList() {
        val list = fullEngine.getMetadataServices()
        adapter.submitList(list)
        binding.textEmptyMetadata.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        val hasItems = list.isNotEmpty()
        binding.btnExportAllServices.isEnabled = hasItems
        binding.btnExportAllServices.alpha = if (hasItems) 1f else 0.38f
    }

    private fun openFullPageEditor(
        title: String,
        hint: String,
        initialText: String,
        actionLabel: String = "完成",
        onResult: (String) -> Unit
    ) {
        pendingEditorCallback = onResult
        fullPageEditorLauncher.launch(
            TextEditorActivity.createIntent(
                context = this,
                title = title,
                hint = hint,
                initialText = initialText,
                actionLabel = actionLabel
            )
        )
    }

    private fun showExportDialog(title: String, json: String, fileName: String, hasHeaders: Boolean) {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, 0)
        }

        if (hasHeaders) {
            content.addView(TextView(this).apply {
                text = "包含请求头/Cookie，请勿随意分享"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(CairnTheme.color(this@MetadataServiceActivity, R.color.cairn_text_secondary))
                setPadding(dp(24), dp(4), dp(24), dp(8))
            })
        }

        var dialogRef: AlertDialog? = null
        fun addActionRow(label: String, onClick: () -> Unit) {
            val tv = TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
            content.addView(TextView(this).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setTextColor(CairnTheme.color(this@MetadataServiceActivity, R.color.cairn_text_primary))
                gravity = Gravity.CENTER_VERTICAL
                minHeight = dp(52)
                setPadding(dp(24), dp(12), dp(24), dp(12))
                setBackgroundResource(tv.resourceId)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    dialogRef?.dismiss()
                    onClick()
                }
            }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ))
        }

        addActionRow("保存为 .json 文件") {
            pendingExportJson = json
            exportJsonFileLauncher.launch(fileName)
        }
        addActionRow("复制到剪贴板") {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("cairn_metadata_json", json))
            CairnFeedback.show(this, "已复制")
        }

        dialogRef = CairnAlertDialogBuilder(this)
            .setTitle(title)
            .setView(content)
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun writeExportJsonToUri(uri: Uri, json: String) {
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use {
                        it.write(json)
                    }
                }.isSuccess
            }
            CairnFeedback.show(this@MetadataServiceActivity, if (ok) "导出成功" else "导出失败")
        }
    }

    private fun importJsonFromUri(uri: Uri) {
        lifecycleScope.launch {
            val content = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                }.getOrNull()
            }
            if (content.isNullOrBlank()) {
                CairnFeedback.show(this@MetadataServiceActivity, "读取失败")
                return@launch
            }
            importRawJson(content)
        }
    }

    private fun importRawJson(rawJson: String) {
        fullEngine.importMetadataServicesJson(rawJson)
            .onSuccess { count ->
                refreshList()
                CairnFeedback.show(this, "已导入 $count 项")
            }
            .onFailure { err ->
                CairnFeedback.show(this, err.message ?: "导入失败", longDuration = true)
            }
    }

    private fun showServiceEditorDialog(existing: MetadataServiceConfig?) {
        var headersJson = existing?.let { CustomMetadataProvider.serializeHeaders(it.headers) }.orEmpty()
        var scriptText = existing?.script.orEmpty()

        val gap = dp(12)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, 0)
        }

        val fieldsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), 0, dp(24), dp(8))
        }

        val (nameTil, nameInput) = TrackActionsHelper.createOutlinedTextField(
            context = this,
            hint = "配置名称",
            initialText = existing?.name.orEmpty()
        )
        val (providerTil, providerInput) = TrackActionsHelper.createOutlinedTextField(
            context = this,
            hint = "服务商标识",
            initialText = existing?.provider.orEmpty()
        )
        val (urlTil, urlInput) = TrackActionsHelper.createOutlinedTextField(
            context = this,
            hint = "基础地址",
            initialText = existing?.baseUrl.orEmpty()
        )
        urlTil.placeholderText = "https://..."
        urlInput.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI

        val fieldLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        fieldsContainer.addView(nameTil, fieldLp)
        fieldsContainer.addView(providerTil, LinearLayout.LayoutParams(fieldLp).apply { topMargin = gap })
        fieldsContainer.addView(urlTil, LinearLayout.LayoutParams(fieldLp).apply { topMargin = gap })
        root.addView(fieldsContainer)

        val headersRow = addEditorNavRow(root, "请求头 / Cookie", formatHeadersSummary(headersJson)) {
            openFullPageEditor(
                title = "请求头 / Cookie",
                hint = "{\"Cookie\":\"...\"}",
                initialText = headersJson
            ) { updated ->
                headersJson = updated
                updateEditorNavSummary(it, formatHeadersSummary(headersJson))
            }
        }
        val scriptRow = addEditorNavRow(root, "解析脚本 (JS)", formatScriptSummary(scriptText)) {
            openFullPageEditor(
                title = "解析脚本 (JS)",
                hint = "module.exports = { async search(...) {} };",
                initialText = scriptText
            ) { updated ->
                scriptText = updated
                updateEditorNavSummary(it, formatScriptSummary(scriptText))
            }
        }
        updateEditorNavSummary(headersRow, formatHeadersSummary(headersJson))
        updateEditorNavSummary(scriptRow, formatScriptSummary(scriptText))

        val dialog = CairnAlertDialogBuilder(this)
            .setTitle(if (existing == null) "添加服务" else "编辑服务")
            .setView(root)
            .setPositiveButton(R.string.action_confirm) { _, _ ->
                fullEngine.upsertMetadataService(
                    existingId = existing?.id,
                    name = nameInput.text?.toString().orEmpty(),
                    provider = providerInput.text?.toString().orEmpty(),
                    rawUrl = urlInput.text?.toString().orEmpty(),
                    rawHeadersJson = headersJson,
                    rawScript = scriptText
                )
                    .onSuccess {
                        refreshList()
                        CairnFeedback.show(this, "已保存")
                    }
                    .onFailure { err ->
                        CairnFeedback.show(this, err.message ?: "保存失败", longDuration = true)
                    }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .create()
        dialog.setOnShowListener {
            CairnThemeControls.applyTextInputStyle(nameTil, nameInput, this)
            CairnThemeControls.applyTextInputStyle(providerTil, providerInput, this)
            CairnThemeControls.applyTextInputStyle(urlTil, urlInput, this)
        }
        dialog.show()
    }

    private fun addEditorNavRow(
        parent: LinearLayout,
        title: String,
        summary: String,
        onClick: (TextView) -> Unit
    ): TextView {
        val tv = TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(24), dp(8), dp(16), dp(8))
            setBackgroundResource(tv.resourceId)
            isClickable = true
            isFocusable = true
        }
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        textCol.addView(TextView(this).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(CairnTheme.color(this@MetadataServiceActivity, R.color.cairn_text_primary))
        })
        val summaryView = TextView(this).apply {
            text = summary
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(CairnTheme.color(this@MetadataServiceActivity, R.color.cairn_text_secondary))
        }
        textCol.addView(summaryView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(2) })

        row.addView(textCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_chevron_right)
            imageTintList = CairnTheme.colorStateList(this@MetadataServiceActivity, R.color.cairn_text_secondary)
            contentDescription = null
        }, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginStart = dp(12) })

        row.setOnClickListener { onClick(summaryView) }
        parent.addView(row, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        return summaryView
    }

    private fun updateEditorNavSummary(summaryView: TextView, text: String) {
        summaryView.text = text
    }

    private fun formatHeadersSummary(rawJson: String): String {
        val count = CustomMetadataProvider.parseHeadersJson(rawJson).getOrNull()?.size ?: 0
        return when {
            rawJson.isBlank() -> "未配置"
            count > 0 -> "$count 项"
            else -> "格式待检查"
        }
    }

    private fun formatScriptSummary(script: String): String {
        val len = script.trim().length
        return if (len == 0) "未配置" else "$len 字符"
    }

    private fun confirmDeleteService(cfg: MetadataServiceConfig) {
        CairnAlertDialogBuilder(this)
            .setTitle("删除服务")
            .setMessage("确认删除「${cfg.name}」？")
            .setPositiveButton(R.string.action_delete) { _, _ ->
                fullEngine.deleteMetadataService(cfg.id)
                refreshList()
                CairnFeedback.show(this, "已删除")
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun finish() {
        super.finish()
        CairnMotion.finishSlidePage(this)
    }
}

private class MetadataServiceAdapter(
    private val onToggle: (MetadataServiceConfig, Boolean) -> Unit,
    private val onExport: (MetadataServiceConfig) -> Unit,
    private val onEdit: (MetadataServiceConfig) -> Unit,
    private val onDelete: (MetadataServiceConfig) -> Unit
) : ListAdapter<MetadataServiceConfig, MetadataServiceAdapter.VH>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemMetadataServiceBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(getItem(position))
    }

    inner class VH(private val binding: ItemMetadataServiceBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(item: MetadataServiceConfig) {
            binding.serviceProviderBadge.text = item.provider.ifBlank { "custom" }
            binding.serviceName.text = item.name
            if (item.baseUrl.isBlank()) {
                binding.serviceUrl.visibility = View.GONE
            } else {
                binding.serviceUrl.visibility = View.VISIBLE
                binding.serviceUrl.text = item.baseUrl
            }
            val modeParts = buildList {
                add(if (item.hasScript) "JS 脚本" else "JSON 接口")
                if (item.headers.isNotEmpty()) add("${item.headers.size} 项请求头")
            }
            binding.serviceMeta.text = modeParts.joinToString(" · ")

            binding.switchServiceEnabled.setOnCheckedChangeListener(null)
            binding.switchServiceEnabled.isChecked = item.enabled
            binding.switchServiceEnabled.setOnCheckedChangeListener { _, isChecked ->
                onToggle(item, isChecked)
            }

            binding.root.setOnClickListener { onEdit(item) }
            binding.btnExportService.setOnClickListener { onExport(item) }
            binding.btnEditService.setOnClickListener { onEdit(item) }
            binding.btnDeleteService.setOnClickListener { onDelete(item) }
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<MetadataServiceConfig>() {
            override fun areItemsTheSame(oldItem: MetadataServiceConfig, newItem: MetadataServiceConfig): Boolean =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: MetadataServiceConfig, newItem: MetadataServiceConfig): Boolean =
                oldItem == newItem
        }
    }
}
