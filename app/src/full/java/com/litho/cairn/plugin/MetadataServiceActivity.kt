package com.litho.cairn.plugin

import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.litho.cairn.R
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.databinding.ActivityMetadataServiceBinding
import com.litho.cairn.databinding.ItemMetadataServiceBinding
import com.litho.cairn.plugin.metadata.MetadataServiceConfig
import com.litho.cairn.theme.CairnAlertDialogBuilder
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.ui.common.CairnFeedback
import com.litho.cairn.ui.common.CairnMotion
import com.litho.cairn.ui.common.TrackActionsHelper
import com.litho.cairn.ui.common.enableSeamlessEdgeToEdge

class MetadataServiceActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMetadataServiceBinding
    private lateinit var fullEngine: FullOnlineSourceEngine
    private lateinit var adapter: MetadataServiceAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableSeamlessEdgeToEdge()
        CairnMotion.configureSlidePageTarget(this)
        binding = ActivityMetadataServiceBinding.inflate(layoutInflater)
        setContentView(binding.root)
        CairnTheme.markAmbientHost(binding.metadataRoot)

        val baseFabMargin = (16 * resources.displayMetrics.density).toInt()
        val baseListBottomPad = (88 * resources.displayMetrics.density).toInt()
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

        adapter = MetadataServiceAdapter(
            onToggle = { cfg, enabled ->
                fullEngine.setMetadataServiceEnabled(cfg.id, enabled)
                refreshList()
            },
            onEdit = { cfg -> showServiceEditorDialog(cfg) },
            onDelete = { cfg -> confirmDeleteService(cfg) }
        )
        binding.metadataRecyclerView.layoutManager = LinearLayoutManager(this)
        binding.metadataRecyclerView.adapter = adapter

        binding.fabAddService.setOnClickListener {
            showServiceEditorDialog(existing = null)
        }

        refreshList()
    }

    private fun refreshList() {
        val list = fullEngine.getMetadataServices()
        adapter.submitList(list)
        binding.textEmptyMetadata.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun showServiceEditorDialog(existing: MetadataServiceConfig?) {
        val density = resources.displayMetrics.density
        val hPad = (24 * density).toInt()
        val topPad = (16 * density).toInt()
        val bottomPad = (8 * density).toInt()
        val gap = (16 * density).toInt()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(hPad, topPad, hPad, bottomPad)
        }

        val (nameTil, nameInput) = TrackActionsHelper.createOutlinedTextField(
            context = this,
            hint = "配置名称",
            initialText = existing?.name.orEmpty()
        )
        nameTil.placeholderText = "如：自建搜索服务"
        val (providerTil, providerInput) = TrackActionsHelper.createOutlinedTextField(
            context = this,
            hint = "服务商标识",
            initialText = existing?.provider.orEmpty()
        )
        providerTil.placeholderText = "如：custom"
        val (urlTil, urlInput) = TrackActionsHelper.createOutlinedTextField(
            context = this,
            hint = "服务地址",
            initialText = existing?.baseUrl.orEmpty()
        )
        urlTil.placeholderText = "https://..."
        urlInput.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI

        val fieldLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        container.addView(nameTil, fieldLp)
        container.addView(providerTil, LinearLayout.LayoutParams(fieldLp).apply { topMargin = gap })
        container.addView(urlTil, LinearLayout.LayoutParams(fieldLp).apply { topMargin = gap })

        CairnAlertDialogBuilder(this)
            .setTitle(if (existing == null) "添加元数据服务" else "编辑元数据服务")
            .setView(container)
            .setPositiveButton(R.string.action_confirm) { _, _ ->
                val name = nameInput.text?.toString().orEmpty()
                val provider = providerInput.text?.toString().orEmpty()
                val url = urlInput.text?.toString().orEmpty()
                fullEngine.upsertMetadataService(existing?.id, name, provider, url)
                    .onSuccess {
                        refreshList()
                        CairnFeedback.show(this, if (existing == null) "已添加服务卡片" else "已更新服务卡片")
                    }
                    .onFailure { err ->
                        CairnFeedback.show(this, err.message ?: "保存失败", longDuration = true)
                    }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun confirmDeleteService(cfg: MetadataServiceConfig) {
        CairnAlertDialogBuilder(this)
            .setTitle("删除元数据服务")
            .setMessage("确认删除「${cfg.name}」吗？")
            .setPositiveButton(R.string.action_delete) { _, _ ->
                fullEngine.deleteMetadataService(cfg.id)
                refreshList()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    override fun finish() {
        super.finish()
        CairnMotion.finishSlidePage(this)
    }
}

private class MetadataServiceAdapter(
    private val onToggle: (MetadataServiceConfig, Boolean) -> Unit,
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
            binding.serviceUrl.text = item.baseUrl

            binding.switchServiceEnabled.setOnCheckedChangeListener(null)
            binding.switchServiceEnabled.isChecked = item.enabled
            binding.switchServiceEnabled.setOnCheckedChangeListener { _, isChecked ->
                onToggle(item, isChecked)
            }

            binding.root.setOnClickListener { onEdit(item) }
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
