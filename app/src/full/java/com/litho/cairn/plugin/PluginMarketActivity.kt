package com.litho.cairn.plugin

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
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
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.litho.cairn.R
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.data.model.InstalledPlugin
import com.litho.cairn.databinding.ActivityPluginMarketBinding
import com.litho.cairn.databinding.ItemMarketPluginBinding
import com.litho.cairn.flavor.OnlineSourceEngine
import com.litho.cairn.ui.common.enableSeamlessEdgeToEdge
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Custom MusicFree `plugins.json` subscription market (`full` flavor only).
 * Does not embed any built-in repository URLs; users supply and manage their own subscription URLs.
 */
class PluginMarketActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPluginMarketBinding
    private lateinit var locator: CairnServiceLocator
    private lateinit var engine: OnlineSourceEngine
    private lateinit var marketRepo: PluginMarketRepository
    private lateinit var adapter: MarketPluginAdapter

    private var allCatalogItems: List<RemoteMarketPlugin> = emptyList()
    private var catalogDesc: String? = null
    private var installedList: List<InstalledPlugin> = emptyList()
    private val installingUrls = HashSet<String>()
    private var fetchJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableSeamlessEdgeToEdge()
        binding = ActivityPluginMarketBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.marketRoot) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.appBarLayout.updatePadding(top = bars.top)
            binding.marketRecyclerView.updatePadding(bottom = bars.bottom)
            insets
        }

        locator = CairnServiceLocator.get(this)
        engine = locator.flavorCapabilities.onlineSourceEngine
        marketRepo = (engine as? QuickJsPluginEngine)?.createMarketRepository()
            ?: run {
                Toast.makeText(this, "当前版本不支持订阅市场", Toast.LENGTH_SHORT).show()
                finish()
                return
            }

        binding.marketToolbar.setNavigationOnClickListener { finish() }

        adapter = MarketPluginAdapter(
            resolveState = { remote -> resolveInstallState(remote) },
            onActionClick = { remote -> installRemotePlugin(remote) }
        )
        binding.marketRecyclerView.layoutManager = LinearLayoutManager(this)
        binding.marketRecyclerView.adapter = adapter

        binding.btnAddSubscription.setOnClickListener { showAddSubscriptionDialog() }
        binding.btnManageSubscriptions.setOnClickListener { showManageSubscriptionsDialog() }
        binding.btnRefreshMarket.setOnClickListener { loadActiveSubscription(forceToast = true) }

        binding.editFilterMarket.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                applyFilterAndSubmit()
            }
        })

        lifecycleScope.launch { engine.reloadPlugins() }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                engine.plugins.collect { plugins ->
                    installedList = plugins
                    updateHeaderStats()
                    adapter.notifyDataSetChanged()
                }
            }
        }

        loadActiveSubscription(forceToast = false)
    }

    private fun getActiveSubscription(): PluginSubscription? {
        val subs = marketRepo.getSubscriptions()
        if (subs.isEmpty()) return null
        val selectedId = marketRepo.getSelectedSubscriptionId()
        return subs.firstOrNull { it.id == selectedId } ?: subs.first()
    }

    private fun loadActiveSubscription(forceToast: Boolean) {
        val subs = marketRepo.getSubscriptions()
        val active = getActiveSubscription()
        binding.btnManageSubscriptions.isEnabled = subs.isNotEmpty()

        if (active == null) {
            catalogDesc = null
            allCatalogItems = emptyList()
            binding.textSubTitle.text = "尚未添加订阅源"
            binding.textSubUrl.text = "请自行添加 MusicFree 格式的 plugins.json 订阅地址（不内置第三方链接）"
            binding.filterInputLayout.visibility = View.GONE
            binding.marketProgress.visibility = View.GONE
            updateHeaderStats()
            applyFilterAndSubmit()
            if (forceToast) {
                Toast.makeText(this, "请先点击「添加订阅」填入订阅地址", Toast.LENGTH_SHORT).show()
            }
            return
        }

        binding.textSubTitle.text = active.name
        binding.textSubUrl.text = active.url
        updateHeaderStats()

        fetchJob?.cancel()
        binding.marketProgress.visibility = View.VISIBLE
        binding.textEmptyMarket.visibility = View.GONE

        fetchJob = lifecycleScope.launch {
            val result = marketRepo.fetchCatalog(active.url)
            binding.marketProgress.visibility = View.GONE
            result.onSuccess { catalog ->
                catalogDesc = catalog.desc
                allCatalogItems = catalog.plugins
                binding.filterInputLayout.visibility =
                    if (allCatalogItems.isNotEmpty()) View.VISIBLE else View.GONE
                updateHeaderStats()
                applyFilterAndSubmit()
                if (allCatalogItems.isEmpty()) {
                    binding.textEmptyMarket.text = "该订阅源未返回有效插件条目，请检查 JSON 格式是否包含 plugins 数组"
                    binding.textEmptyMarket.visibility = View.VISIBLE
                }
            }.onFailure { err ->
                allCatalogItems = emptyList()
                binding.filterInputLayout.visibility = View.GONE
                applyFilterAndSubmit()
                binding.textEmptyMarket.text = "加载订阅失败：${err.message}"
                binding.textEmptyMarket.visibility = View.VISIBLE
            }
        }
    }

    private fun updateHeaderStats() {
        val installedCount = installedList.size
        val remoteCount = allCatalogItems.size
        val descPart = catalogDesc?.takeIf { it.isNotBlank() }?.let { "$it · " }.orEmpty()
        binding.textSubStats.text = if (remoteCount > 0) {
            "${descPart}共 $remoteCount 个可用 · 本地已安装 $installedCount 个"
        } else {
            "本地已安装 $installedCount 个音源"
        }
    }

    private fun applyFilterAndSubmit() {
        val query = binding.editFilterMarket.text?.toString()?.trim().orEmpty()
        val filtered = if (query.isEmpty()) {
            allCatalogItems
        } else {
            allCatalogItems.filter {
                it.name.contains(query, ignoreCase = true) ||
                    it.author.orEmpty().contains(query, ignoreCase = true) ||
                    it.description.orEmpty().contains(query, ignoreCase = true)
            }
        }
        adapter.submitList(filtered)
        if (allCatalogItems.isNotEmpty()) {
            binding.textEmptyMarket.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
            if (filtered.isEmpty()) {
                binding.textEmptyMarket.text = "未找到包含「$query」的插件"
            }
        } else if (getActiveSubscription() == null) {
            binding.textEmptyMarket.text = "暂无订阅内容\n点击上方「添加订阅」填入 plugins.json 链接即可拉取插件"
            binding.textEmptyMarket.visibility = View.VISIBLE
        }
    }

    private fun resolveInstallState(remote: RemoteMarketPlugin): MarketItemState {
        if (remote.url in installingUrls) return MarketItemState.INSTALLING
        val remoteFileBase = remote.url.substringAfterLast('/').substringBefore('?').substringBeforeLast('.')
        val matched = installedList.firstOrNull { installed ->
            (remote.id != null && installed.id == remote.id) ||
                installed.name.equals(remote.name, ignoreCase = true) ||
                (remoteFileBase.isNotBlank() && installed.scriptPath.endsWith("/$remoteFileBase.js", ignoreCase = true))
        } ?: return MarketItemState.NOT_INSTALLED

        val localVer = PluginMarketParser.normalizeVersionForCompare(matched.version)
        val remoteVer = PluginMarketParser.normalizeVersionForCompare(remote.version)
        return if (localVer == remoteVer) MarketItemState.INSTALLED else MarketItemState.UPDATE_AVAILABLE
    }

    private fun installRemotePlugin(remote: RemoteMarketPlugin) {
        if (remote.url in installingUrls) return
        installingUrls.add(remote.url)
        adapter.notifyDataSetChanged()

        lifecycleScope.launch {
            try {
                val res = marketRepo.installRemotePlugin(remote)
                res.onSuccess { plugin ->
                    Toast.makeText(
                        this@PluginMarketActivity,
                        "已安装「${plugin.name}」(${PluginMarketParser.formatVersionLabel(plugin.version)})",
                        Toast.LENGTH_SHORT
                    ).show()
                }.onFailure { err ->
                    if (!isFinishing && !isDestroyed) {
                        MaterialAlertDialogBuilder(this@PluginMarketActivity)
                            .setTitle("安装「${remote.name}」失败")
                            .setMessage("原因：${err.message ?: "未知错误"}\n\n脚本地址：${remote.url}")
                            .setPositiveButton(R.string.action_confirm, null)
                            .show()
                    }
                }
            } finally {
                installingUrls.remove(remote.url)
                adapter.notifyDataSetChanged()
            }
        }
    }

    private fun showAddSubscriptionDialog() {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val nameInput = EditText(this).apply {
            hint = "订阅名称（可选，例如：我的插件源）"
            isSingleLine = true
        }
        val urlInput = EditText(this).apply {
            hint = "订阅链接（https://.../plugins.json）"
            isSingleLine = true
        }
        container.addView(nameInput)
        container.addView(urlInput)

        MaterialAlertDialogBuilder(this)
            .setTitle("添加插件订阅源")
            .setView(container)
            .setPositiveButton("添加并加载") { _, _ ->
                val url = urlInput.text.toString().trim()
                val name = nameInput.text.toString().trim()
                marketRepo.saveSubscription(name, url)
                    .onSuccess {
                        binding.editFilterMarket.text?.clear()
                        loadActiveSubscription(forceToast = false)
                    }
                    .onFailure { err ->
                        Toast.makeText(this, err.message ?: "订阅地址无效", Toast.LENGTH_LONG).show()
                    }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showManageSubscriptionsDialog() {
        val subs = marketRepo.getSubscriptions()
        if (subs.isEmpty()) {
            showAddSubscriptionDialog()
            return
        }
        val active = getActiveSubscription()
        val labels = subs.map { "${it.name}\n${it.url}" }.toTypedArray()
        val checkedIdx = subs.indexOfFirst { it.id == active?.id }.coerceAtLeast(0)

        MaterialAlertDialogBuilder(this)
            .setTitle("选择或删除订阅源")
            .setSingleChoiceItems(labels, checkedIdx) { dialog, which ->
                val chosen = subs[which]
                marketRepo.setSelectedSubscriptionId(chosen.id)
                binding.editFilterMarket.text?.clear()
                dialog.dismiss()
                loadActiveSubscription(forceToast = false)
            }
            .setNeutralButton("删除当前") { _, _ ->
                if (active != null) {
                    marketRepo.deleteSubscription(active.id)
                    binding.editFilterMarket.text?.clear()
                    loadActiveSubscription(forceToast = false)
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }
}

private enum class MarketItemState {
    NOT_INSTALLED,
    INSTALLING,
    INSTALLED,
    UPDATE_AVAILABLE
}

private class MarketPluginAdapter(
    private val resolveState: (RemoteMarketPlugin) -> MarketItemState,
    private val onActionClick: (RemoteMarketPlugin) -> Unit
) : ListAdapter<RemoteMarketPlugin, MarketPluginAdapter.MarketViewHolder>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): MarketViewHolder {
        val b = ItemMarketPluginBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return MarketViewHolder(b)
    }

    override fun onBindViewHolder(holder: MarketViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class MarketViewHolder(
        private val binding: ItemMarketPluginBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: RemoteMarketPlugin) {
            binding.marketPluginName.text = item.name
            val verLabel = PluginMarketParser.formatVersionLabel(item.version)
            val authorPart = item.author?.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
            binding.marketPluginMeta.text = "$verLabel$authorPart"

            if (!item.description.isNullOrBlank()) {
                binding.marketPluginDesc.visibility = View.VISIBLE
                binding.marketPluginDesc.text = item.description
            } else {
                binding.marketPluginDesc.visibility = View.GONE
            }

            when (resolveState(item)) {
                MarketItemState.NOT_INSTALLED -> {
                    binding.btnInstallMarketPlugin.isEnabled = true
                    binding.btnInstallMarketPlugin.text = "安装"
                }
                MarketItemState.INSTALLING -> {
                    binding.btnInstallMarketPlugin.isEnabled = false
                    binding.btnInstallMarketPlugin.text = "安装中…"
                }
                MarketItemState.INSTALLED -> {
                    binding.btnInstallMarketPlugin.isEnabled = false
                    binding.btnInstallMarketPlugin.text = "已安装"
                }
                MarketItemState.UPDATE_AVAILABLE -> {
                    binding.btnInstallMarketPlugin.isEnabled = true
                    binding.btnInstallMarketPlugin.text = "更新"
                }
            }
            binding.btnInstallMarketPlugin.setOnClickListener { onActionClick(item) }
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<RemoteMarketPlugin>() {
            override fun areItemsTheSame(oldItem: RemoteMarketPlugin, newItem: RemoteMarketPlugin): Boolean =
                oldItem.url == newItem.url

            override fun areContentsTheSame(oldItem: RemoteMarketPlugin, newItem: RemoteMarketPlugin): Boolean =
                oldItem == newItem
        }
    }
}
