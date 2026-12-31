package com.litho.cairn.ui.settings

import android.content.Context
import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.widget.CompoundButtonCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.checkbox.MaterialCheckBox
import com.litho.cairn.R
import com.litho.cairn.data.settings.BackupSection
import com.litho.cairn.data.settings.BackupSectionPreview
import com.litho.cairn.data.settings.CairnConfigBackupManager
import com.litho.cairn.data.settings.ConfigBackupBundle
import com.litho.cairn.theme.CairnAlertDialogBuilder
import com.litho.cairn.theme.CairnTheme

/**
 * Shared MD2 checklist dialog for selective backup export and import.
 */
object BackupSelectionDialog {

    private enum class Mode { EXPORT, IMPORT }

    fun showExport(
        context: Context,
        bundle: ConfigBackupBundle,
        onlineEnabled: Boolean,
        onConfirm: (Set<BackupSection>) -> Unit
    ) {
        val items = CairnConfigBackupManager.inspectBundle(bundle, onlineEnabled)
            .filter { it.availableInCurrentEdition }
        show(
            context = context,
            mode = Mode.EXPORT,
            bundle = bundle,
            items = items,
            onConfirm = onConfirm
        )
    }

    fun showImport(
        context: Context,
        bundle: ConfigBackupBundle,
        onlineEnabled: Boolean,
        onConfirm: (Set<BackupSection>) -> Unit
    ) {
        val items = CairnConfigBackupManager.inspectBundle(bundle, onlineEnabled)
            .filter { it.hasData }
        show(
            context = context,
            mode = Mode.IMPORT,
            bundle = bundle,
            items = items,
            onConfirm = onConfirm
        )
    }

    private fun show(
        context: Context,
        mode: Mode,
        bundle: ConfigBackupBundle,
        items: List<BackupSectionPreview>,
        onConfirm: (Set<BackupSection>) -> Unit
    ) {
        val inflater = LayoutInflater.from(context)
        val root = inflater.inflate(R.layout.dialog_backup_selection, null)
        val metaView = root.findViewById<TextView>(R.id.tvBackupDialogSubtitle)
        val toggleAllBtn = root.findViewById<MaterialButton>(R.id.btnToggleSelectAll)
        val listContainer = root.findViewById<LinearLayout>(R.id.backupSectionList)

        val importMeta = if (mode == Mode.IMPORT) buildImportMeta(bundle) else ""
        toggleAllBtn.setTextColor(CairnTheme.color(context, R.color.cairn_primary))

        val selectableSections = items
            .filter { it.hasData && it.availableInCurrentEdition }
            .map { it.section }
            .toSet()
        val selected = LinkedHashSet<BackupSection>(selectableSections)
        val checkBoxes = LinkedHashMap<BackupSection, MaterialCheckBox>(items.size)

        val checkboxTint = ColorStateList(
            arrayOf(
                intArrayOf(-android.R.attr.state_enabled),
                intArrayOf(android.R.attr.state_checked),
                intArrayOf()
            ),
            intArrayOf(
                CairnTheme.color(context, R.color.cairn_divider),
                CairnTheme.color(context, R.color.cairn_secondary),
                CairnTheme.color(context, R.color.cairn_text_secondary)
            )
        )

        var dialogRef: AlertDialog? = null

        fun syncActions() {
            val count = selected.size
            val total = selectableSections.size
            metaView.text = if (importMeta.isNotEmpty()) importMeta else "已选 $count/$total"

            val allSelected = total > 0 && count == total
            toggleAllBtn.isEnabled = total > 0
            toggleAllBtn.alpha = if (total > 0) 1f else 0.4f
            toggleAllBtn.setText(
                if (allSelected) R.string.backup_dialog_deselect_all else R.string.backup_dialog_select_all
            )

            val positiveBtn = dialogRef?.getButton(AlertDialog.BUTTON_POSITIVE) ?: return
            val baseLabel = context.getString(
                if (mode == Mode.EXPORT) R.string.backup_dialog_action_export else R.string.backup_dialog_action_import
            )
            positiveBtn.text = if (count > 0) "$baseLabel ($count)" else baseLabel
            positiveBtn.isEnabled = count > 0
            positiveBtn.alpha = if (count > 0) 1f else 0.45f
        }

        for (item in items) {
            val row = inflater.inflate(R.layout.item_backup_section_check, listContainer, false)
            val checkBox = row.findViewById<MaterialCheckBox>(R.id.checkBackupSection)
            val titleView = row.findViewById<TextView>(R.id.tvBackupSectionTitle)
            val summaryView = row.findViewById<TextView>(R.id.tvBackupSectionSummary)

            val canSelect = item.hasData && item.availableInCurrentEdition
            titleView.text = item.title
            summaryView.text = if (!item.availableInCurrentEdition) {
                item.summary + context.getString(R.string.backup_dialog_unsupported_suffix)
            } else {
                item.summary
            }

            CompoundButtonCompat.setButtonTintList(checkBox, checkboxTint)
            checkBox.isEnabled = canSelect
            checkBox.isChecked = canSelect && item.section in selected
            row.isEnabled = canSelect
            row.alpha = if (canSelect) 1f else 0.5f

            if (canSelect) {
                checkBoxes[item.section] = checkBox
                row.setOnClickListener {
                    val nowChecked = !checkBox.isChecked
                    checkBox.isChecked = nowChecked
                    if (nowChecked) {
                        selected.add(item.section)
                    } else {
                        selected.remove(item.section)
                    }
                    syncActions()
                }
            }
            listContainer.addView(row)
        }

        toggleAllBtn.setOnClickListener {
            val selectAll = selected.size < selectableSections.size
            selected.clear()
            if (selectAll) {
                selected.addAll(selectableSections)
            }
            for ((section, box) in checkBoxes) {
                box.isChecked = section in selected
            }
            syncActions()
        }

        val dialog = CairnAlertDialogBuilder(context)
            .setTitle(
                if (mode == Mode.EXPORT) R.string.backup_dialog_export_title else R.string.backup_dialog_import_title
            )
            .setView(root)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(
                if (mode == Mode.EXPORT) R.string.backup_dialog_action_export else R.string.backup_dialog_action_import,
                null
            )
            .create()
        dialogRef = dialog

        dialog.setOnShowListener {
            syncActions()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (selected.isEmpty()) return@setOnClickListener
                val chosen = selected.toSet()
                dialog.dismiss()
                onConfirm(chosen)
            }
        }
        dialog.show()
    }

    private fun buildImportMeta(bundle: ConfigBackupBundle): String {
        val parts = ArrayList<String>(2)
        when (bundle.snapshot.edition.lowercase()) {
            "full" -> parts.add("全功能版")
            "store" -> parts.add("本地版")
        }
        val exportedAt = CairnConfigBackupManager.formatExportedAtDisplay(bundle.snapshot.exportedAt)
        if (exportedAt.isNotBlank()) {
            parts.add(exportedAt)
        }
        return parts.joinToString(" · ")
    }
}
