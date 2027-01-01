package com.litho.cairn.ui.common

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.View
import android.widget.EditText
import androidx.core.graphics.ColorUtils
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.slider.Slider
import com.google.android.material.textfield.TextInputLayout
import com.litho.cairn.R
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnTypography

/**
 * Shared runtime theme helpers for interactive controls (Chips, TextInputLayouts, Sliders,
 * and MaterialButtons) so dynamic palette changes always maintain clear contrast.
 */
object CairnThemeControls {

    private val CHECKED_STATE = intArrayOf(android.R.attr.state_checked)
    private val DEFAULT_STATE = intArrayOf()
    private val FOCUSED_STATE = intArrayOf(android.R.attr.state_focused)
    private val HOVERED_STATE = intArrayOf(android.R.attr.state_hovered)
    private val DISABLED_STATE = intArrayOf(-android.R.attr.state_enabled)

    /**
     * Styles a selectable Chip with clear contrast:
     * - Unchecked: transparent surface with a 1dp divider outline and primary text.
     * - Checked: solid primary background with onPrimary text and tinted icon.
     */
    fun applyChoiceChipStyle(
        chip: Chip,
        context: Context,
        showCheckedIcon: Boolean = false
    ) {
        val primary = CairnTheme.color(context, R.color.cairn_primary)
        val onPrimary = CairnTheme.color(context, R.color.cairn_on_primary)
        val divider = CairnTheme.color(context, R.color.cairn_divider)
        val textPrimary = CairnTheme.color(context, R.color.cairn_text_primary)
        val textSecondary = CairnTheme.color(context, R.color.cairn_text_secondary)
        val strokeWidthPx = context.resources.displayMetrics.density * 1f

        val bgColors = ColorStateList(
            arrayOf(CHECKED_STATE, DEFAULT_STATE),
            intArrayOf(primary, Color.TRANSPARENT)
        )
        val strokeColors = ColorStateList(
            arrayOf(CHECKED_STATE, DEFAULT_STATE),
            intArrayOf(primary, divider)
        )
        val textColors = ColorStateList(
            arrayOf(CHECKED_STATE, DEFAULT_STATE),
            intArrayOf(onPrimary, textPrimary)
        )
        val iconColors = ColorStateList(
            arrayOf(CHECKED_STATE, DEFAULT_STATE),
            intArrayOf(onPrimary, textSecondary)
        )
        // Checked chips fill with solid primary, so their ripple must use onPrimary to stay visible.
        val rippleColors = ColorStateList(
            arrayOf(CHECKED_STATE, DEFAULT_STATE),
            intArrayOf(
                ColorUtils.setAlphaComponent(onPrimary, 0x38),
                ColorUtils.setAlphaComponent(primary, 0x28)
            )
        )
        chip.setTag(R.id.cairn_theme_skip, true)
        chip.chipBackgroundColor = bgColors
        chip.chipStrokeColor = strokeColors
        chip.chipStrokeWidth = strokeWidthPx
        chip.setTextColor(textColors)
        chip.chipIconTint = iconColors
        chip.checkedIconTint = ColorStateList.valueOf(onPrimary)
        chip.isCheckedIconVisible = showCheckedIcon
        chip.rippleColor = rippleColors
        CairnTypography.applyToTextView(chip)
    }

    /**
     * Styles an action/preset Chip as a clean outlined button using active theme colors.
     * When [highlighted] is true (e.g. preset already present in input), fills with primary.
     */
    fun applyTagChipStyle(
        chip: Chip,
        context: Context,
        highlighted: Boolean = false
    ) {
        val primary = CairnTheme.color(context, R.color.cairn_primary)
        val onPrimary = CairnTheme.color(context, R.color.cairn_on_primary)
        val divider = CairnTheme.color(context, R.color.cairn_divider)
        val textPrimary = CairnTheme.color(context, R.color.cairn_text_primary)
        val strokeWidthPx = context.resources.displayMetrics.density * 1f

        chip.setTag(R.id.cairn_theme_skip, true)
        chip.stateListAnimator = null
        chip.translationZ = 0f
        chip.elevation = 0f
        if (highlighted) {
            chip.chipBackgroundColor = ColorStateList.valueOf(primary)
            chip.chipStrokeColor = ColorStateList.valueOf(primary)
            chip.setTextColor(onPrimary)
            chip.chipIconTint = ColorStateList.valueOf(onPrimary)
            chip.closeIconTint = ColorStateList.valueOf(onPrimary)
            chip.rippleColor = ColorStateList.valueOf(ColorUtils.setAlphaComponent(onPrimary, 0x38))
        } else {
            chip.chipBackgroundColor = ColorStateList.valueOf(ColorUtils.setAlphaComponent(primary, 0))
            chip.chipStrokeColor = ColorStateList.valueOf(divider)
            chip.setTextColor(textPrimary)
            chip.chipIconTint = ColorStateList.valueOf(primary)
            chip.closeIconTint = ColorStateList.valueOf(CairnTheme.color(context, R.color.cairn_text_secondary))
            chip.rippleColor = ColorStateList.valueOf(ColorUtils.setAlphaComponent(primary, 0x2B))
        }
        chip.chipStrokeWidth = strokeWidthPx
        CairnTypography.markRole(
            chip,
            if (highlighted) CairnTypography.Role.SANS_MEDIUM else CairnTypography.Role.SANS_REGULAR
        )
    }

    /**
     * Smoothly transitions a tag Chip's fill, stroke, and text color without replacing
     * its rippleColor drawable during press/release so touch ripple feedback plays uninterrupted.
     * Always interpolates fill alpha on [primary] to avoid muddying RGB toward black.
     */
    fun animateTagChipStyle(
        chip: Chip,
        context: Context,
        highlighted: Boolean,
        durationMs: Long = if (highlighted) 180L else 150L,
        animateDeselect: Boolean = false
    ) {
        val primary = CairnTheme.color(context, R.color.cairn_primary)
        val onPrimary = CairnTheme.color(context, R.color.cairn_on_primary)
        val divider = CairnTheme.color(context, R.color.cairn_divider)
        val textPrimary = CairnTheme.color(context, R.color.cairn_text_primary)
        val strokeWidthPx = context.resources.displayMetrics.density * 1f

        val transparentPrimary = ColorUtils.setAlphaComponent(primary, 0)
        val targetBg = if (highlighted) primary else transparentPrimary
        val targetStroke = if (highlighted) primary else divider
        val targetText = if (highlighted) onPrimary else textPrimary
        val targetRipple = ColorStateList.valueOf(
            if (highlighted) {
                ColorUtils.setAlphaComponent(onPrimary, 0x38)
            } else {
                ColorUtils.setAlphaComponent(primary, 0x2B)
            }
        )

        val rawStartBg = chip.chipBackgroundColor?.defaultColor ?: if (highlighted) transparentPrimary else primary
        val startBg = if (Color.alpha(rawStartBg) == 0) {
            transparentPrimary
        } else {
            ColorUtils.setAlphaComponent(primary, Color.alpha(rawStartBg))
        }
        val startStroke = chip.chipStrokeColor?.defaultColor ?: if (highlighted) divider else primary
        val startText = chip.currentTextColor

        (chip.getTag(R.id.tag_chip_animator) as? ValueAnimator)?.cancel()
        chip.stateListAnimator = null
        chip.translationZ = 0f
        chip.elevation = 0f
        chip.chipStrokeWidth = strokeWidthPx
        CairnTypography.markRole(
            chip,
            if (highlighted) CairnTypography.Role.SANS_MEDIUM else CairnTypography.Role.SANS_REGULAR
        )

        // When cancelling highlight via direct tap, switch chip fill/stroke directly so only the single
        // native RippleDrawable exit plays unless cross-fade deselection is explicitly requested.
        if (!highlighted && !animateDeselect) {
            chip.chipBackgroundColor = ColorStateList.valueOf(targetBg)
            chip.chipStrokeColor = ColorStateList.valueOf(targetStroke)
            chip.setTextColor(targetText)
            chip.chipIconTint = ColorStateList.valueOf(primary)
            chip.closeIconTint = ColorStateList.valueOf(CairnTheme.color(context, R.color.cairn_text_secondary))
            chip.rippleColor = targetRipple
            return
        }

        if (!CairnMotion.areAnimatorsEnabled(context) ||
            (Color.alpha(startBg) == Color.alpha(targetBg) && startStroke == targetStroke && startText == targetText)
        ) {
            chip.chipBackgroundColor = ColorStateList.valueOf(targetBg)
            chip.chipStrokeColor = ColorStateList.valueOf(targetStroke)
            chip.setTextColor(targetText)
            chip.rippleColor = targetRipple
            return
        }

        val startAlpha = Color.alpha(startBg)
        val targetAlpha = Color.alpha(targetBg)
        var cancelled = false
        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = FastOutSlowInInterpolator()
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                val alpha = (startAlpha + (targetAlpha - startAlpha) * f).toInt().coerceIn(0, 255)
                chip.chipBackgroundColor = ColorStateList.valueOf(ColorUtils.setAlphaComponent(primary, alpha))
                chip.chipStrokeColor = ColorStateList.valueOf(ColorUtils.blendARGB(startStroke, targetStroke, f))
                chip.setTextColor(ColorUtils.blendARGB(startText, targetText, f))
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (!cancelled) {
                        chip.rippleColor = targetRipple
                    }
                }
            })
        }
        chip.setTag(R.id.tag_chip_animator, animator)
        animator.start()
    }

    fun applyTextInputStyle(
        inputLayout: TextInputLayout,
        editText: EditText,
        context: Context
    ) {
        // Material owns the EditText background and several internal labels. Give them one
        // palette owner so the generic window pass cannot replace the contrast-aware stroke.
        if (inputLayout.getTag(R.id.cairn_theme_skip) != true) {
            inputLayout.setTag(R.id.cairn_theme_skip, true)
            val listener = CairnTheme.Listener { applyTextInputStyle(inputLayout, editText, context) }
            inputLayout.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    CairnTheme.addListener(listener)
                    listener.onThemeChanged()
                }

                override fun onViewDetachedFromWindow(v: View) = CairnTheme.removeListener(listener)
            })
            if (inputLayout.isAttachedToWindow) CairnTheme.addListener(listener)
        }
        val primary = CairnTheme.color(context, R.color.cairn_primary)
        val surface = CairnTheme.color(context, R.color.cairn_surface)
        val textPrimary = CairnTheme.color(context, R.color.cairn_text_primary)
        val textSecondary = CairnTheme.color(context, R.color.cairn_text_secondary)
        val error = CairnTheme.color(context, R.color.cairn_error)
        val isDark = ColorUtils.calculateLuminance(surface) < 0.5
        // MD2 Outlined TextField unfocused stroke must contrast against elevated dialog surfaces too.
        val unfocusedStroke = if (isDark) {
            ColorUtils.setAlphaComponent(textPrimary, 0x61)
        } else {
            ColorUtils.setAlphaComponent(textPrimary, 0x52)
        }
        val disabledStroke = ColorUtils.setAlphaComponent(textPrimary, if (isDark) 0x2E else 0x26)

        val strokeCsl = ColorStateList(
            arrayOf(FOCUSED_STATE, HOVERED_STATE, DISABLED_STATE, DEFAULT_STATE),
            intArrayOf(primary, primary, disabledStroke, unfocusedStroke)
        )
        if (inputLayout.boxBackgroundMode == TextInputLayout.BOX_BACKGROUND_OUTLINE) {
            inputLayout.boxBackgroundColor = Color.TRANSPARENT
        }
        inputLayout.setBoxStrokeColorStateList(strokeCsl)
        inputLayout.defaultHintTextColor = ColorStateList.valueOf(textSecondary)
        inputLayout.hintTextColor = ColorStateList.valueOf(primary)
        inputLayout.setHelperTextColor(ColorStateList.valueOf(textSecondary))
        inputLayout.placeholderTextColor = ColorStateList.valueOf(textSecondary)
        inputLayout.setCounterTextColor(ColorStateList.valueOf(textSecondary))
        inputLayout.setCounterOverflowTextColor(ColorStateList.valueOf(error))
        inputLayout.setErrorTextColor(ColorStateList.valueOf(error))
        inputLayout.setErrorIconTintList(ColorStateList.valueOf(error))
        inputLayout.boxStrokeErrorColor = ColorStateList.valueOf(error)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            inputLayout.cursorColor = ColorStateList.valueOf(primary)
            inputLayout.cursorErrorColor = ColorStateList.valueOf(error)
        }
        inputLayout.setStartIconTintList(ColorStateList.valueOf(textSecondary))
        inputLayout.setEndIconTintList(ColorStateList.valueOf(textSecondary))

        editText.setTextColor(textPrimary)
        editText.setHintTextColor(textSecondary)
        editText.highlightColor = ColorUtils.setAlphaComponent(primary, 0x3D)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            editText.textCursorDrawable = GradientDrawable().apply {
                setSize((2 * context.resources.displayMetrics.density).toInt().coerceAtLeast(2), 0)
                setColor(primary)
            }
        }
    }

    fun applySliderStyle(slider: Slider, context: Context) {
        val primary = CairnTheme.color(context, R.color.cairn_primary)
        val divider = CairnTheme.color(context, R.color.cairn_divider)
        val halo = ColorUtils.setAlphaComponent(primary, 0x29)
        slider.trackActiveTintList = ColorStateList.valueOf(primary)
        slider.trackInactiveTintList = ColorStateList.valueOf(divider)
        slider.thumbTintList = ColorStateList.valueOf(primary)
        slider.haloTintList = ColorStateList.valueOf(halo)
        slider.tickActiveTintList = ColorStateList.valueOf(Color.TRANSPARENT)
        slider.tickInactiveTintList = ColorStateList.valueOf(Color.TRANSPARENT)
    }

    fun applyOutlinedButtonStyle(button: MaterialButton, context: Context) {
        val primary = CairnTheme.color(context, R.color.cairn_primary)
        val divider = CairnTheme.color(context, R.color.cairn_divider)
        button.strokeColor = ColorStateList.valueOf(divider)
        button.setTextColor(primary)
        button.iconTint = ColorStateList.valueOf(primary)
        button.rippleColor = ColorStateList.valueOf(ColorUtils.setAlphaComponent(primary, 0x24))
    }

    fun applyContainedButtonStyle(button: MaterialButton, context: Context) {
        val primary = CairnTheme.color(context, R.color.cairn_primary)
        val onPrimary = CairnTheme.color(context, R.color.cairn_on_primary)
        button.backgroundTintList = ColorStateList.valueOf(primary)
        button.setTextColor(onPrimary)
        button.iconTint = ColorStateList.valueOf(onPrimary)
        button.rippleColor = ColorStateList.valueOf(ColorUtils.setAlphaComponent(onPrimary, 0x33))
    }
}
