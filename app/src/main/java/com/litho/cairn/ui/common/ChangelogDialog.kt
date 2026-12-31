package com.litho.cairn.ui.common

import android.app.Activity
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.widget.TextViewCompat
import com.litho.cairn.R
import com.litho.cairn.data.changelog.ChangelogEntry
import com.litho.cairn.data.changelog.ChangelogStore
import com.litho.cairn.databinding.DialogChangelogPreviewBinding
import com.litho.cairn.theme.CairnAlertDialogBuilder
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.ui.settings.ChangelogActivity

/**
 * Post-upgrade dialog displaying key release highlights with a shortcut to [ChangelogActivity].
 */
object ChangelogDialog {

    fun showIfUpgraded(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        val entry = ChangelogStore.resolveUpgradeEntryToShow(activity) ?: return
        showPreview(activity, entry)
    }

    fun showPreview(activity: Activity, entry: ChangelogEntry) {
        if (activity.isFinishing || activity.isDestroyed) return
        val binding = DialogChangelogPreviewBinding.inflate(LayoutInflater.from(activity))

        val primaryColor = CairnTheme.color(activity, R.color.cairn_primary)
        val textPrimary = CairnTheme.color(activity, R.color.cairn_text_primary)
        val textSecondary = CairnTheme.color(activity, R.color.cairn_text_secondary)

        if (entry.date.isNotBlank()) {
            binding.textPreviewDate.text = entry.date
            binding.textPreviewDate.setTextColor(textSecondary)
            binding.textPreviewDate.visibility = View.VISIBLE
        }
        if (entry.summary.isNotBlank()) {
            binding.textPreviewSummary.text = entry.summary
            binding.textPreviewSummary.setTextColor(textPrimary)
            binding.textPreviewSummary.visibility = View.VISIBLE
        }

        val highlights = entry.previewHighlights(maxCount = 4)
        val container = binding.previewHighlightsContainer
        if (highlights.isEmpty()) {
            container.visibility = View.GONE
        } else {
            container.visibility = View.VISIBLE
            val bodyStyle = resolveAttr(activity, com.google.android.material.R.attr.textAppearanceBody2)
            val topGap = dpToPxInt(activity, 4f)
            val bulletGap = dpToPxInt(activity, 8f)
            val lineSpacing = dpToPx(activity, 4f)

            highlights.forEachIndexed { index, text ->
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        if (index > 0) topMargin = topGap
                    }
                }
                val bullet = TextView(activity).apply {
                    this.text = "•"
                    TextViewCompat.setTextAppearance(this, bodyStyle)
                    setTextColor(primaryColor)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        marginEnd = bulletGap
                    }
                }
                val body = TextView(activity).apply {
                    this.text = text
                    TextViewCompat.setTextAppearance(this, bodyStyle)
                    setTextColor(textSecondary)
                    setLineSpacing(lineSpacing, 1.0f)
                    layoutParams = LinearLayout.LayoutParams(
                        0,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        1f
                    )
                }
                row.addView(bullet)
                row.addView(body)
                container.addView(row)
            }
        }

        val dialog = CairnAlertDialogBuilder(activity)
            .setTitle(activity.getString(R.string.changelog_dialog_title, entry.versionName))
            .setView(binding.root)
            .setPositiveButton(R.string.changelog_dialog_view_full) { _, _ ->
                ChangelogStore.markCurrentVersionSeen(activity)
                CairnMotion.startSlidePage(activity, ChangelogActivity.createIntent(activity))
            }
            .setNegativeButton(R.string.changelog_dialog_dismiss) { _, _ ->
                ChangelogStore.markCurrentVersionSeen(activity)
            }
            .setOnCancelListener {
                ChangelogStore.markCurrentVersionSeen(activity)
            }
            .create()

        dialog.show()
    }

    private fun resolveAttr(activity: Activity, attrRes: Int): Int {
        val out = TypedValue()
        activity.theme.resolveAttribute(attrRes, out, true)
        return out.resourceId
    }

    private fun dpToPx(activity: Activity, dp: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, activity.resources.displayMetrics)

    private fun dpToPxInt(activity: Activity, dp: Float): Int = dpToPx(activity, dp).toInt()
}
