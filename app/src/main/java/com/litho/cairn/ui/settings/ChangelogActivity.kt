package com.litho.cairn.ui.settings

import android.content.Context
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.core.widget.TextViewCompat
import com.litho.cairn.BuildConfig
import com.litho.cairn.R
import com.litho.cairn.data.changelog.ChangelogEntry
import com.litho.cairn.data.changelog.ChangelogParser
import com.litho.cairn.data.changelog.ChangelogStore
import com.litho.cairn.databinding.ActivityChangelogBinding
import com.litho.cairn.databinding.ItemChangelogEntryBinding
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.ui.common.CairnMotion
import com.litho.cairn.ui.common.enableSeamlessEdgeToEdge

/**
 * Dedicated MD2 screen displaying bundled release history from `assets/changelog.json`.
 */
class ChangelogActivity : AppCompatActivity() {

    private lateinit var binding: ActivityChangelogBinding
    private var entries: List<ChangelogEntry> = emptyList()

    private val themeListener = CairnTheme.Listener {
        renderEntries()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableSeamlessEdgeToEdge()
        CairnMotion.configureSlidePageTarget(this)
        binding = ActivityChangelogBinding.inflate(layoutInflater)
        setContentView(binding.root)
        CairnTheme.markAmbientHost(binding.rootChangelog)

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootChangelog) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.appBarLayout.updatePadding(top = bars.top)
            binding.scrollChangelog.updatePadding(bottom = bars.bottom)
            insets
        }

        binding.toolbar.setNavigationOnClickListener { finish() }

        entries = ChangelogStore.loadEntries(this)
        ChangelogStore.markCurrentVersionSeen(this)
        renderEntries()
        CairnTheme.addListener(themeListener)
    }

    private fun renderEntries() {
        val container = binding.changelogListContainer
        val emptyView = binding.textChangelogEmpty
        container.removeAllViews()
        container.addView(emptyView)

        if (entries.isEmpty()) {
            emptyView.visibility = View.VISIBLE
            return
        }
        emptyView.visibility = View.GONE

        val inflater = LayoutInflater.from(this)
        val primaryColor = CairnTheme.color(this, R.color.cairn_primary)
        val onPrimaryColor = CairnTheme.color(this, R.color.cairn_on_primary)
        val textPrimary = CairnTheme.color(this, R.color.cairn_text_primary)
        val textSecondary = CairnTheme.color(this, R.color.cairn_text_secondary)
        val dividerColor = CairnTheme.color(this, R.color.cairn_divider)
        val badgeCornerRadius = dpToPx(999f)

        entries.forEach { entry ->
            val cardBinding = ItemChangelogEntryBinding.inflate(inflater, container, false)
            cardBinding.textChangelogVersion.text = getString(R.string.changelog_version_format, entry.versionName)
            cardBinding.textChangelogVersion.setTextColor(textPrimary)

            val isCurrent = ChangelogParser.isCurrentVersion(
                entry = entry,
                currentVersionCode = BuildConfig.VERSION_CODE,
                currentVersionName = BuildConfig.VERSION_NAME
            )
            if (isCurrent) {
                cardBinding.textChangelogCurrentBadge.visibility = View.VISIBLE
                cardBinding.textChangelogCurrentBadge.setTextColor(onPrimaryColor)
                cardBinding.textChangelogCurrentBadge.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = badgeCornerRadius
                    setColor(primaryColor)
                }
            } else {
                cardBinding.textChangelogCurrentBadge.visibility = View.GONE
            }

            if (entry.date.isNotBlank()) {
                cardBinding.textChangelogDate.text = entry.date
                cardBinding.textChangelogDate.setTextColor(textSecondary)
                cardBinding.textChangelogDate.visibility = View.VISIBLE
            } else {
                cardBinding.textChangelogDate.visibility = View.GONE
            }

            if (entry.summary.isNotBlank()) {
                cardBinding.textChangelogSummary.text = entry.summary
                cardBinding.textChangelogSummary.setTextColor(textSecondary)
                cardBinding.textChangelogSummary.visibility = View.VISIBLE
            } else {
                cardBinding.textChangelogSummary.visibility = View.GONE
            }

            cardBinding.dividerChangelogEntry.setBackgroundColor(dividerColor)
            val sectionsContainer = cardBinding.changelogSectionsContainer
            if (entry.sections.isEmpty()) {
                cardBinding.dividerChangelogEntry.visibility = View.GONE
                sectionsContainer.visibility = View.GONE
            } else {
                cardBinding.dividerChangelogEntry.visibility = View.VISIBLE
                sectionsContainer.visibility = View.VISIBLE
                entry.sections.forEachIndexed { sectionIndex, section ->
                    val header = TextView(this).apply {
                        text = section.title
                        TextViewCompat.setTextAppearance(this, resolveAttr(com.google.android.material.R.attr.textAppearanceSubtitle2))
                        setTextColor(primaryColor)
                        val topMargin = if (sectionIndex == 0) dpToPxInt(4f) else dpToPxInt(12f)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply {
                            this.topMargin = topMargin
                            bottomMargin = dpToPxInt(4f)
                        }
                    }
                    sectionsContainer.addView(header)

                    section.items.forEach { itemText ->
                        sectionsContainer.addView(buildBulletRow(itemText, primaryColor, textPrimary))
                    }
                }
            }

            container.addView(cardBinding.root)
        }
    }

    private fun buildBulletRow(text: String, bulletColor: Int, textColor: Int): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dpToPxInt(4f)
            }
        }
        val bullet = TextView(this).apply {
            this.text = "•"
            TextViewCompat.setTextAppearance(this, resolveAttr(com.google.android.material.R.attr.textAppearanceBody2))
            setTextColor(bulletColor)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dpToPxInt(8f)
            }
        }
        val body = TextView(this).apply {
            this.text = text
            TextViewCompat.setTextAppearance(this, resolveAttr(com.google.android.material.R.attr.textAppearanceBody2))
            setTextColor(textColor)
            setLineSpacing(dpToPx(4f), 1.0f)
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            )
        }
        row.addView(bullet)
        row.addView(body)
        return row
    }

    private fun resolveAttr(attrRes: Int): Int {
        val out = TypedValue()
        theme.resolveAttribute(attrRes, out, true)
        return out.resourceId
    }

    private fun dpToPx(dp: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, resources.displayMetrics)

    private fun dpToPxInt(dp: Float): Int = dpToPx(dp).toInt()

    override fun onDestroy() {
        CairnTheme.removeListener(themeListener)
        super.onDestroy()
    }

    override fun finish() {
        super.finish()
        CairnMotion.finishSlidePage(this)
    }

    companion object {
        fun createIntent(context: Context): Intent =
            Intent(context, ChangelogActivity::class.java)
    }
}
