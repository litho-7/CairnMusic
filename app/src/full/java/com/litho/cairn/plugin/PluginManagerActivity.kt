package com.litho.cairn.plugin

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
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
import com.litho.cairn.data.model.PluginLoginStatus
import com.litho.cairn.databinding.ActivityPluginManagerBinding
import com.litho.cairn.databinding.ItemPluginBinding
import com.litho.cairn.flavor.OnlineSourceEngine
import com.litho.cairn.ui.common.enableSeamlessEdgeToEdge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * JS audio source plugin manager (`full` flavor only).
 * Supports importing `.js` files via SAF, pasting raw JS scripts, installing the sample plugin,
 * configuring per-plugin `userVariables` (`env`), and selecting preferred online audio quality.
 */
class PluginManagerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPluginManagerBinding
    private lateinit var locator: CairnServiceLocator
    private val loginStatuses = LinkedHashMap<String, PluginLoginStatus>()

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
        binding = ActivityPluginManagerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.pluginRoot) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.appBarLayout.updatePadding(top = bars.top)
            binding.pluginRecyclerView.updatePadding(bottom = bars.bottom)
            insets
        }

        locator = CairnServiceLocator.get(this)
        val engine = locator.flavorCapabilities.onlineSourceEngine

        binding.pluginToolbar.setNavigationOnClickListener { finish() }

        binding.cardPluginMarket.setOnClickListener {
            startActivity(Intent(this, PluginMarketActivity::class.java))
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
            onLogin = { plugin ->
                PluginLoginDialog(
                    context = this,
                    scope = lifecycleScope,
                    engine = engine,
                    plugin = plugin,
                    initialStatus = loginStatuses[plugin.id],
                    onStatusChanged = { updated ->
                        if (updated != null) {
                            loginStatuses[plugin.id] = updated
                        } else {
                            loginStatuses.remove(plugin.id)
                        }
                        adapterRef?.updateLoginStatuses(loginStatuses)
                    }
                ).show()
            },
            onConfig = { plugin ->
                showPluginEnvDialog(plugin, engine)
            },
            onDelete = { plugin ->
                MaterialAlertDialogBuilder(this)
                    .setTitle("删除插件")
                    .setMessage("确认删除音源插件「${plugin.name}」吗？")
                    .setPositiveButton(R.string.action_delete) { _, _ ->
                        lifecycleScope.launch {
                            loginStatuses.remove(plugin.id)
                            engine.uninstallPlugin(plugin.id)
                        }
                    }
                    .setNegativeButton(R.string.action_cancel, null)
                    .show()
            }
        )
        adapterRef = adapter

        binding.pluginRecyclerView.layoutManager = LinearLayoutManager(this)
        binding.pluginRecyclerView.adapter = adapter

        binding.btnImportFile.setOnClickListener {
            openJsFileLauncher.launch(arrayOf("text/javascript", "application/javascript", "text/plain", "*/*"))
        }

        binding.btnPasteScript.setOnClickListener {
            showPasteScriptDialog()
        }

        binding.btnInstallSample.setOnClickListener {
            lifecycleScope.launch {
                val sample = engine.getSamplePluginScript()
                engine.installPluginScript(sample, "cairn_demo_source.js")
                    .onSuccess {
                        Toast.makeText(this@PluginManagerActivity, "已安装示例插件：${it.name}", Toast.LENGTH_SHORT).show()
                    }
                    .onFailure {
                        Toast.makeText(this@PluginManagerActivity, "安装失败：${it.message}", Toast.LENGTH_LONG).show()
                    }
            }
        }

        lifecycleScope.launch { engine.reloadPlugins() }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                engine.plugins.collect { plugins ->
                    adapter.submitList(plugins)
                    binding.textEmptyPlugins.visibility = if (plugins.isEmpty()) View.VISIBLE else View.GONE
                    refreshLoginStatuses(plugins, engine, adapter)
                }
            }
        }
    }

    private var adapterRef: PluginAdapter? = null

    private fun refreshLoginStatuses(
        plugins: List<InstalledPlugin>,
        engine: OnlineSourceEngine,
        adapter: PluginAdapter
    ) {
        val loginCapable = plugins.filter { it.capabilities.supportsLogin }
        if (loginCapable.isEmpty()) return
        lifecycleScope.launch {
            for (plugin in loginCapable) {
                val status = engine.getLoginStatus(plugin.id)
                if (status != null) {
                    loginStatuses[plugin.id] = status
                }
            }
            adapter.updateLoginStatuses(loginStatuses)
        }
    }

    private fun showQualityPickerDialog(engine: OnlineSourceEngine) {
        val keys = arrayOf(
            OnlineSourceEngine.QUALITY_LOW,
            OnlineSourceEngine.QUALITY_STANDARD,
            OnlineSourceEngine.QUALITY_HIGH,
            OnlineSourceEngine.QUALITY_SUPER
        )
        val labels = arrayOf("流畅 (128k)", "标准 (320k)", "高品质 (SQ)", "无损 (HR/Super)")
        val current = engine.getPreferredQuality()
        val checkedIndex = keys.indexOf(current).coerceAtLeast(1)

        MaterialAlertDialogBuilder(this)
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
            OnlineSourceEngine.QUALITY_HIGH -> "高品质 (SQ)"
            OnlineSourceEngine.QUALITY_SUPER -> "无损 (HR/Super)"
            else -> "标准 (320k)"
        }
    }

    private fun showPluginEnvDialog(plugin: InstalledPlugin, engine: OnlineSourceEngine) {
        lifecycleScope.launch {
            val currentEnv = engine.getPluginEnv(plugin.id)
            val pad = (16 * resources.displayMetrics.density).toInt()
            val container = LinearLayout(this@PluginManagerActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, pad / 2, pad, pad / 2)
            }
            val inputs = LinkedHashMap<String, EditText>()
            for (variable in plugin.userVariables) {
                val label = TextView(this@PluginManagerActivity).apply {
                    text = if (variable.name != variable.key) "${variable.name} (${variable.key})" else variable.name
                    textSize = 13f
                    setPadding(0, pad / 2, 0, 4)
                }
                val input = EditText(this@PluginManagerActivity).apply {
                    hint = variable.hint.ifBlank { "输入 ${variable.key}" }
                    setText(currentEnv[variable.key].orEmpty())
                    textSize = 13f
                }
                inputs[variable.key] = input
                container.addView(label)
                container.addView(input)
            }
            val scroll = ScrollView(this@PluginManagerActivity).apply { addView(container) }

            MaterialAlertDialogBuilder(this@PluginManagerActivity)
                .setTitle("配置「${plugin.name}」")
                .setView(scroll)
                .setPositiveButton("保存") { _, _ ->
                    val values = inputs.mapValues { (_, et) -> et.text.toString().trim() }
                    lifecycleScope.launch {
                        engine.setPluginEnv(plugin.id, values)
                        Toast.makeText(this@PluginManagerActivity, "已保存插件配置", Toast.LENGTH_SHORT).show()
                    }
                }
                .setNegativeButton(R.string.action_cancel, null)
                .show()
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
                Toast.makeText(this@PluginManagerActivity, "无法读取脚本文件", Toast.LENGTH_SHORT).show()
                return@launch
            }
            locator.flavorCapabilities.onlineSourceEngine.installPluginScript(script, fileName)
                .onSuccess { plugin ->
                    Toast.makeText(this@PluginManagerActivity, "已安装插件：${plugin.name}", Toast.LENGTH_SHORT).show()
                }
                .onFailure { error ->
                    Toast.makeText(this@PluginManagerActivity, "插件校验失败：${error.message}", Toast.LENGTH_LONG).show()
                }
        }
    }

    private fun showPasteScriptDialog() {
        val engine = locator.flavorCapabilities.onlineSourceEngine
        val input = EditText(this).apply {
            hint = "粘贴 Cairn / MusicFree JS 音源插件脚本…"
            minLines = 8
            maxLines = 14
            textSize = 12f
            val pad = (14 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("粘贴 JS 插件代码")
            .setView(input)
            .setPositiveButton("安装") { _, _ ->
                val script = input.text.toString()
                lifecycleScope.launch {
                    engine.installPluginScript(script, null)
                        .onSuccess { plugin ->
                            Toast.makeText(this@PluginManagerActivity, "已安装插件：${plugin.name}", Toast.LENGTH_SHORT).show()
                        }
                        .onFailure { error ->
                            Toast.makeText(this@PluginManagerActivity, "安装失败：${error.message}", Toast.LENGTH_LONG).show()
                        }
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun resolveDisplayName(uri: Uri): String? {
        return contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }
}

private class PluginAdapter(
    private val onToggle: (InstalledPlugin, Boolean) -> Unit,
    private val onLogin: (InstalledPlugin) -> Unit,
    private val onConfig: (InstalledPlugin) -> Unit,
    private val onDelete: (InstalledPlugin) -> Unit
) : ListAdapter<InstalledPlugin, PluginAdapter.PluginViewHolder>(DIFF) {

    private var loginStatuses: Map<String, PluginLoginStatus> = emptyMap()

    fun updateLoginStatuses(statuses: Map<String, PluginLoginStatus>) {
        loginStatuses = HashMap(statuses)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PluginViewHolder {
        val binding = ItemPluginBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return PluginViewHolder(binding)
    }

    override fun onBindViewHolder(holder: PluginViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class PluginViewHolder(
        private val binding: ItemPluginBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(plugin: InstalledPlugin) {
            binding.pluginName.text = plugin.name
            binding.pluginMeta.text = "v${plugin.version} · ${plugin.author} · ${plugin.id}"
            binding.pluginDesc.text = plugin.description.ifBlank { "JS 音源插件" }

            val supportsLogin = plugin.capabilities.supportsLogin
            binding.btnLoginPlugin.visibility = if (supportsLogin) View.VISIBLE else View.GONE
            binding.btnLoginPlugin.setOnClickListener { onLogin(plugin) }
            if (supportsLogin) {
                val st = loginStatuses[plugin.id]
                binding.pluginAccountStatus.visibility = View.VISIBLE
                binding.pluginAccountStatus.text = when {
                    st?.loggedIn == true -> {
                        val name = st.nickname?.takeIf { it.isNotBlank() }
                            ?: st.userId
                            ?: "已登录"
                        if (!st.summary.isNullOrBlank()) "已登录 · $name (${st.summary})" else "已登录 · $name"
                    }
                    else -> "未登录 · 点击右侧账号图标登录"
                }
            } else if (plugin.capabilities.supportsLxSource) {
                val sourcesLabel = if (plugin.capabilities.lxSources.isNotEmpty()) {
                    plugin.capabilities.lxSources.joinToString(" / ")
                } else {
                    "通用平台"
                }
                binding.pluginAccountStatus.visibility = View.VISIBLE
                binding.pluginAccountStatus.text = "LX 换链音源 · 支持平台: $sourcesLabel"
            } else {
                binding.pluginAccountStatus.visibility = View.GONE
            }

            binding.btnConfigPlugin.visibility = if (plugin.userVariables.isNotEmpty()) View.VISIBLE else View.GONE
            binding.btnConfigPlugin.setOnClickListener { onConfig(plugin) }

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
