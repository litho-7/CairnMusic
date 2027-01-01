package com.litho.cairn.plugin

import com.litho.cairn.theme.CairnAlertDialogBuilder
import com.litho.cairn.theme.CairnBottomSheetDialog
import com.litho.cairn.theme.cairnThemed

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipDrawable
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.litho.cairn.R
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.data.model.InstalledPlugin
import com.litho.cairn.data.model.MusicPlatform
import com.litho.cairn.databinding.ActivityPluginManagerBinding
import com.litho.cairn.databinding.ItemHubSourceBinding
import com.litho.cairn.databinding.ItemPluginBinding
import com.litho.cairn.databinding.SheetSourceHubBinding
import com.litho.cairn.flavor.OnlineSourceEngine
import com.litho.cairn.plugin.lx.LxProtocolParser
import com.litho.cairn.ui.common.CairnFeedback
import com.litho.cairn.ui.common.CairnMotion
import com.litho.cairn.ui.common.CairnThemeControls
import com.litho.cairn.ui.common.TrackActionsHelper
import com.litho.cairn.ui.common.enableSeamlessEdgeToEdge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * LX Music 2.0 custom source manager (`full` flavor only).
 * Supports importing from aggregator repository URLs, direct `.js` URLs, and local `.js` files,
 * toggling active sources, managing fallback priority order, and inspecting supported platform badges.
 */
class PluginManagerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPluginManagerBinding
    private lateinit var locator: CairnServiceLocator

    private val openJsFileLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            importScriptFromUri(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableSeamlessEdgeToEdge()
        CairnMotion.configureSlidePageTarget(this)
        binding = ActivityPluginManagerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        CairnTheme.markAmbientHost(binding.pluginRoot)

        ViewCompat.setOnApplyWindowInsetsListener(binding.pluginRoot) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.appBarLayout.updatePadding(top = bars.top)
            binding.pluginRecyclerView.updatePadding(bottom = bars.bottom)
            insets
        }

        locator = CairnServiceLocator.get(this)
        val engine = locator.flavorCapabilities.onlineSourceEngine

        binding.pluginToolbar.setNavigationOnClickListener { finish() }

        updateMetadataEndpointSummary(engine)
        binding.cardMetadataEndpoint.setOnClickListener {
            CairnMotion.startSlidePage(this, Intent(this, MetadataServiceActivity::class.java))
        }

        updateQualitySummary(engine.getPreferredQuality())
        binding.cardQualitySelector.setOnClickListener {
            showQualityPickerDialog(engine)
        }

        val adapter = PluginAdapter(
            onToggle = { plugin, enabled ->
                lifecycleScope.launch {
                    engine.setPluginEnabled(plugin.id, enabled)
                }
            },
            onMoveUp = { plugin ->
                lifecycleScope.launch {
                    engine.movePluginPriority(plugin.id, -1)
                }
            },
            onMoveDown = { plugin ->
                lifecycleScope.launch {
                    engine.movePluginPriority(plugin.id, +1)
                }
            },
            onDelete = { plugin ->
                CairnAlertDialogBuilder(this)
                    .setTitle("删除音源")
                    .setMessage("确认删除 LX 音源「${plugin.name}」吗？")
                    .setPositiveButton(R.string.action_delete) { _, _ ->
                        lifecycleScope.launch {
                            engine.uninstallPlugin(plugin.id)
                        }
                    }
                    .setNegativeButton(R.string.action_cancel, null)
                    .show()
            }
        )

        binding.pluginRecyclerView.layoutManager = LinearLayoutManager(this)
        binding.pluginRecyclerView.adapter = adapter

        binding.btnImportRepo.setOnClickListener {
            showSourceHubSheet(engine)
        }

        binding.btnImportUrl.setOnClickListener {
            showImportDirectUrlDialog(engine)
        }

        binding.btnImportFile.setOnClickListener {
            openJsFileLauncher.launch(arrayOf("text/javascript", "application/javascript", "text/plain", "*/*"))
        }

        lifecycleScope.launch { engine.reloadPlugins() }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                engine.plugins.collect { plugins ->
                    adapter.submitList(plugins)
                    val empty = plugins.isEmpty()
                    binding.textEmptyPlugins.visibility = if (empty) View.VISIBLE else View.GONE
                    binding.textPriorityHint.visibility = if (empty) View.GONE else View.VISIBLE
                }
            }
        }
    }

    private fun showSourceHubSheet(engine: OnlineSourceEngine) {
        val fullEngine = engine as? FullOnlineSourceEngine ?: return
        val hubRepo = fullEngine.createSourceHubRepository()
        val sheet = CairnBottomSheetDialog(this).cairnThemed()
        val sheetBinding = SheetSourceHubBinding.inflate(layoutInflater)
        sheet.setContentView(sheetBinding.root)

        val hubAdapter = HubSourceAdapter(
            isInstalled = { remote ->
                val remoteUrls = remote.allUrls.toSet()
                val remoteKeys = remoteUrls.map(SourceHubParser::canonicalUrlKey).toSet()
                val remoteNameKey = SourceHubParser.canonicalNameKey(remote.name)
                engine.plugins.value.any { installed ->
                    val installedUrl = installed.sourceUrl
                    (installedUrl != null && (installedUrl in remoteUrls || SourceHubParser.canonicalUrlKey(installedUrl) in remoteKeys)) ||
                        (remoteNameKey != null && installed.name.equals(remote.name, ignoreCase = true))
                }
            },
            onInstall = { remote, markDone ->
                lifecycleScope.launch {
                    try {
                        hubRepo.installRemoteSource(remote)
                            .onSuccess { plugin ->
                                val msg = if (plugin.name.equals(remote.name, ignoreCase = true)) {
                                    "已导入音源：${plugin.name}"
                                } else {
                                    "已导入音源：${plugin.name}（仓库项：${remote.name}）"
                                }
                                if (sheet.isShowing) {
                                    sheetBinding.textHubStatus.text = msg
                                    CairnFeedback.showOnView(sheetBinding.root, msg)
                                } else {
                                    CairnFeedback.show(this@PluginManagerActivity, msg)
                                }
                            }
                            .onFailure { err ->
                                val msg = "导入失败：${LxProtocolParser.cleanJsErrorMessage(err.message)}"
                                if (sheet.isShowing) {
                                    sheetBinding.textHubStatus.text = msg
                                    CairnFeedback.showOnView(sheetBinding.root, msg, longDuration = true)
                                } else {
                                    CairnFeedback.show(this@PluginManagerActivity, msg, longDuration = true)
                                }
                            }
                    } finally {
                        markDone()
                    }
                }
            }
        )
        sheetBinding.recyclerHubSources.layoutManager = LinearLayoutManager(this)
        sheetBinding.recyclerHubSources.adapter = hubAdapter

        val pluginsSyncJob = lifecycleScope.launch {
            engine.plugins.collect {
                if (hubAdapter.itemCount > 0) {
                    hubAdapter.notifyDataSetChanged()
                }
            }
        }

        var currentRepo: SourceHubRepo? = null
        var catalogLoadJob: Job? = null

        fun formatCatalogSummary(catalog: RemoteSourceHubCatalog, cacheNote: String? = null): String {
            if (catalog.sources.isEmpty()) {
                return "未在该仓库中解析到可用的 .js 音源链接"
            }
            val title = catalog.title?.let { "$it · " }.orEmpty()
            val dedupSuffix = if (catalog.deduplicatedCount > 0) {
                "（已合并 ${catalog.deduplicatedCount} 条备用/重复链接）"
            } else {
                ""
            }
            val cacheSuffix = cacheNote?.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
            return "${title}共解析到 ${catalog.sources.size} 个音源$dedupSuffix$cacheSuffix"
        }

        fun loadRepoCatalog(repo: SourceHubRepo, forceRefresh: Boolean = false) {
            currentRepo = repo
            hubRepo.setSelectedRepoId(repo.id)
            catalogLoadJob?.cancel()
            catalogLoadJob = lifecycleScope.launch {
                val cached = hubRepo.getCachedCatalog(repo.url)
                if (cached != null) {
                    hubAdapter.submitList(cached.catalog.sources)
                    val ageText = hubRepo.formatCacheAge(cached.fetchedAtMs)
                    if (!forceRefresh && hubRepo.isCacheFresh(cached)) {
                        sheetBinding.hubProgress.visibility = View.GONE
                        sheetBinding.textHubStatus.text = formatCatalogSummary(
                            cached.catalog,
                            cacheNote = "缓存于 $ageText"
                        )
                        return@launch
                    }
                    sheetBinding.hubProgress.visibility = View.VISIBLE
                    sheetBinding.textHubStatus.text = if (forceRefresh) {
                        "正在刷新 ${repo.name}…"
                    } else {
                        "已加载缓存（$ageText），正在后台更新…"
                    }
                } else {
                    hubAdapter.submitList(emptyList())
                    sheetBinding.hubProgress.visibility = View.VISIBLE
                    sheetBinding.textHubStatus.text = "正在拉取 ${repo.name}…"
                }

                hubRepo.fetchCatalog(repo.url)
                    .onSuccess { catalog ->
                        if (currentRepo?.id != repo.id) return@onSuccess
                        sheetBinding.hubProgress.visibility = View.GONE
                        hubAdapter.submitList(catalog.sources)
                        sheetBinding.textHubStatus.text = formatCatalogSummary(catalog)
                    }
                    .onFailure { err ->
                        if (currentRepo?.id != repo.id) return@onFailure
                        sheetBinding.hubProgress.visibility = View.GONE
                        if (cached != null) {
                            val ageText = hubRepo.formatCacheAge(cached.fetchedAtMs)
                            sheetBinding.textHubStatus.text =
                                "刷新失败，已显示缓存（$ageText）：${err.message}"
                        } else {
                            hubAdapter.submitList(emptyList())
                            sheetBinding.textHubStatus.text = "加载失败：${err.message}"
                        }
                    }
            }
        }

        fun renderRepos(autoLoadSelected: Boolean) {
            val repos = hubRepo.getRepos()
            sheetBinding.chipGroupRepos.removeAllViews()
            if (repos.isEmpty()) {
                currentRepo = null
                hubAdapter.submitList(emptyList())
                sheetBinding.btnRefreshRepo.visibility = View.GONE
                sheetBinding.btnDeleteRepo.visibility = View.GONE
                sheetBinding.textHubStatus.text = "点击右上角「添加仓库」，输入汇总仓库 JSON / GitHub / Markdown 链接"
                return
            }
            sheetBinding.btnRefreshRepo.visibility = View.VISIBLE
            sheetBinding.btnDeleteRepo.visibility = View.VISIBLE

            val selectedId = hubRepo.getSelectedRepoId() ?: repos.first().id
            val selectedRepo = repos.firstOrNull { it.id == selectedId } ?: repos.first()

            for (repo in repos) {
                val chip = Chip(this).apply {
                    id = View.generateViewId()
                    setChipDrawable(
                        ChipDrawable.createFromAttributes(
                            this@PluginManagerActivity,
                            null,
                            0,
                            com.google.android.material.R.style.Widget_MaterialComponents_Chip_Choice
                        )
                    )
                    CairnThemeControls.applyChoiceChipStyle(this, this@PluginManagerActivity)
                    text = repo.name
                    isCheckable = true
                    isChecked = repo.id == selectedRepo.id
                    setOnClickListener {
                        loadRepoCatalog(repo)
                    }
                    setOnLongClickListener {
                        showEditRepoDialog(
                            hubRepo = hubRepo,
                            repo = repo,
                            feedbackHostView = sheetBinding.root,
                            onUpdated = { updated, urlChanged ->
                                val isSelected = currentRepo?.id == updated.id
                                if (isSelected) {
                                    currentRepo = updated
                                }
                                renderRepos(autoLoadSelected = false)
                                if (isSelected && urlChanged) {
                                    loadRepoCatalog(updated, forceRefresh = true)
                                }
                            }
                        )
                        true
                    }
                }
                sheetBinding.chipGroupRepos.addView(chip)
            }
            if (autoLoadSelected) {
                loadRepoCatalog(selectedRepo)
            }
        }

        sheetBinding.btnAddRepo.setOnClickListener {
            showAddRepoDialog(hubRepo, sheetBinding.root) {
                renderRepos(autoLoadSelected = true)
            }
        }
        sheetBinding.btnRefreshRepo.setOnClickListener {
            currentRepo?.let { loadRepoCatalog(it, forceRefresh = true) }
        }
        sheetBinding.btnDeleteRepo.setOnClickListener {
            val target = currentRepo ?: return@setOnClickListener
            CairnAlertDialogBuilder(this)
                .setTitle("删除仓库")
                .setMessage("确认移除汇总仓库「${target.name}」吗？")
                .setPositiveButton(R.string.action_delete) { _, _ ->
                    catalogLoadJob?.cancel()
                    hubRepo.deleteRepo(target.id)
                    renderRepos(autoLoadSelected = true)
                }
                .setNegativeButton(R.string.action_cancel, null)
                .show()
        }

        sheet.setOnDismissListener {
            catalogLoadJob?.cancel()
            catalogLoadJob = null
            pluginsSyncJob.cancel()
        }

        renderRepos(autoLoadSelected = true)
        sheet.show()
    }

    private fun showAddRepoDialog(
        hubRepo: SourceHubRepository,
        feedbackHostView: View,
        onAdded: () -> Unit
    ) {
        val density = resources.displayMetrics.density
        val hPad = (24 * density).toInt()
        val topPad = (16 * density).toInt()
        val bottomPad = (8 * density).toInt()
        val gap = (16 * density).toInt()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(hPad, topPad, hPad, bottomPad)
        }
        val (tilName, inputName) = TrackActionsHelper.createOutlinedTextField(this, "仓库名称（可选）")
        val (tilUrl, inputUrl) = TrackActionsHelper.createOutlinedTextField(
            this,
            "汇总仓库 URL"
        )
        tilUrl.placeholderText = "JSON / GitHub / README.md"
        inputUrl.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        container.addView(
            tilName,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        container.addView(
            tilUrl,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = gap }
        )

        val dialog = CairnAlertDialogBuilder(this)
            .setTitle("添加音乐源汇总仓库")
            .setView(container)
            .setPositiveButton(R.string.action_confirm) { _, _ ->
                val url = inputUrl.text?.toString()?.trim().orEmpty()
                if (url.isEmpty()) return@setPositiveButton
                if (SourceHubParser.isDirectJsUrl(url)) {
                    lifecycleScope.launch {
                        locator.flavorCapabilities.onlineSourceEngine.installPluginFromUrl(url)
                            .onSuccess { plugin ->
                                CairnFeedback.showOnView(feedbackHostView, "已直接导入音源：${plugin.name}")
                            }
                            .onFailure { err ->
                                CairnFeedback.showOnView(
                                    feedbackHostView,
                                    "导入失败：${err.message}",
                                    longDuration = true
                                )
                            }
                    }
                    return@setPositiveButton
                }
                hubRepo.saveRepo(inputName.text?.toString().orEmpty(), url)
                    .onSuccess { onAdded() }
                    .onFailure { err ->
                        CairnFeedback.showOnView(
                            feedbackHostView,
                            err.message ?: "添加失败",
                            longDuration = true
                        )
                    }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .create()
        dialog.setOnShowListener {
            CairnThemeControls.applyTextInputStyle(tilName, inputName, this)
            CairnThemeControls.applyTextInputStyle(tilUrl, inputUrl, this)
        }
        dialog.show()
    }

    private fun showEditRepoDialog(
        hubRepo: SourceHubRepository,
        repo: SourceHubRepo,
        feedbackHostView: View,
        onUpdated: (updated: SourceHubRepo, urlChanged: Boolean) -> Unit
    ) {
        val density = resources.displayMetrics.density
        val hPad = (24 * density).toInt()
        val topPad = (16 * density).toInt()
        val bottomPad = (8 * density).toInt()
        val gap = (16 * density).toInt()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(hPad, topPad, hPad, bottomPad)
        }
        val (tilName, inputName) = TrackActionsHelper.createOutlinedTextField(
            context = this,
            hint = "仓库名称",
            initialText = repo.name,
            singleLine = true
        )
        val (tilUrl, inputUrl) = TrackActionsHelper.createOutlinedTextField(
            context = this,
            hint = "汇总仓库 URL",
            initialText = repo.url,
            singleLine = false
        )
        inputUrl.inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_VARIATION_URI or
            InputType.TYPE_TEXT_FLAG_MULTI_LINE
        inputUrl.maxLines = 4
        container.addView(
            tilName,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        container.addView(
            tilUrl,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = gap }
        )

        val dialog = CairnAlertDialogBuilder(this)
            .setTitle("编辑汇总仓库")
            .setView(container)
            .setPositiveButton("保存") { _, _ ->
                val newName = inputName.text?.toString().orEmpty()
                val newUrl = inputUrl.text?.toString()?.trim().orEmpty()
                if (newUrl.isEmpty()) {
                    CairnFeedback.showOnView(feedbackHostView, "仓库链接不能为空")
                    return@setPositiveButton
                }
                val urlChanged = !newUrl.equals(repo.url, ignoreCase = true)
                hubRepo.updateRepo(repo.id, newName, newUrl)
                    .onSuccess { updated ->
                        CairnFeedback.showOnView(feedbackHostView, "已更新汇总仓库：${updated.name}")
                        onUpdated(updated, urlChanged)
                    }
                    .onFailure { err ->
                        CairnFeedback.showOnView(
                            feedbackHostView,
                            err.message ?: "保存失败",
                            longDuration = true
                        )
                    }
            }
            .setNeutralButton("复制链接") { _, _ ->
                val urlToCopy = inputUrl.text?.toString()?.trim().orEmpty().ifEmpty { repo.url }
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("source_hub_url", urlToCopy))
                CairnFeedback.showOnView(feedbackHostView, "已复制仓库链接")
            }
            .setNegativeButton(R.string.action_cancel, null)
            .create()
        dialog.setOnShowListener {
            CairnThemeControls.applyTextInputStyle(tilName, inputName, this)
            CairnThemeControls.applyTextInputStyle(tilUrl, inputUrl, this)
        }
        dialog.show()
    }

    private fun showImportDirectUrlDialog(engine: OnlineSourceEngine) {
        val (container, input, inputLayout) = TrackActionsHelper.createOutlinedInputView(
            context = this,
            hint = "LX 2.0 音源 .js 直链"
        )
        input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        val dialog = CairnAlertDialogBuilder(this)
            .setTitle("从直链导入 .js 音源")
            .setView(container)
            .setPositiveButton("导入") { _, _ ->
                val url = input.text?.toString()?.trim().orEmpty()
                if (url.isEmpty()) return@setPositiveButton
                CairnFeedback.show(this, "正在下载并校验音源…")
                lifecycleScope.launch {
                    engine.installPluginFromUrl(url)
                        .onSuccess { plugin ->
                            CairnFeedback.show(this@PluginManagerActivity, "已导入音源：${plugin.name}")
                        }
                        .onFailure { error ->
                            CairnFeedback.show(
                                this@PluginManagerActivity,
                                "导入失败：${LxProtocolParser.cleanJsErrorMessage(error.message)}",
                                longDuration = true
                            )
                        }
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .create()
        dialog.setOnShowListener {
            CairnThemeControls.applyTextInputStyle(inputLayout, input, this)
        }
        dialog.show()
    }

    override fun onResume() {
        super.onResume()
        if (::locator.isInitialized) {
            updateMetadataEndpointSummary(locator.flavorCapabilities.onlineSourceEngine)
        }
    }

    private fun updateMetadataEndpointSummary(engine: OnlineSourceEngine) {
        val services = (engine as? FullOnlineSourceEngine)?.getMetadataServices().orEmpty()
        binding.textMetadataEndpointSummary.text = if (services.isEmpty()) {
            "未配置"
        } else {
            "已启用 ${services.count { it.enabled }} / ${services.size}"
        }
    }

    private fun showQualityPickerDialog(engine: OnlineSourceEngine) {
        val keys = arrayOf(
            OnlineSourceEngine.QUALITY_LOW,
            OnlineSourceEngine.QUALITY_STANDARD,
            OnlineSourceEngine.QUALITY_HIGH,
            OnlineSourceEngine.QUALITY_SUPER
        )
        val labels = arrayOf("流畅 (128k)", "标准 (320k)", "高品质 (FLAC)", "至臻母带 (Hi-Res)")
        val current = engine.getPreferredQuality()
        val checkedIndex = keys.indexOf(current).coerceAtLeast(1)

        CairnAlertDialogBuilder(this)
            .setTitle("默认在线音质")
            .setSingleChoiceItems(labels, checkedIndex) { dialog, which ->
                val selected = keys[which]
                engine.setPreferredQuality(selected)
                updateQualitySummary(selected)
                dialog.dismiss()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun updateQualitySummary(quality: String) {
        binding.textQualitySummary.text = when (quality) {
            OnlineSourceEngine.QUALITY_LOW -> "流畅 (128k)"
            OnlineSourceEngine.QUALITY_HIGH -> "高品质 (FLAC)"
            OnlineSourceEngine.QUALITY_SUPER -> "至臻母带 (Hi-Res)"
            else -> "标准 (320k)"
        }
    }

    private fun importScriptFromUri(uri: Uri) {
        lifecycleScope.launch {
            val fileName = resolveDisplayName(uri)
            val script = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                }.getOrNull()
            }
            if (script.isNullOrBlank()) {
                CairnFeedback.show(this@PluginManagerActivity, "无法读取脚本文件")
                return@launch
            }
            locator.flavorCapabilities.onlineSourceEngine.installPluginScript(script, fileName)
                .onSuccess { plugin ->
                    CairnFeedback.show(this@PluginManagerActivity, "已导入音源：${plugin.name}")
                }
                .onFailure { error ->
                    CairnFeedback.show(
                        this@PluginManagerActivity,
                        "音源校验失败：${LxProtocolParser.cleanJsErrorMessage(error.message)}",
                        longDuration = true
                    )
                }
        }
    }

    override fun finish() {
        super.finish()
        CairnMotion.finishSlidePage(this)
    }

    private fun resolveDisplayName(uri: Uri): String? {
        return contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }
}

private class PluginAdapter(
    private val onToggle: (InstalledPlugin, Boolean) -> Unit,
    private val onMoveUp: (InstalledPlugin) -> Unit,
    private val onMoveDown: (InstalledPlugin) -> Unit,
    private val onDelete: (InstalledPlugin) -> Unit
) : ListAdapter<InstalledPlugin, PluginAdapter.PluginViewHolder>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PluginViewHolder {
        val binding = ItemPluginBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return PluginViewHolder(binding)
    }

    override fun onBindViewHolder(holder: PluginViewHolder, position: Int) {
        holder.bind(getItem(position), position, itemCount)
    }

    inner class PluginViewHolder(
        private val binding: ItemPluginBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(plugin: InstalledPlugin, position: Int, totalCount: Int) {
            val ctx = binding.root.context
            binding.pluginPriorityBadge.text = "#${position + 1}"
            binding.pluginName.text = plugin.name
            binding.pluginMeta.text = "v${plugin.version} · ${plugin.author}"
            binding.pluginDesc.text = plugin.description.ifBlank { "LX 2.0 自定义音源" }

            binding.layoutPlatformTags.removeAllViews()
            val density = ctx.resources.displayMetrics.density
            val hPad = (8 * density).toInt()
            val vPad = (2 * density).toInt()
            val endMargin = (8 * density).toInt()
            for (platformCode in plugin.supportedPlatforms.take(5)) {
                val badge = TextView(ctx).apply {
                    text = MusicPlatform.displayName(platformCode)
                    textSize = 12f
                    setTextColor(CairnTheme.color(ctx, R.color.cairn_badge_online_text))
                    setBackgroundResource(R.drawable.bg_badge_online)
                    setPadding(hPad, vPad, hPad, vPad)
                    val lp = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = endMargin }
                    layoutParams = lp
                }
                binding.layoutPlatformTags.addView(badge)
            }

            binding.btnMoveUp.isEnabled = position > 0
            binding.btnMoveUp.alpha = if (position > 0) 1f else 0.38f
            binding.btnMoveUp.setOnClickListener { onMoveUp(plugin) }

            binding.btnMoveDown.isEnabled = position < totalCount - 1
            binding.btnMoveDown.alpha = if (position < totalCount - 1) 1f else 0.38f
            binding.btnMoveDown.setOnClickListener { onMoveDown(plugin) }

            binding.switchEnabled.setOnCheckedChangeListener(null)
            binding.switchEnabled.isChecked = plugin.enabled
            binding.switchEnabled.setOnCheckedChangeListener { _, isChecked ->
                onToggle(plugin, isChecked)
            }

            binding.btnDeletePlugin.setOnClickListener { onDelete(plugin) }
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<InstalledPlugin>() {
            override fun areItemsTheSame(oldItem: InstalledPlugin, newItem: InstalledPlugin): Boolean =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: InstalledPlugin, newItem: InstalledPlugin): Boolean =
                oldItem == newItem
        }
    }
}

private class HubSourceAdapter(
    private val isInstalled: (RemoteLxSource) -> Boolean,
    private val onInstall: (RemoteLxSource, () -> Unit) -> Unit
) : ListAdapter<RemoteLxSource, HubSourceAdapter.VH>(DIFF) {

    // Track in-flight imports by canonical source key so RecyclerView recycling preserves
    // the "导入中" state and never mutates a recycled ViewHolder bound to another source.
    private val installingKeys = HashSet<String>()

    private fun notifyItemChangedByKey(key: String) {
        val index = currentList.indexOfFirst { SourceHubParser.canonicalUrlKey(it.url) == key }
        if (index >= 0) {
            notifyItemChanged(index)
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemHubSourceBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(getItem(position))
    }

    inner class VH(private val binding: ItemHubSourceBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(item: RemoteLxSource) {
            val key = SourceHubParser.canonicalUrlKey(item.url)
            binding.hubSourceName.text = item.name
            val metaParts = buildList {
                item.version?.takeIf { it.isNotBlank() }?.let { add("v$it") }
                item.author?.takeIf { it.isNotBlank() }?.let { add(it) }
                if (item.platforms.isNotEmpty()) {
                    add(item.platforms.joinToString("/") { MusicPlatform.shortBadge(it) })
                }
                if (item.backupUrls.isNotEmpty()) {
                    add("${item.allUrls.size} 条线路")
                }
            }
            binding.hubSourceMeta.text = if (metaParts.isNotEmpty()) {
                metaParts.joinToString(" · ")
            } else {
                item.url
            }

            val isInstalling = key in installingKeys
            val installed = isInstalled(item)
            binding.btnInstallHubSource.isEnabled = !isInstalling
            binding.btnInstallHubSource.text = when {
                isInstalling -> "导入中"
                installed -> "更新"
                else -> "导入"
            }
            binding.btnInstallHubSource.setOnClickListener {
                if (!installingKeys.add(key)) return@setOnClickListener
                notifyItemChangedByKey(key)
                onInstall(item) {
                    installingKeys.remove(key)
                    notifyItemChangedByKey(key)
                }
            }
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<RemoteLxSource>() {
            override fun areItemsTheSame(oldItem: RemoteLxSource, newItem: RemoteLxSource): Boolean =
                SourceHubParser.canonicalUrlKey(oldItem.url) == SourceHubParser.canonicalUrlKey(newItem.url)

            override fun areContentsTheSame(oldItem: RemoteLxSource, newItem: RemoteLxSource): Boolean =
                oldItem == newItem
        }
    }
}
