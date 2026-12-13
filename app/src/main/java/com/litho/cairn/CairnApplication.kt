package com.litho.cairn

import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.ui.me.MeFragment

/**
 * Minimal Application entry point:
 * - Zero heavy initialization in [onCreate] for ultra-fast cold starts.
 * - Aggressively trims bitmap caches and idle JS engine memory when UI enters background
 *   to keep background audio playback well under 50MB RAM.
 */
class CairnApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        CairnTheme.init(this)
        val mode = getSharedPreferences(MeFragment.PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(MeFragment.KEY_THEME_MODE, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        AppCompatDelegate.setDefaultNightMode(mode)
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            CairnServiceLocator.get(this).onUiBackgrounded()
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        CairnServiceLocator.get(this).onUiBackgrounded()
    }
}
