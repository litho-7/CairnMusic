package com.litho.cairn.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.litho.cairn.BuildConfig
import com.litho.cairn.R
import com.litho.cairn.databinding.ActivityAboutBinding
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnTypography
import com.litho.cairn.ui.common.CairnFeedback
import com.litho.cairn.ui.common.CairnMotion
import com.litho.cairn.ui.common.enableSeamlessEdgeToEdge

/**
 * Dedicated MD2 screen displaying Cairn version metadata, edition info, and build details.
 */
class AboutActivity : AppCompatActivity() {

    private lateinit var binding: ActivityAboutBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableSeamlessEdgeToEdge()
        CairnMotion.configureSlidePageTarget(this)
        binding = ActivityAboutBinding.inflate(layoutInflater)
        setContentView(binding.root)
        CairnTheme.markAmbientHost(binding.rootAbout)

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootAbout) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.appBarLayout.updatePadding(top = bars.top)
            binding.scrollAbout.updatePadding(bottom = bars.bottom)
            insets
        }

        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.imgAboutLogo.setTag(R.id.cairn_theme_skip, true)
        binding.dividerAboutTop.setBackgroundColor(CairnTheme.color(this, R.color.cairn_divider))
        CairnTypography.markRole(binding.textAboutAppName, CairnTypography.Role.SERIF_DISPLAY)
        if (savedInstanceState == null) {
            binding.textAboutAppName.holdHiddenForEntrance()
        }

        val edition = if (BuildConfig.IS_FULL) "Full" else "Store"
        val channelLabel = if (BuildConfig.VERSION_CHANNEL == "stable") "" else " · ${BuildConfig.VERSION_CHANNEL}"
        binding.textAboutVersion.text = "版本 ${BuildConfig.VERSION_NAME} ($edition$channelLabel)"

        buildInfoRows(edition)
    }

    override fun onEnterAnimationComplete() {
        super.onEnterAnimationComplete()
        val title = binding.textAboutAppName
        if (title.getLocalVisibleRect(Rect())) {
            title.revealHeldEntrance(durationMs = 420L)
        } else {
            title.cancelReveal()
        }
    }

    override fun onStop() {
        binding.textAboutAppName.cancelReveal()
        super.onStop()
    }

    private fun buildInfoRows(edition: String) {
        val container = binding.aboutListContainer
        SettingsUi.addHeader(container, "版本信息")
        val versionText = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE} · $edition · ${BuildConfig.VERSION_CHANNEL})"
        val versionRow = SettingsUi.addRow(
            container = container,
            iconRes = R.drawable.ic_info_outline,
            title = "应用版本",
            summary = "$versionText\nCommit ${BuildConfig.GIT_COMMIT}",
            showChevron = false
        ) {}
        versionRow.root.setOnLongClickListener {
            copyText("version", "$versionText · ${BuildConfig.GIT_COMMIT}")
            true
        }

        SettingsUi.addRow(
            container = container,
            iconRes = R.drawable.ic_history,
            title = getString(R.string.changelog_title),
            summary = getString(R.string.changelog_entry_summary),
            showChevron = true
        ) {
            CairnMotion.startSlidePage(this, ChangelogActivity.createIntent(this))
        }

        SettingsUi.addDivider(container)
        SettingsUi.addHeader(container, "项目与支持")
        val githubRow = SettingsUi.addRow(
            container = container,
            iconRes = R.drawable.ic_explore,
            title = "GitHub 仓库",
            summary = GITHUB_URL,
            showChevron = true
        ) {
            openExternalUrl(GITHUB_URL)
        }
        githubRow.root.setOnLongClickListener {
            copyText("github", GITHUB_URL)
            true
        }

        val afdianRow = SettingsUi.addRow(
            container = container,
            iconRes = R.drawable.ic_favorite_border,
            title = "爱发电",
            summary = AFDIAN_URL,
            showChevron = true
        ) {
            openExternalUrl(AFDIAN_URL)
        }
        afdianRow.root.setOnLongClickListener {
            copyText("afdian", AFDIAN_URL)
            true
        }

        SettingsUi.addRow(
            container = container,
            iconRes = R.drawable.ic_bug_report,
            title = "诊断与日志",
            summary = "查看运行日志与导出崩溃报告",
            showChevron = true
        ) {
            CairnMotion.startSlidePage(this, DiagnosticsActivity.createIntent(this))
        }

        SettingsUi.addDivider(container)
        SettingsUi.addHeader(container, "运行环境")
        val envText = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ${Build.SUPPORTED_ABIS.firstOrNull().orEmpty()}"
        val envRow = SettingsUi.addRow(
            container = container,
            iconRes = R.drawable.ic_settings,
            title = "系统版本",
            summary = envText,
            showChevron = false
        ) {}
        envRow.root.setOnLongClickListener {
            copyText("env", envText)
            true
        }
    }

    private fun openExternalUrl(url: String) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        runCatching {
            startActivity(intent)
        }.onFailure {
            copyText("url", url)
        }
    }

    private fun copyText(label: String, text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText(label, text))
        CairnFeedback.show(this, "已复制：$text")
    }

    override fun finish() {
        super.finish()
        CairnMotion.finishSlidePage(this)
    }

    companion object {
        private const val GITHUB_URL = "https://github.com/litho-7/CairnMusic"
        private const val AFDIAN_URL = "https://ifdian.net/a/litho_7"

        fun createIntent(context: Context): Intent =
            Intent(context, AboutActivity::class.java)
    }
}
