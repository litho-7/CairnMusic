package com.litho.cairn.ui.welcome

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.ViewCompat
import androidx.fragment.app.Fragment
import com.litho.cairn.R
import com.litho.cairn.databinding.FragmentWelcomeImportBinding
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnTypography
import com.litho.cairn.ui.common.CairnThemeControls

/**
 * Step 3: Prompts returning users to optionally restore a Cairn configuration/data backup
 * (.zip / .json) before proceeding to library filters and quick preferences.
 */
class WelcomeImportFragment : Fragment() {

    private var _binding: FragmentWelcomeImportBinding? = null
    private val binding get() = _binding!!

    private val host: OnboardingHost?
        get() = activity as? OnboardingHost

    private val themeListener = CairnTheme.Listener {
        if (_binding != null) renderState()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentWelcomeImportBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        CairnTypography.markRole(binding.tvImportTitle, CairnTypography.Role.SERIF_DISPLAY)
        ViewCompat.setAccessibilityHeading(binding.tvImportTitle, true)

        binding.btnPickBackupFile.setOnClickListener {
            host?.launchBackupImportPicker()
        }

        CairnTheme.addListener(themeListener)
        renderState()
    }

    fun refreshImportState() {
        if (_binding != null) {
            renderState()
        }
    }

    private fun renderState() {
        val ctx = context ?: return
        val onboardingHost = host ?: return
        val primaryCsl = CairnTheme.colorStateList(ctx, R.color.cairn_primary)
        val secondaryAccentCsl = CairnTheme.colorStateList(ctx, R.color.cairn_secondary_text)
        val textPrimary = CairnTheme.color(ctx, R.color.cairn_text_primary)
        val textSecondary = CairnTheme.color(ctx, R.color.cairn_text_secondary)

        binding.tvImportTitle.setTextColor(textPrimary)
        binding.tvImportCardTitle.setTextColor(textPrimary)
        binding.tvImportCardBody.setTextColor(textSecondary)
        CairnThemeControls.applyOutlinedButtonStyle(binding.btnPickBackupFile, ctx)

        val imported = onboardingHost.hasAppliedImport
        if (imported) {
            binding.imgImportStatus.setImageResource(R.drawable.ic_check)
            binding.imgImportStatus.imageTintList = secondaryAccentCsl
            binding.tvImportCardTitle.setText(R.string.welcome_import_done_title)
            binding.tvImportCardBody.text = onboardingHost.importedSummary.orEmpty()
            binding.btnPickBackupFile.setText(R.string.welcome_import_again)
            binding.btnPickBackupFile.contentDescription = getString(R.string.welcome_import_again)
        } else {
            binding.imgImportStatus.setImageResource(R.drawable.ic_import)
            binding.imgImportStatus.imageTintList = primaryCsl
            binding.tvImportCardTitle.setText(R.string.welcome_import_card_title)
            binding.tvImportCardBody.setText(
                if (onboardingHost.locator.flavorCapabilities.isOnlineEnabled) {
                    R.string.welcome_import_card_desc_full
                } else {
                    R.string.welcome_import_card_desc_store
                }
            )
            binding.btnPickBackupFile.setText(R.string.welcome_import_pick_action)
            binding.btnPickBackupFile.contentDescription = getString(R.string.welcome_import_pick_action)
        }

        CairnTypography.applyToHierarchy(binding.root)
    }

    override fun onDestroyView() {
        CairnTheme.removeListener(themeListener)
        _binding = null
        super.onDestroyView()
    }
}
