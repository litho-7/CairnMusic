package com.litho.cairn

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.data.repository.MusicRepository
import com.litho.cairn.databinding.ActivityMainBinding
import com.litho.cairn.player.PlaybackUiState
import com.litho.cairn.ui.common.TrackActionsHelper
import com.litho.cairn.ui.common.enableSeamlessEdgeToEdge
import com.litho.cairn.ui.home.HomeFragment
import com.litho.cairn.ui.library.LibraryFragment
import com.litho.cairn.ui.me.MeFragment
import com.litho.cairn.ui.player.PlayerActivity
import com.litho.cairn.ui.search.SearchActivity
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var locator: CairnServiceLocator
    private var lastMiniCoverTrackId: String? = null
    private var sleepTimerJob: Job? = null
    private var sleepTimerMinutesRemaining: Int = 0

    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val granted = results[requiredAudioPermission()] == true || hasAudioPermission()
        (supportFragmentManager.findFragmentByTag(TAG_LIBRARY) as? LibraryFragment)?.updatePermissionBanner()
        if (granted) {
            triggerLocalScan(showToast = true)
        } else {
            Toast.makeText(this, "未授予音频读取权限，无法扫描本地音乐", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableSeamlessEdgeToEdge()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        locator = CairnServiceLocator.get(this)

        applyEdgeToEdgeInsets()
        setupToolbar()
        setupBottomNavigation(savedInstanceState)
        setupMiniPlayer()
        observePlayback()
        bootstrapLibrary()
    }

    private fun applyEdgeToEdgeInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.appBarLayout.updatePadding(top = bars.top)
            binding.bottomNav.updatePadding(bottom = bars.bottom)
            insets
        }
    }

    private fun setupToolbar() {
        binding.toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_search -> {
                    startActivity(Intent(this, SearchActivity::class.java))
                    true
                }
                R.id.action_timer -> {
                    showSleepTimerDialog()
                    true
                }
                R.id.action_sort -> {
                    showSortDialog()
                    true
                }
                R.id.action_scan -> {
                    requestScanFromChild()
                    true
                }
                R.id.action_create_playlist -> {
                    TrackActionsHelper.showCreatePlaylistDialog(this, lifecycleScope)
                    true
                }
                else -> false
            }
        }
    }

    private fun setupBottomNavigation(savedInstanceState: Bundle?) {
        binding.bottomNav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_home -> {
                    switchTab(TAG_HOME) { HomeFragment() }
                    updateToolbarForTab(R.id.nav_home)
                    true
                }
                R.id.nav_library -> {
                    switchTab(TAG_LIBRARY) { LibraryFragment() }
                    updateToolbarForTab(R.id.nav_library)
                    true
                }
                R.id.nav_me -> {
                    switchTab(TAG_ME) { MeFragment() }
                    updateToolbarForTab(R.id.nav_me)
                    true
                }
                else -> false
            }
        }

        if (savedInstanceState == null) {
            binding.bottomNav.selectedItemId = R.id.nav_home
        } else {
            updateToolbarForTab(binding.bottomNav.selectedItemId)
        }
    }

    private fun updateToolbarForTab(tabId: Int) {
        val menu = binding.toolbar.menu
        binding.toolbar.title = when (tabId) {
            R.id.nav_library -> getString(R.string.nav_library)
            R.id.nav_me -> getString(R.string.nav_me)
            else -> getString(R.string.app_name)
        }
        binding.toolbar.subtitle = null

        menu.findItem(R.id.action_timer)?.isVisible = tabId == R.id.nav_home
        menu.findItem(R.id.action_sort)?.isVisible = tabId == R.id.nav_library
        menu.findItem(R.id.action_scan)?.isVisible = tabId == R.id.nav_library
        menu.findItem(R.id.action_create_playlist)?.isVisible = tabId == R.id.nav_me
        menu.findItem(R.id.action_search)?.isVisible = true
    }

    private fun showSleepTimerDialog() {
        val options = arrayOf("关闭定时", "15 分钟后", "30 分钟后", "45 分钟后", "60 分钟后")
        val minutes = intArrayOf(0, 15, 30, 45, 60)

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.action_timer)
            .setItems(options) { _, which ->
                startSleepTimer(minutes[which])
            }
            .show()
    }

    private fun startSleepTimer(minutes: Int) {
        sleepTimerJob?.cancel()
        sleepTimerMinutesRemaining = minutes
        if (minutes <= 0) {
            Toast.makeText(this, "已关闭定时停止", Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(this, "将于 $minutes 分钟后暂停播放", Toast.LENGTH_SHORT).show()
        sleepTimerJob = lifecycleScope.launch {
            while (sleepTimerMinutesRemaining > 0) {
                delay(60_000L)
                sleepTimerMinutesRemaining--
            }
            if (locator.playbackController.state.value.isPlaying) {
                locator.playbackController.togglePlayPause()
            }
            Toast.makeText(this@MainActivity, "定时关闭已触发，已暂停播放", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showSortDialog() {
        val orders = MusicRepository.SortOrder.entries.toTypedArray()
        val labels = arrayOf("按歌名 (A-Z)", "按添加时间 (最新)", "按艺术家 (A-Z)", "按时长 (最长)")
        val checked = orders.indexOf(locator.repository.sortOrder.value).coerceAtLeast(0)

        MaterialAlertDialogBuilder(this)
            .setTitle("曲库排序")
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                locator.repository.setSortOrder(orders[which])
                dialog.dismiss()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun switchTab(tag: String, factory: () -> Fragment) {
        val tx = supportFragmentManager.beginTransaction()
        supportFragmentManager.fragments.forEach { fragment ->
            if (fragment.tag != tag && fragment.isVisible) {
                tx.hide(fragment)
            }
        }
        val existing = supportFragmentManager.findFragmentByTag(tag)
        if (existing != null) {
            tx.show(existing)
        } else {
            tx.add(R.id.fragmentContainer, factory(), tag)
        }
        tx.commitNowAllowingStateLoss()
    }

    private fun setupMiniPlayer() {
        binding.miniPlayerCard.setOnClickListener {
            startActivity(Intent(this, PlayerActivity::class.java))
        }
        binding.btnMiniPlayPause.setOnClickListener {
            locator.playbackController.togglePlayPause()
        }
        binding.btnMiniNext.setOnClickListener {
            locator.playbackController.skipToNext()
        }
    }

    private fun observePlayback() {
        locator.playbackController.ensureConnected()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                locator.playbackController.state.collect { state ->
                    renderMiniPlayer(state)
                }
            }
        }
    }

    private fun renderMiniPlayer(state: PlaybackUiState) {
        state.lastError?.let { error ->
            Toast.makeText(this, error, Toast.LENGTH_LONG).show()
            locator.playbackController.clearError()
        }

        val track = state.currentTrack
        if (track == null) {
            binding.miniPlayerCard.visibility = View.GONE
            return
        }
        binding.miniPlayerCard.visibility = View.VISIBLE
        binding.miniTitle.text = track.title
        binding.miniSubtitle.text = if (track.isOnline) {
            "${track.artist} · 在线"
        } else {
            "${track.artist} · ${track.album}"
        }
        binding.btnMiniPlayPause.setImageResource(
            if (state.isPlaying) R.drawable.ic_pause else R.drawable.ic_play
        )

        val progress = if (state.durationMs > 0L) {
            ((state.positionMs * 1000L) / state.durationMs).toInt().coerceIn(0, 1000)
        } else 0
        binding.miniProgressBar.progress = progress

        if (track.id != lastMiniCoverTrackId) {
            lastMiniCoverTrackId = track.id
            locator.artworkLoader.loadInto(binding.miniCover, track, sizePx = 128)
        }
    }

    private fun bootstrapLibrary() {
        lifecycleScope.launch {
            // Instant cold-start display from SQLite cache
            locator.repository.loadCachedLibrary()
            // Async incremental refresh from MediaStore if permission is already granted
            if (hasAudioPermission()) {
                locator.repository.scanLocalLibrary()
            }
        }
    }

    fun requestScanFromChild() {
        if (hasAudioPermission()) {
            triggerLocalScan(showToast = true)
        } else {
            requestAudioPermissionAndScan()
        }
    }

    private fun triggerLocalScan(showToast: Boolean) {
        lifecycleScope.launch {
            val count = locator.repository.scanLocalLibrary()
            if (showToast) {
                Toast.makeText(this@MainActivity, "扫描完成，共发现 $count 首本地歌曲", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun hasAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            requiredAudioPermission()
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun requestAudioPermissionAndScan() {
        val perms = buildList {
            add(requiredAudioPermission())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        audioPermissionLauncher.launch(perms.toTypedArray())
    }

    private fun requiredAudioPermission(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }

    companion object {
        private const val TAG_HOME = "tab_home"
        private const val TAG_LIBRARY = "tab_library"
        private const val TAG_ME = "tab_me"
    }
}
