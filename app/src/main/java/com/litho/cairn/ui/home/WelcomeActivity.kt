package com.litho.cairn.ui.home

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.litho.cairn.R
import com.litho.cairn.databinding.ActivityWelcomeBinding
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnTypography
import com.litho.cairn.ui.common.CairnThemeControls
import com.litho.cairn.ui.common.enableSeamlessEdgeToEdge
import com.litho.cairn.ui.settings.SettingsUi

class WelcomeActivity : AppCompatActivity() {
    private lateinit var binding: ActivityWelcomeBinding
    private val themeListener = CairnTheme.Listener { styleActions() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableSeamlessEdgeToEdge()
        binding = ActivityWelcomeBinding.inflate(layoutInflater)
        setContentView(binding.root)
        CairnTheme.markAmbientHost(binding.root)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        CairnTypography.markRole(binding.welcomeTitle, CairnTypography.Role.SERIF_DISPLAY)
        SettingsUi.addSwitchRow(
            container = binding.preferences,
            iconRes = R.drawable.ic_text_fields,
            title = getString(R.string.settings_theme_font_editorial),
            summary = getString(R.string.welcome_type),
            initialChecked = CairnTypography.mode == CairnTypography.FontMode.EDITORIAL
        ) { _, enabled, handle ->
            handle.setChecked(enabled)
            val mode = if (enabled) CairnTypography.FontMode.EDITORIAL else CairnTypography.FontMode.SYSTEM
            CairnTypography.setMode(this, mode)
        }
        CairnTheme.addListener(themeListener)
        styleActions()
        binding.scan.setOnClickListener {
            setResult(RESULT_OK)
            finish()
        }
        binding.skip.setOnClickListener { finish() }
    }

    private fun styleActions() {
        CairnThemeControls.applyContainedButtonStyle(binding.scan, this)
        CairnThemeControls.applyOutlinedButtonStyle(binding.skip, this)
    }

    override fun onDestroy() {
        CairnTheme.removeListener(themeListener)
        super.onDestroy()
    }
}
