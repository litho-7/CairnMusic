package com.litho.cairn.ui.settings

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.viewpager2.adapter.FragmentStateAdapter
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.tabs.TabLayoutMediator
import com.litho.cairn.R
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.databinding.ActivityPersonalizeSettingsBinding
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnTypography
import com.litho.cairn.ui.common.CairnMotion
import com.litho.cairn.ui.common.enableSeamlessEdgeToEdge

/**
 * Unified Appearance / Player / Lyrics settings screen.
 * Keeps a scaled realistic phone preview and MD2 TabLayout pinned above a swipeable ViewPager2.
 */
class PersonalizeSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPersonalizeSettingsBinding
    private lateinit var locator: CairnServiceLocator
    internal lateinit var previewController: PhonePreviewController
        private set

    private var tabMediator: TabLayoutMediator? = null
    private val themeListener = CairnTheme.Listener {
        if (::previewController.isInitialized) {
            previewController.onThemeChanged()
        }
    }
    private val typographyListener = CairnTypography.Listener {
        if (::previewController.isInitialized) {
            previewController.onTypographyChanged()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableSeamlessEdgeToEdge()
        CairnMotion.configureSlidePageTarget(this)
        binding = ActivityPersonalizeSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        CairnTheme.markAmbientHost(binding.rootPersonalize)

        locator = CairnServiceLocator.get(this)

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootPersonalize) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.appBarLayout.updatePadding(top = bars.top)
            binding.personalizePager.updatePadding(bottom = bars.bottom)
            insets
        }

        binding.toolbar.setNavigationOnClickListener { finish() }

        previewController = PhonePreviewController(this, binding, locator).also {
            it.init()
        }
        CairnTheme.addListener(themeListener)
        CairnTypography.addListener(typographyListener)

        binding.personalizePager.adapter = PersonalizePagerAdapter(this)
        binding.personalizePager.offscreenPageLimit = 2
        binding.personalizePager.isSaveEnabled = false
        tabMediator = TabLayoutMediator(binding.personalizeTabs, binding.personalizePager) { tab, position ->
            tab.text = when (position) {
                TAB_THEME -> getString(R.string.settings_tab_theme)
                TAB_PLAYER -> getString(R.string.settings_tab_player)
                else -> getString(R.string.settings_tab_lyrics)
            }
        }.also { it.attach() }

        binding.personalizePager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                previewController.onTabChanged(position)
            }
        })

        val initialTab = (savedInstanceState?.getInt(STATE_CURRENT_TAB)
            ?: intent.getIntExtra(EXTRA_INITIAL_TAB, TAB_THEME))
            .coerceIn(TAB_THEME, TAB_LYRICS)
        binding.personalizePager.setCurrentItem(initialTab, false)
        binding.personalizeTabs.getTabAt(initialTab)?.select()
        previewController.onTabChanged(initialTab, animate = false)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (::binding.isInitialized) {
            outState.putInt(STATE_CURRENT_TAB, binding.personalizePager.currentItem)
        }
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        previewController.setAnimationsAllowed(true)
        previewController.onPlayerOrLyricChanged()
    }

    override fun onPause() {
        previewController.setAnimationsAllowed(false)
        super.onPause()
    }

    override fun onDestroy() {
        CairnTheme.removeListener(themeListener)
        CairnTypography.removeListener(typographyListener)
        tabMediator?.detach()
        tabMediator = null
        previewController.release()
        super.onDestroy()
    }

    override fun finish() {
        super.finish()
        CairnMotion.finishSlidePage(this)
    }

    private class PersonalizePagerAdapter(activity: AppCompatActivity) : FragmentStateAdapter(activity) {
        override fun getItemCount(): Int = 3

        override fun createFragment(position: Int): Fragment = when (position) {
            TAB_THEME -> ThemeSettingsTabFragment()
            TAB_PLAYER -> PlayerSettingsTabFragment()
            else -> LyricSettingsTabFragment()
        }
    }

    companion object {
        const val TAB_THEME = 0
        const val TAB_PLAYER = 1
        const val TAB_LYRICS = 2
        const val EXTRA_INITIAL_TAB = "extra_initial_tab"
        private const val STATE_CURRENT_TAB = "state_current_tab"

        fun createIntent(context: Context, initialTab: Int = TAB_THEME): Intent =
            Intent(context, PersonalizeSettingsActivity::class.java)
                .putExtra(EXTRA_INITIAL_TAB, initialTab)
    }
}
