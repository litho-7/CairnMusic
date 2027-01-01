package com.litho.cairn

import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.os.Build
import androidx.appcompat.app.AppCompatDelegate
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.diagnostics.CairnCrashHandler
import com.litho.cairn.diagnostics.CairnLogger
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnTypography
import com.litho.cairn.ui.me.MeFragment

/**
 * Minimal Application entry point:
 * - Zero heavy initialization in [onCreate] for ultra-fast cold starts.
 * - Aggressively trims bitmap caches and idle JS engine memory when UI enters background
 *   to keep background audio playback well under 50MB RAM.
 */
class CairnApplication : Application() {

    private var isCrashProcess: Boolean = false

    override fun onCreate() {
        super.onCreate()
        isCrashProcess = CairnCrashHandler.isCrashProcess(this)

        val mode = getSharedPreferences(MeFragment.PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(MeFragment.KEY_THEME_MODE, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        AppCompatDelegate.setDefaultNightMode(mode)
        runCatching { CairnTheme.init(this) }
        runCatching { CairnTypography.init(this) }

        if (!isCrashProcess) {
            CairnLogger.init(this)
            CairnCrashHandler.install(this)
            CairnLogger.i(
                TAG,
                "App started version=${BuildConfig.VERSION_NAME} flavor=${BuildConfig.FLAVOR} sdk=${Build.VERSION.SDK_INT}"
            )
        }
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (!isCrashProcess && level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            CairnLogger.d(TAG, "onTrimMemory level=$level")
            CairnServiceLocator.get(this).onUiBackgrounded()
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        if (!isCrashProcess) {
            CairnLogger.w(TAG, "onLowMemory triggered")
            CairnServiceLocator.get(this).onUiBackgrounded()
        }
    }

    companion object {
        private const val TAG = "CairnApplication"
    }
}
