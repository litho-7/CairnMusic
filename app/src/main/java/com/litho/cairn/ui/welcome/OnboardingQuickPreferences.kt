package com.litho.cairn.ui.welcome

import android.content.Context
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import com.litho.cairn.R
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.theme.CairnTypography

/**
 * Declarative toggle entry rendered in the onboarding quick-preferences step.
 *
 * Adding a new quick-decision, UX-improving option in the future only requires appending
 * a [QuickToggleOption] entry to [OnboardingQuickPreferences.SWITCH_OPTIONS].
 */
data class QuickToggleOption(
    val id: String,
    val group: QuickPreferenceGroup,
    @param:DrawableRes val iconRes: Int,
    @param:StringRes val titleRes: Int,
    @param:StringRes val summaryRes: Int,
    val isVisible: (Context, CairnServiceLocator) -> Boolean = { _, _ -> true },
    val isChecked: (Context, CairnServiceLocator) -> Boolean,
    val onToggle: (Context, CairnServiceLocator, Boolean) -> Unit
)

/**
 * Extensible catalog of zero-learning-curve preferences users can choose immediately
 * during first-launch setup without needing deep experience with the player first.
 */
object OnboardingQuickPreferences {

    val SWITCH_OPTIONS: List<QuickToggleOption> = listOf(
        QuickToggleOption(
            id = "editorial_typography",
            group = QuickPreferenceGroup.APPEARANCE,
            iconRes = R.drawable.ic_text_fields,
            titleRes = R.string.settings_theme_font_editorial,
            summaryRes = R.string.welcome_type,
            isChecked = { _, _ ->
                CairnTypography.mode == CairnTypography.FontMode.EDITORIAL
            },
            onToggle = { context, _, enabled ->
                val mode = if (enabled) {
                    CairnTypography.FontMode.EDITORIAL
                } else {
                    CairnTypography.FontMode.SYSTEM
                }
                CairnTypography.setMode(context, mode)
            }
        ),
        QuickToggleOption(
            id = "loudness_normalization",
            group = QuickPreferenceGroup.EXPERIENCE,
            iconRes = R.drawable.ic_equalizer,
            titleRes = R.string.audio_effects_loudness_title,
            summaryRes = R.string.audio_effects_loudness_desc,
            isChecked = { _, locator ->
                locator.audioEffectsPreferences.config.value.loudnessEnabled
            },
            onToggle = { _, locator, enabled ->
                locator.audioEffectsPreferences.setLoudnessEnabled(enabled)
            }
        ),
        QuickToggleOption(
            id = "player_cover_background",
            group = QuickPreferenceGroup.EXPERIENCE,
            iconRes = R.drawable.ic_palette,
            titleRes = R.string.settings_player_cover_bg_title,
            summaryRes = R.string.player_dynamic_bg_summary,
            isChecked = { _, locator ->
                locator.playerPreferences.dynamicBackground.value
            },
            onToggle = { _, locator, enabled ->
                locator.playerPreferences.setDynamicBackground(enabled)
            }
        ),
        QuickToggleOption(
            id = "player_pull_to_dismiss",
            group = QuickPreferenceGroup.EXPERIENCE,
            iconRes = R.drawable.ic_keyboard_arrow_down,
            titleRes = R.string.player_pull_dismiss_title,
            summaryRes = R.string.player_pull_dismiss_summary,
            isChecked = { _, locator ->
                locator.playerPreferences.pullToDismissEnabled.value
            },
            onToggle = { _, locator, enabled ->
                locator.playerPreferences.setPullToDismissEnabled(enabled)
            }
        ),
        QuickToggleOption(
            id = "lyric_tap_to_seek",
            group = QuickPreferenceGroup.EXPERIENCE,
            iconRes = R.drawable.ic_my_location,
            titleRes = R.string.player_tap_lyric_seek_title,
            summaryRes = R.string.player_tap_lyric_seek_summary,
            isChecked = { _, locator ->
                locator.playerPreferences.tapLyricToSeek.value
            },
            onToggle = { _, locator, enabled ->
                locator.playerPreferences.setTapLyricToSeek(enabled)
            }
        ),
        QuickToggleOption(
            id = "lyric_depth_effect",
            group = QuickPreferenceGroup.EXPERIENCE,
            iconRes = R.drawable.ic_lyrics,
            titleRes = R.string.lyric_depth,
            summaryRes = R.string.lyric_depth_summary,
            isChecked = { _, locator ->
                locator.playerPreferences.lyricDepth.value
            },
            onToggle = { _, locator, enabled ->
                locator.playerPreferences.setLyricDepth(enabled)
            }
        )
    )

    fun optionsFor(group: QuickPreferenceGroup): List<QuickToggleOption> =
        SWITCH_OPTIONS.filter { it.group == group }
}
