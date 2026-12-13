package com.litho.cairn.ui.settings

import com.litho.cairn.theme.CairnAlertDialogBuilder
import com.litho.cairn.theme.CairnTheme

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.format.Formatter
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.litho.cairn.BuildConfig
import com.litho.cairn.R
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.databinding.ActivitySettingsBinding
import com.litho.cairn.player.WaveformDisplayMode
import com.litho.cairn.ui.common.CairnFeedback
import com.litho.cairn.ui.common.CairnMotion
import com.litho.cairn.ui.common.enableSeamlessEdgeToEdge
import com.litho.cairn.ui.me.MeFragment
import com.litho.cairn.ui.player.LyricStyleDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Dedicated settings screen launched from the Me tab toolbar.
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var locator: CairnServiceLocator
    private var themeBinder: ThemeSettingsBinder? = null

    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val granted = results[requiredAudioPermission()] == true || hasAudioPermission()
        if (granted) {
            triggerLocalScan()
        } else {
            CairnFeedback.show(this, "未授予音频读取权限，无法扫描本地音乐")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableSeamlessEdgeToEdge()
        CairnMotion.configureSlidePageTarget(this)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        CairnTheme.markAmbientHost(binding.rootSettings)

        locator = CairnServiceLocator.get(this)

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootSettings) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.appBarLayout.updatePadding(top = bars.top)
            binding.scrollSettings.updatePadding(bottom = bars.bottom)
            insets
        }

        binding.toolbar.setNavigationOnClickListener { finish() }

        val isOnlineEnabled = locator.flavorCapabilities.isOnlineEnabled
        binding.settingPlugins.visibility = if (isOnlineEnabled) View.VISIBLE else View.GONE
        if (isOnlineEnabled) {
            binding.settingPlugins.setOnClickListener {
                locator.flavorCapabilities.openPluginManager(this)
            }
        }

        binding.switchStatusLyric.isChecked = locator.statusBarLyricController.isEnabled
        binding.switchStatusLyric.setOnCheckedChangeListener { _, isChecked ->
            if (locator.statusBarLyricController.isEnabled != isChecked) {
                locator.statusBarLyricController.toggle()
            }
        }
        binding.settingStatusLyric.setOnClickListener {
            val enabled = locator.statusBarLyricController.toggle()
            binding.switchStatusLyric.isChecked = enabled
        }

        binding.settingScanLocal.setOnClickListener {
            if (hasAudioPermission()) {
                triggerLocalScan()
            } else {
                audioPermissionLauncher.launch(arrayOf(requiredAudioPermission()))
            }
        }

        val playerPrefs = locator.playerPreferences
        binding.switchDynamicBg.isChecked = playerPrefs.dynamicBackground.value
        binding.switchDynamicBg.setOnCheckedChangeListener { _, isChecked ->
            playerPrefs.setDynamicBackground(isChecked)
        }
        binding.settingDynamicBg.setOnClickListener {
            binding.switchDynamicBg.isChecked = playerPrefs.toggleDynamicBackground()
        }

        updateWaveformSummary()
        binding.settingWaveform.setOnClickListener {
            showWaveformModeDialog()
        }

        binding.switchPullToDismiss.isChecked = playerPrefs.pullToDismissEnabled.value
        binding.switchPullToDismiss.setOnCheckedChangeListener { _, isChecked ->
            playerPrefs.setPullToDismissEnabled(isChecked)
        }
        binding.settingPullToDismiss.setOnClickListener {
            binding.switchPullToDismiss.isChecked = playerPrefs.togglePullToDismissEnabled()
        }

        binding.switchTapLyricSeek.isChecked = playerPrefs.tapLyricToSeek.value
        binding.switchTapLyricSeek.setOnCheckedChangeListener { _, isChecked ->
            playerPrefs.setTapLyricToSeek(isChecked)
        }
        binding.settingTapLyricSeek.setOnClickListener {
            binding.switchTapLyricSeek.isChecked = playerPrefs.toggleTapLyricToSeek()
        }

        updateLyricStyleSummary()
        binding.settingLyricStyle.setOnClickListener {
            LyricStyleDialog.show(this, playerPrefs) {
                updateLyricStyleSummary()
            }
        }

        updateThemeSummary()
        binding.settingTheme.setOnClickListener { showThemeDialog() }
        themeBinder = ThemeSettingsBinder(this, binding).also { it.bind() }

        binding.settingClearCache.setOnClickListener {
            locator.artworkLoader.clearMemoryCache()
            lifecycleScope.launch {
                withContext(Dispatchers.IO) {
                    locator.flavorCapabilities.onlineSourceEngine.clearCaches()
                    locator.flavorCapabilities.audioDiskCache?.clear()
                }
                refreshCacheSummary()
                CairnFeedback.show(
                    this@SettingsActivity,
                    if (isOnlineEnabled) "已清理音频、封面与在线缓存" else "已清理封面缓存"
                )
            }
        }
        refreshCacheSummary()

        binding.textVersion.text = "版本 ${BuildConfig.VERSION_NAME}"
        binding.settingAbout.setOnClickListener {
            CairnAlertDialogBuilder(this)
                .setTitle(R.string.app_name)
                .setMessage("Cairn 轻量级音乐播放器\n版本：${BuildConfig.VERSION_NAME}")
                .setPositiveButton(R.string.action_confirm, null)
                .show()
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    locator.repository.localTracks.collect { tracks ->
                        binding.textLocalSummary.text = "本地共 ${tracks.size} 首歌曲"
                    }
                }
                if (isOnlineEnabled) {
                    launch {
                        locator.flavorCapabilities.onlineSourceEngine.plugins.collect { plugins ->
                            val enabledCount = plugins.count { it.enabled }
                            binding.textPluginSummary.text = "已启用 $enabledCount / ${plugins.size} 个 LX 音源"
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (locator.flavorCapabilities.isOnlineEnabled) {
            lifecycleScope.launch {
                locator.flavorCapabilities.onlineSourceEngine.reloadPlugins()
            }
            refreshCacheSummary()
        }
    }

    private fun refreshCacheSummary() {
        if (!locator.flavorCapabilities.isOnlineEnabled) {
            binding.textClearCacheSummary.text = "清理封面内存缓存"
            return
        }
        lifecycleScope.launch {
            val bytes = withContext(Dispatchers.IO) {
                runCatching { locator.flavorCapabilities.audioDiskCache?.getCacheSizeBytes() ?: 0L }.getOrDefault(0L)
            }
            val sizeText = Formatter.formatShortFileSize(this@SettingsActivity, bytes)
            binding.textClearCacheSummary.text = "音频磁盘缓存 $sizeText · 封面与在线缓存"
        }
    }

    private fun triggerLocalScan() {
        lifecycleScope.launch {
            val count = locator.repository.scanLocalLibrary()
            CairnFeedback.show(this@SettingsActivity, "扫描完成，共发现 $count 首本地歌曲")
        }
    }

    private fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, requiredAudioPermission()) == PackageManager.PERMISSION_GRANTED

    private fun requiredAudioPermission(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }

    private fun showThemeDialog() {
        val prefs = getSharedPreferences(MeFragment.PREFS_NAME, Context.MODE_PRIVATE)
        val current = prefs.getInt(MeFragment.KEY_THEME_MODE, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        val modes = intArrayOf(
            AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM,
            AppCompatDelegate.MODE_NIGHT_NO,
            AppCompatDelegate.MODE_NIGHT_YES
        )
        val labels = arrayOf("跟随系统", "浅色模式", "深色模式")
        val checkedIndex = modes.indexOf(current).coerceAtLeast(0)

        CairnAlertDialogBuilder(this)
            .setTitle("外观主题")
            .setSingleChoiceItems(labels, checkedIndex) { dialog, which ->
                val selected = modes[which]
                prefs.edit().putInt(MeFragment.KEY_THEME_MODE, selected).apply()
                AppCompatDelegate.setDefaultNightMode(selected)
                updateThemeSummary()
                dialog.dismiss()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun updateThemeSummary() {
        val prefs = getSharedPreferences(MeFragment.PREFS_NAME, Context.MODE_PRIVATE)
        val mode = prefs.getInt(MeFragment.KEY_THEME_MODE, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        binding.textThemeSummary.text = when (mode) {
            AppCompatDelegate.MODE_NIGHT_NO -> "浅色模式"
            AppCompatDelegate.MODE_NIGHT_YES -> "深色模式"
            else -> "跟随系统"
        }
    }

    override fun onDestroy() {
        themeBinder?.release()
        themeBinder = null
        super.onDestroy()
    }

    override fun finish() {
        super.finish()
        CairnMotion.finishSlidePage(this)
    }

    private fun showWaveformModeDialog() {
        val playerPrefs = locator.playerPreferences
        val modes = WaveformDisplayMode.entries
        val labels = modes.map { it.label }.toTypedArray()
        val checkedIndex = modes.indexOf(playerPrefs.waveformDisplayMode.value).coerceAtLeast(0)

        CairnAlertDialogBuilder(this)
            .setTitle(R.string.player_waveform_title)
            .setSingleChoiceItems(labels, checkedIndex) { dialog, which ->
                playerPrefs.setWaveformDisplayMode(modes[which])
                updateWaveformSummary()
                dialog.dismiss()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun updateWaveformSummary() {
        binding.textWaveformSummary.text = locator.playerPreferences.waveformDisplayMode.value.label
    }

    private fun updateLyricStyleSummary() {
        val prefs = locator.playerPreferences
        val sizeLabel = prefs.lyricFontSize.value.label
        val alignLabel = prefs.lyricAlignment.value.label
        binding.textLyricStyleSummary.text = "${sizeLabel}字号 · $alignLabel"
    }
}
