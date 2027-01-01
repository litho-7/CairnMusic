package com.litho.cairn.ui.welcome

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.ViewCompat
import androidx.fragment.app.Fragment
import com.litho.cairn.BuildConfig
import com.litho.cairn.R
import com.litho.cairn.databinding.FragmentWelcomeHeroBinding
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnTypography
import com.litho.cairn.ui.common.CairnMotion

/**
 * Step 1: Editorial frontispiece introducing CairnMusic with custom stacked-cairn artwork,
 * asymmetric typographic lockup, full-width broadsheet double rule, and single-line kinetic reveal.
 */
class WelcomeHeroFragment : Fragment() {

    private var _binding: FragmentWelcomeHeroBinding? = null
    private val binding get() = _binding!!

    private val themeListener = CairnTheme.Listener {
        if (_binding != null) applyThemeColors()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentWelcomeHeroBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.tvHeroEdition.setText(
            if (BuildConfig.IS_FULL) R.string.welcome_hero_edition_full else R.string.welcome_hero_edition_store
        )
        binding.tvHeroVersion.text = "v${BuildConfig.BASE_VERSION_NAME}"

        CairnTypography.markRole(binding.tvHeroWelcome, CairnTypography.Role.SANS_MEDIUM)
        CairnTypography.markRole(binding.tvHeroIssue, CairnTypography.Role.SANS_MEDIUM)
        CairnTypography.markRole(binding.tvHeroTitle, CairnTypography.Role.SERIF_DISPLAY)
        CairnTypography.markRole(binding.tvHeroEdition, CairnTypography.Role.SANS_REGULAR)
        CairnTypography.markRole(binding.tvHeroVersion, CairnTypography.Role.SANS_REGULAR)
        ViewCompat.setAccessibilityHeading(binding.tvHeroTitle, true)
        CairnTypography.applyToHierarchy(binding.root)

        CairnTheme.addListener(themeListener)
        applyThemeColors()

        val shouldAnimateEntrance = savedInstanceState == null &&
            enterTransition == null &&
            CairnMotion.areAnimatorsEnabled(requireContext())
        if (shouldAnimateEntrance) {
            playEntranceChoreography()
        } else {
            showSettledState()
        }
    }

    private fun playEntranceChoreography() {
        val density = resources.displayMetrics.density
        val liftPx = 6f * density

        binding.welcomeArtwork.playEntrance(startDelayMs = 0L, durationMs = ARTWORK_ENTRANCE_MS)

        binding.rowHeroKicker.apply {
            alpha = 0f
            translationY = liftPx
            animate()
                .alpha(1f)
                .translationY(0f)
                .setStartDelay(KICKER_DELAY_MS)
                .setDuration(KICKER_DURATION_MS)
                .setInterpolator(CairnMotion.decelerateInterpolator)
                .start()
        }

        binding.tvHeroTitle.prepareEntranceReveal(
            startDelayMs = TITLE_REVEAL_DELAY_MS,
            durationMs = TITLE_REVEAL_DURATION_MS
        )

        animateRuleFromStart(binding.heroRuleThick, delayMs = RULE_THICK_DELAY_MS)
        animateRuleFromStart(binding.heroRuleThin, delayMs = RULE_THIN_DELAY_MS)

        binding.rowHeroColophon.apply {
            alpha = 0f
            animate()
                .alpha(1f)
                .setStartDelay(COLOPHON_DELAY_MS)
                .setDuration(COLOPHON_DURATION_MS)
                .setInterpolator(CairnMotion.decelerateInterpolator)
                .start()
        }
    }

    private fun animateRuleFromStart(ruleView: View, delayMs: Long) {
        ruleView.pivotX = 0f
        ruleView.scaleX = 0f
        ruleView.alpha = 1f
        ruleView.animate()
            .scaleX(1f)
            .setStartDelay(delayMs)
            .setDuration(RULE_DURATION_MS)
            .setInterpolator(CairnMotion.standardInterpolator)
            .start()
    }

    private fun showSettledState() {
        binding.welcomeArtwork.showSettled()
        binding.rowHeroKicker.apply {
            alpha = 1f
            translationY = 0f
        }
        binding.heroRuleThick.apply {
            scaleX = 1f
            alpha = 1f
        }
        binding.heroRuleThin.apply {
            scaleX = 1f
            alpha = 1f
        }
        binding.rowHeroColophon.alpha = 1f
    }

    private fun applyThemeColors() {
        val ctx = context ?: return
        val primary = CairnTheme.color(ctx, R.color.cairn_primary)
        val secondaryAccent = CairnTheme.color(ctx, R.color.cairn_secondary_text)
        val textPrimary = CairnTheme.color(ctx, R.color.cairn_text_primary)
        val textSecondary = CairnTheme.color(ctx, R.color.cairn_text_secondary)

        binding.welcomeArtwork.refreshThemeColors()
        binding.tvHeroWelcome.setTextColor(textSecondary)
        binding.tvHeroIssue.setTextColor(secondaryAccent)
        binding.tvHeroTitle.setTextColor(textPrimary)
        binding.heroRuleThick.setBackgroundColor(primary)
        binding.heroRuleThin.setBackgroundColor(primary)
        binding.tvHeroEdition.setTextColor(textSecondary)
        binding.tvHeroVersion.setTextColor(textSecondary)
    }

    override fun onDestroyView() {
        CairnTheme.removeListener(themeListener)
        binding.welcomeArtwork.cancelEntrance()
        binding.rowHeroKicker.animate().cancel()
        binding.heroRuleThick.animate().cancel()
        binding.heroRuleThin.animate().cancel()
        binding.rowHeroColophon.animate().cancel()
        binding.tvHeroTitle.cancelReveal()
        _binding = null
        super.onDestroyView()
    }

    companion object {
        private const val ARTWORK_ENTRANCE_MS = 660L
        private const val KICKER_DELAY_MS = 90L
        private const val KICKER_DURATION_MS = 260L
        private const val TITLE_REVEAL_DELAY_MS = 140L
        private const val TITLE_REVEAL_DURATION_MS = 460L
        private const val RULE_THICK_DELAY_MS = 220L
        private const val RULE_THIN_DELAY_MS = 260L
        private const val RULE_DURATION_MS = 320L
        private const val COLOPHON_DELAY_MS = 280L
        private const val COLOPHON_DURATION_MS = 240L
    }
}
