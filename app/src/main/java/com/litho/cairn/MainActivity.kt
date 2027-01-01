package com.litho.cairn

import com.litho.cairn.theme.CairnAlertDialogBuilder
import com.litho.cairn.theme.CairnTheme

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.material.tabs.TabLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.transition.TransitionManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.data.changelog.ChangelogStore
import com.litho.cairn.data.repository.MusicRepository
import com.litho.cairn.ui.home.WelcomeActivity
import com.litho.cairn.databinding.ActivityMainBinding
import com.litho.cairn.diagnostics.AbnormalExitDetector
import com.litho.cairn.diagnostics.CrashRecordStore
import com.litho.cairn.ui.common.CairnFeedback
import com.litho.cairn.ui.common.CairnMotion
import com.litho.cairn.ui.common.ChangelogDialog
import com.litho.cairn.ui.common.MiniPlayerBinder
import com.litho.cairn.ui.common.SleepTimerDialog
import com.litho.cairn.ui.common.TrackActionsHelper
import com.litho.cairn.ui.common.enableSeamlessEdgeToEdge
import com.litho.cairn.ui.crash.CrashReportActivity
import com.litho.cairn.ui.home.HomeFragment
import com.litho.cairn.ui.library.LibraryFragment
import com.litho.cairn.ui.me.MeFragment
import com.litho.cairn.ui.search.SearchActivity
import com.litho.cairn.ui.settings.LibraryScanSettingsActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var locator: CairnServiceLocator
    private lateinit var miniPlayerBinder: MiniPlayerBinder
    private var currentTabTag: String? = null

    private val welcomeLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        ChangelogStore.markCurrentVersionSeen(this)
        (supportFragmentManager.findFragmentByTag(TAG_LIBRARY) as? LibraryFragment)?.updatePermissionBanner()
        val shouldScan = result.data?.getBooleanExtra(WelcomeActivity.RESULT_EXTRA_SHOULD_SCAN, false) == true
        if (hasAudioPermission() && (result.resultCode == RESULT_OK || shouldScan)) {
            triggerLocalScan(showToast = result.resultCode == RESULT_OK)
        }
    }

    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val granted = results[requiredAudioPermission()] == true || hasAudioPermission()
        (supportFragmentManager.findFragmentByTag(TAG_LIBRARY) as? LibraryFragment)?.updatePermissionBanner()
        if (granted) {
            triggerLocalScan(showToast = true)
        } else {
            CairnFeedback.show(this, "未授予音频读取权限，无法扫描本地音乐")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!isTaskRoot &&
            intent?.hasCategory(Intent.CATEGORY_LAUNCHER) == true &&
            intent?.action == Intent.ACTION_MAIN
        ) {
            finish()
            return
        }
        enableSeamlessEdgeToEdge()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        CairnTheme.markAmbientHost(binding.snackbarHost)

        locator = CairnServiceLocator.get(this)

        applyEdgeToEdgeInsets()
        setupToolbar()
        setupBottomNavigation(savedInstanceState)
        setupMiniPlayer()
        observePlayback()
        bootstrapLibrary()
        if (savedInstanceState == null) {
            if (!hasRecordedProcessLaunch) {
                hasRecordedProcessLaunch = true
                lifecycleScope.launch {
                    locator.repository.recordAppOpen()
                }
            }
            if (!ChangelogStore.hasSeenVersion(this)) {
                welcomeLauncher.launch(WelcomeActivity.createIntent(this))
            } else {
                binding.root.post {
                    ChangelogDialog.showIfUpgraded(this)
                    checkAbnormalPreviousExit()
                }
            }
        }
    }

    private fun checkAbnormalPreviousExit() {
        lifecycleScope.launch {
            val record = withContext(Dispatchers.IO) {
                runCatching { AbnormalExitDetector.detectAndArchiveIfNeeded(applicationContext) }.getOrNull()
            } ?: return@launch
            if (isFinishing || isDestroyed) return@launch
            AbnormalExitDetector.markPromptShown(applicationContext, record.meta.crashId)
            showAbnormalExitDialog(record)
        }
    }

    private fun showAbnormalExitDialog(record: CrashRecordStore.SavedCrashRecord) {
        val label = when (record.meta.simpleName) {
            "NativeCrash" -> "原生闪退"
            "AnrExit" -> "无响应 (ANR)"
            "SignaledExit" -> "异常信号终止"
            else -> "异常闪退"
        }
        CairnFeedback.show(
            context = this,
            message = "检测到上次$label，已自动保存日志",
            longDuration = true,
            actionLabel = "查看"
        ) {
            val intent = Intent(this, CrashReportActivity::class.java)
                .putExtra(CrashReportActivity.EXTRA_CRASH_DIR, record.dir.absolutePath)
                .putExtra(CrashReportActivity.EXTRA_VIEW_ONLY, true)
            CairnMotion.startSlidePage(this, intent)
        }
    }

    private fun applyEdgeToEdgeInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            binding.rootContainer.updatePadding(left = bars.left, right = bars.right)
            binding.appBarLayout.updatePadding(top = bars.top)
            binding.bottomNav.updatePadding(bottom = bars.bottom)
            insets
        }
    }

    private fun setupToolbar() {
        binding.toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_search -> {
                    CairnMotion.startSlidePage(this, Intent(this, SearchActivity::class.java))
                    true
                }
                R.id.action_timer -> {
                    SleepTimerDialog.show(this, locator.playbackController)
                    true
                }
                R.id.action_sort -> {
                    showSortDialog()
                    true
                }
                R.id.action_scan_rules -> {
                    CairnMotion.startSlidePage(this, LibraryScanSettingsActivity.createIntent(this))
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
                    switchTab(TAG_HOME, R.id.nav_home) { HomeFragment() }
                    true
                }
                R.id.nav_library -> {
                    switchTab(TAG_LIBRARY, R.id.nav_library) { LibraryFragment() }
                    true
                }
                R.id.nav_me -> {
                    switchTab(TAG_ME, R.id.nav_me) { MeFragment() }
                    true
                }
                else -> false
            }
        }

        if (savedInstanceState == null) {
            precreateTabFragments()
            binding.bottomNav.selectedItemId = R.id.nav_home
        } else {
            currentTabTag = when (binding.bottomNav.selectedItemId) {
                R.id.nav_library -> TAG_LIBRARY
                R.id.nav_me -> TAG_ME
                else -> TAG_HOME
            }
            updateToolbarTitle(binding.bottomNav.selectedItemId)
            updateToolbarMenu(binding.bottomNav.selectedItemId, animate = false)
            updateLibraryTabBar(visible = currentTabTag == TAG_LIBRARY, animate = false)
        }
    }

    fun libraryTabLayout(): TabLayout = binding.libraryTabLayout

    private fun updateLibraryTabBar(visible: Boolean, animate: Boolean) {
        val tabBar = binding.libraryTabLayout
        tabBar.animate().cancel()
        if (!animate || !CairnMotion.areAnimatorsEnabled(this)) {
            tabBar.translationY = 0f
            tabBar.visibility = if (visible) View.VISIBLE else View.GONE
            return
        }
        val travel = tabBar.height.takeIf { it > 0 }?.toFloat()
            ?: (48f * resources.displayMetrics.density)
        if (visible) {
            val wasHidden = tabBar.visibility != View.VISIBLE
            if (wasHidden) {
                tabBar.translationY = -travel
                tabBar.visibility = View.VISIBLE
            }
            val fraction = (kotlin.math.abs(tabBar.translationY) / travel).coerceIn(0f, 1f)
            val duration = (280L * fraction).toLong().coerceAtLeast(120L)
            tabBar.animate()
                .translationY(0f)
                .setStartDelay(if (wasHidden) 35L else 0L)
                .setDuration(duration)
                .setInterpolator(CairnMotion.standardInterpolator)
                .start()
        } else {
            if (tabBar.visibility != View.VISIBLE) {
                tabBar.translationY = 0f
                return
            }
            val remaining = ((travel + tabBar.translationY) / travel).coerceIn(0f, 1f)
            val duration = (220L * remaining).toLong().coerceAtLeast(100L)
            tabBar.animate()
                .translationY(-travel)
                .setStartDelay(0L)
                .setDuration(duration)
                .setInterpolator(CairnMotion.standardInterpolator)
                .withEndAction {
                    if (currentTabTag != TAG_LIBRARY) {
                        tabBar.visibility = View.GONE
                        tabBar.translationY = 0f
                    }
                }
                .start()
        }
    }

    private fun updateToolbarTitle(tabId: Int) {
        binding.toolbar.title = when (tabId) {
            R.id.nav_library -> getString(R.string.nav_library)
            R.id.nav_me -> getString(R.string.nav_me)
            else -> getString(R.string.app_name)
        }
        binding.toolbar.subtitle = null
    }

    private fun updateToolbarMenu(tabId: Int, animate: Boolean) {
        if (animate) {
            CairnMotion.beginMenuFadeThrough(binding.toolbar)
        }
        val menu = binding.toolbar.menu
        menu.findItem(R.id.action_timer)?.isVisible = tabId == R.id.nav_home
        menu.findItem(R.id.action_sort)?.isVisible = tabId == R.id.nav_library
        menu.findItem(R.id.action_scan_rules)?.isVisible = tabId == R.id.nav_library
        menu.findItem(R.id.action_scan)?.isVisible = tabId == R.id.nav_library
        menu.findItem(R.id.action_create_playlist)?.isVisible = tabId == R.id.nav_me
        menu.findItem(R.id.action_search)?.isVisible = true
    }

    private fun showSortDialog() {
        val anchor = binding.toolbar.findViewById<View>(R.id.action_sort) ?: binding.toolbar
        val currentOrder = locator.repository.sortOrder.value
        val items = listOf(
            MusicRepository.SortOrder.TITLE_ASC to "按歌名 (A-Z)",
            MusicRepository.SortOrder.DATE_ADDED_DESC to "按添加时间 (最新)",
            MusicRepository.SortOrder.ARTIST_ASC to "按艺术家 (A-Z)",
            MusicRepository.SortOrder.DURATION_DESC to "按时长 (最长)"
        )
        TrackActionsHelper.createDropdownMenu(this, anchor).apply {
            for ((order, label) in items) {
                addItem(title = label, checked = order == currentOrder) {
                    locator.repository.setSortOrder(order)
                }
            }
            show()
        }
    }

    /**
     * Inflates every tab up front so the first switch only shows a view that already has content,
     * instead of fading in a page that is still loading.
     */
    private fun precreateTabFragments() {
        if (supportFragmentManager.findFragmentByTag(TAG_HOME) != null) return
        val library = LibraryFragment()
        val me = MeFragment()
        supportFragmentManager.beginTransaction()
            .setReorderingAllowed(true)
            .add(R.id.fragmentContainer, HomeFragment(), TAG_HOME)
            .add(R.id.fragmentContainer, library, TAG_LIBRARY)
            .hide(library)
            .add(R.id.fragmentContainer, me, TAG_ME)
            .hide(me)
            .commitNow()
    }

    private fun switchTab(tag: String, tabId: Int, factory: () -> Fragment) {
        val existing = supportFragmentManager.findFragmentByTag(tag)
        if (currentTabTag == tag && existing != null && existing.isVisible) {
            return
        }
        val shouldAnimate = currentTabTag != null
        currentTabTag = tag

        if (shouldAnimate) {
            CairnMotion.beginFadeThrough(binding.fragmentContainer)
            CairnMotion.crossfadeToolbarTitle(binding.toolbar) { updateToolbarTitle(tabId) }
            updateToolbarMenu(tabId, animate = true)
            updateLibraryTabBar(visible = tag == TAG_LIBRARY, animate = true)
        } else {
            updateToolbarTitle(tabId)
            updateToolbarMenu(tabId, animate = false)
            updateLibraryTabBar(visible = tag == TAG_LIBRARY, animate = false)
        }

        val tx = supportFragmentManager.beginTransaction()
        supportFragmentManager.fragments.forEach { fragment ->
            if (fragment.tag != tag && fragment.isVisible) {
                tx.hide(fragment)
            }
        }
        if (existing != null) {
            tx.show(existing)
        } else {
            tx.add(R.id.fragmentContainer, factory(), tag)
        }
        tx.commitNowAllowingStateLoss()
    }

    private fun setupMiniPlayer() {
        miniPlayerBinder = MiniPlayerBinder(this, binding.miniPlayer, locator)
        miniPlayerBinder.bindControls()
    }

    private fun observePlayback() {
        locator.playbackController.ensureConnected()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                locator.playbackController.state.collect { state ->
                    miniPlayerBinder.render(state)
                }
            }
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
                CairnFeedback.show(this@MainActivity, "扫描完成，共发现 $count 首本地歌曲")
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

    override fun onDestroy() {
        if (::miniPlayerBinder.isInitialized) miniPlayerBinder.release()
        if (::binding.isInitialized) {
            binding.libraryTabLayout.animate().cancel()
            CairnMotion.cancelToolbarTransitions(binding.toolbar)
            TransitionManager.endTransitions(binding.fragmentContainer)
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG_HOME = "tab_home"
        private const val TAG_LIBRARY = "tab_library"
        private const val TAG_ME = "tab_me"
        @Volatile
        private var hasRecordedProcessLaunch = false
    }
}
