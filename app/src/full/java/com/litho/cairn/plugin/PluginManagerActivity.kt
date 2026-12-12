package com.litho.cairn.plugin

import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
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
import com.litho.cairn.databinding.ActivityPluginManagerBinding
import com.litho.cairn.databinding.ItemPluginBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * JS audio source plugin manager (`full` flavor only).
 * Supports importing `.js` files via SAF, pasting raw JS scripts, or installing the sample plugin.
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
        enableEdgeToEdge()
        binding = ActivityPluginManagerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.pluginRoot) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        locator = CairnServiceLocator.get(this)
        val engine = locator.flavorCapabilities.onlineSourceEngine

        binding.pluginToolbar.setNavigationOnClickListener { finish() }

        val adapter = PluginAdapter(
            onToggle = { plugin, enabled ->
                lifecycleScope.launch {
                    engine.setPluginEnabled(plugin.id, enabled)
                }
            },
            onDelete = { plugin ->
                MaterialAlertDialogBuilder(this)
                    .setTitle("删除插件")
                    .setMessage("确认删除音源插件「${plugin.name}」吗？")
                    .setPositiveButton(R.string.action_delete) { _, _ ->
                        lifecycleScope.launch { engine.uninstallPlugin(plugin.id) }
                    }
                    .setNegativeButton(R.string.action_cancel, null)
                    .show()
            }
        )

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
                }
            }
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
            hint = "粘贴 QZMusic / Cairn 格式 JS 音源插件脚本…"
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
    private val onDelete: (InstalledPlugin) -> Unit
) : ListAdapter<InstalledPlugin, PluginAdapter.PluginViewHolder>(DIFF) {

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
