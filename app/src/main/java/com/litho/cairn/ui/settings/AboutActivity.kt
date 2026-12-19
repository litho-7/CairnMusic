package com.litho.cairn.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.litho.cairn.BuildConfig
import com.litho.cairn.R
import com.litho.cairn.databinding.ActivityAboutBinding
import com.litho.cairn.theme.CairnTheme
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

        val edition = if (BuildConfig.IS_FULL) "Full" else "Store"
        binding.textAboutVersion.text = "版本 ${BuildConfig.VERSION_NAME} ($edition)"

        buildInfoRows(edition)
    }

    private fun buildInfoRows(edition: String) {
        val container = binding.aboutListContainer
        SettingsUi.addHeader(container, "版本信息")
        SettingsUi.addRow(
            container = container,
            iconRes = R.drawable.ic_info_outline,
            title = "应用版本",
            summary = "${BuildConfig.VERSION_NAME}（Build ${BuildConfig.VERSION_CODE} · $edition）",
            showChevron = false
        ) {
            copyText("version", "${BuildConfig.VERSION_NAME} ($edition)")
        }
        SettingsUi.addRow(
            container = container,
            iconRes = R.drawable.ic_copy,
            title = "包名",
            summary = BuildConfig.APPLICATION_ID,
            showChevron = false
        ) {
            copyText("package", BuildConfig.APPLICATION_ID)
        }
        SettingsUi.addRow(
            container = container,
            iconRes = R.drawable.ic_history,
            title = "构建提交",
            summary = BuildConfig.GIT_COMMIT,
            showChevron = false
        ) {
            copyText("commit", BuildConfig.GIT_COMMIT)
        }

        SettingsUi.addDivider(container)
        SettingsUi.addHeader(container, "说明")
        SettingsUi.addRow(
            container = container,
            iconRes = R.drawable.ic_library_music,
            title = "设计原则",
            summary = "严格遵循 Material Design 2 规范，支持运行时动态主题与双风味物理隔离",
            showChevron = false
        ) {}
        SettingsUi.addRow(
            container = container,
            iconRes = R.drawable.ic_lyrics,
            title = "歌词与播放",
            summary = "基于 Media3 ExoPlayer，支持 .yrc / .lrc / 内嵌逐字与双语译文歌词",
            showChevron = false
        ) {}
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
        fun createIntent(context: Context): Intent =
            Intent(context, AboutActivity::class.java)
    }
}
