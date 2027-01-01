package com.litho.cairn.theme

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.PorterDuff
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.DrawableWrapper
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.view.View
import android.widget.AbsListView
import android.widget.CheckedTextView
import android.widget.CompoundButton
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.widget.CheckedTextViewCompat
import androidx.core.widget.CompoundButtonCompat
import androidx.core.widget.ImageViewCompat
import androidx.core.widget.TextViewCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.Chip
import com.google.android.material.color.MaterialColors
import com.google.android.material.elevation.ElevationOverlayProvider
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.navigation.NavigationBarView
import com.google.android.material.progressindicator.BaseProgressIndicator
import com.google.android.material.shape.MaterialShapeDrawable
import com.google.android.material.slider.Slider
import com.google.android.material.switchmaterial.SwitchMaterial
import com.google.android.material.tabs.TabLayout
import com.google.android.material.textfield.TextInputLayout
import com.litho.cairn.R
import java.util.IdentityHashMap

/** Recolors inflated views in place between [CairnPalette] instances by matching RGB values. */
internal class ViewRetinter(
    private val from: CairnPalette,
    private val to: CairnPalette,
    private val base: CairnPalette
) {

    private val fgMap = HashMap<Int, Int>()
    private val bgMap = HashMap<Int, Int>()
    private val exactFgMap = HashMap<Int, Int>()
    private val exactBgMap = HashMap<Int, Int>()
    private val fgCache = IdentityHashMap<ColorStateList, ColorStateList>()
    private val bgCache = IdentityHashMap<ColorStateList, ColorStateList>()
    private var cachedOverlayProvider: ElevationOverlayProvider? = null

    private fun overlayProvider(context: Context): ElevationOverlayProvider {
        return cachedOverlayProvider ?: ElevationOverlayProvider(context).also { cachedOverlayProvider = it }
    }

    init {
        // First role wins on equal RGB, so the order resolves the few legitimate collisions
        // (e.g. white "on" color vs. white surface). Translucent roles (e.g. dark #1FFFFFFF divider)
        // are keyed by full ARGB so they do not collide with opaque colors sharing the same RGB.
        for (role in FOREGROUND_ORDER) {
            val fromColor = from[role]
            val toColor = to[role]
            if ((fromColor ushr 24) < 0xFF) {
                exactFgMap.putIfAbsent(fromColor, toColor)
            } else {
                fgMap.putIfAbsent(fromColor and RGB, toColor and RGB)
            }
        }
        for (role in BACKGROUND_ORDER) {
            val fromColor = from[role]
            val toColor = to[role]
            if ((fromColor ushr 24) < 0xFF) {
                exactBgMap.putIfAbsent(fromColor, toColor)
            } else {
                bgMap.putIfAbsent(fromColor and RGB, toColor and RGB)
            }
        }
    }

    private fun mapFg(color: Int): Int = lookup(fgMap, exactFgMap, color)

    private fun mapBg(color: Int): Int = lookup(bgMap, exactBgMap, color)

    private fun lookup(rgbMap: HashMap<Int, Int>, exactMap: HashMap<Int, Int>, color: Int): Int {
        exactMap[color]?.let { return it }
        val mapped = rgbMap[color and RGB] ?: return color
        return (color and ALPHA) or mapped
    }

    private fun csl(src: ColorStateList?, background: Boolean): ColorStateList? {
        if (src == null) return null
        val cache = if (background) bgCache else fgCache
        cache[src]?.let { return it }
        val mapper: (Int) -> Int = if (background) ::mapBg else ::mapFg
        val result = rebuild(src, mapper)
        cache[src] = result
        cache[result] = result
        return result
    }

    private fun rebuild(src: ColorStateList, mapper: (Int) -> Int): ColorStateList {
        if (!src.isStateful) {
            val mapped = mapper(src.defaultColor)
            return if (mapped == src.defaultColor) src else ColorStateList.valueOf(mapped)
        }
        val count = PROBE_POSITIVE_STATES.size
        val colors = IntArray(count)
        var changed = false
        for (mask in 0 until count) {
            val original = src.getColorForState(PROBE_POSITIVE_STATES[mask], src.defaultColor)
            val mapped = mapper(original)
            if (mapped != original) changed = true
            colors[mask] = mapped
        }
        if (!changed) return src
        return ColorStateList(PROBE_EXPLICIT_STATES, colors)
    }

    fun apply(v: View) {
        if (v is CairnThemeAware) v.onCairnThemeChanged(from, to)
        applyBackground(v)
        applyGeneric(v)
        when (v) {
            is MaterialButton -> button(v)
            is MaterialCardView -> card(v)
            is Chip -> chip(v)
            is FloatingActionButton -> fab(v)
            is Slider -> slider(v)
            is BaseProgressIndicator<*> -> progress(v)
            is NavigationBarView -> navigation(v)
            is TabLayout -> tabs(v)
            is TextInputLayout -> textInputLayout(v)
        }
        if (v is CompoundButton) compound(v)
        if (v is CheckedTextView) checkedText(v)
        if (v is SwitchMaterial) {
            switchMaterial(v)
        } else if (v is SwitchCompat) {
            switchCompat(v)
        }
    }

    private fun elevatedSurface(context: Context, surfaceColor: Int, elevationPx: Float): Int {
        if (elevationPx <= 0f) return surfaceColor
        val provider = overlayProvider(context)
        if (!provider.isThemeElevationOverlayEnabled) return surfaceColor
        // Returning to the compiled base surface lets MaterialShapeDrawable apply its native overlay once.
        if (to === base && surfaceColor == base[Role.SURFACE]) return surfaceColor
        return provider.compositeOverlay(surfaceColor, elevationPx)
    }

    private fun applyBackground(v: View) {
        if (v.getTag(R.id.cairn_theme_ambient_host) == true) {
            if (to.isTinted) {
                val mid = CairnColorMath.blend(to[Role.BACKGROUND], to.ambientTop, 0.35f)
                v.background = GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(to.ambientTop, mid, to[Role.BACKGROUND])
                )
            } else {
                v.setBackgroundColor(to[Role.BACKGROUND])
            }
            return
        }

        // Components that manage their own background drawable are recolored via their own API.
        if (v is MaterialButton || v is MaterialCardView || v is Chip || v is FloatingActionButton) return

        val d = unwrapDrawable(v.background)
        if (d is MaterialShapeDrawable) {
            val isSurface = v.getTag(R.id.cairn_theme_surface_overlay) == true ||
                (d.fillColor?.defaultColor?.and(RGB) == (from[Role.SURFACE] and RGB))
            val elev = if (d.isElevationOverlayEnabled) {
                (d.elevation + d.parentAbsoluteElevation).takeIf { it > 0f } ?: ViewCompat.getElevation(v)
            } else {
                0f
            }
            if (isSurface && elev > 0f) {
                v.setTag(R.id.cairn_theme_surface_overlay, true)
                d.fillColor = ColorStateList.valueOf(elevatedSurface(v.context, to[Role.SURFACE], elev))
                val stroke = d.strokeColor
                val newStroke = csl(stroke, false)
                if (newStroke !== stroke) d.strokeColor = newStroke
                return
            }
        } else if (d is ColorDrawable) {
            val isSurface = v.getTag(R.id.cairn_theme_surface_overlay) == true ||
                (d.color and RGB) == (from[Role.SURFACE] and RGB)
            val elev = ViewCompat.getElevation(v)
            if (isSurface && elev > 0f && overlayProvider(v.context).isThemeElevationOverlayEnabled) {
                v.setTag(R.id.cairn_theme_surface_overlay, true)
                d.mutate()
                d.color = elevatedSurface(v.context, to[Role.SURFACE], elev)
                return
            }
        }

        drawable(v.background)
    }

    private tailrec fun unwrapDrawable(d: Drawable?): Drawable? = when (d) {
        is DrawableWrapper -> unwrapDrawable(d.drawable)
        else -> d
    }

    private fun applyGeneric(v: View) {
        val bgTint = ViewCompat.getBackgroundTintList(v)
        val newBgTint = csl(bgTint, true)
        if (newBgTint !== bgTint) ViewCompat.setBackgroundTintList(v, newBgTint)

        if (v is TextView) {
            val text = v.textColors
            val newText = csl(text, false)
            if (newText !== text) v.setTextColor(newText)
            val hint = v.hintTextColors
            val newHint = csl(hint, false)
            if (newHint !== hint) v.setHintTextColor(newHint)
            val compoundTint = TextViewCompat.getCompoundDrawableTintList(v)
            val newCompoundTint = csl(compoundTint, false)
            if (newCompoundTint !== compoundTint) TextViewCompat.setCompoundDrawableTintList(v, newCompoundTint)
        }
        if (v is ImageView) {
            val tint = ImageViewCompat.getImageTintList(v)
            val newTint = csl(tint, false)
            if (newTint !== tint) ImageViewCompat.setImageTintList(v, newTint)
        }
    }

    private fun drawable(d: Drawable?) {
        when (d) {
            null -> Unit
            is ColorDrawable -> {
                val mapped = mapBg(d.color)
                if (mapped != d.color) {
                    d.mutate()
                    d.color = mapped
                }
            }
            is MaterialShapeDrawable -> {
                val fill = d.fillColor
                val newFill = csl(fill, true)
                if (newFill !== fill) d.fillColor = newFill
                val stroke = d.strokeColor
                val newStroke = csl(stroke, false)
                if (newStroke !== stroke) d.strokeColor = newStroke
            }
            is GradientDrawable -> {
                val color = d.color
                val newColor = csl(color, true)
                if (newColor !== color) {
                    d.mutate()
                    d.color = newColor
                }
            }
            is DrawableWrapper -> drawable(d.drawable)
            is LayerDrawable -> for (i in 0 until d.numberOfLayers) drawable(d.getDrawable(i))
            else -> Unit
        }
    }

    private fun scaleAlpha(color: Int, alpha: Int): Int {
        val scaled = ((Color.alpha(color) * alpha) / 255).coerceIn(0, 255)
        return ColorUtils.setAlphaComponent(color, scaled)
    }

    private fun textInputLayout(v: TextInputLayout) {
        val primary = to[Role.PRIMARY]
        val divider = to[Role.DIVIDER]
        val textSecondary = to[Role.TEXT_SECONDARY]
        val error = to[Role.ERROR]
        v.setBoxStrokeColorStateList(
            ColorStateList(
                arrayOf(
                    intArrayOf(android.R.attr.state_focused),
                    intArrayOf(android.R.attr.state_hovered),
                    intArrayOf(-android.R.attr.state_enabled),
                    intArrayOf()
                ),
                intArrayOf(primary, primary, scaleAlpha(divider, 0x61), divider)
            )
        )
        v.defaultHintTextColor = ColorStateList.valueOf(textSecondary)
        v.hintTextColor = ColorStateList.valueOf(primary)
        v.setHelperTextColor(ColorStateList.valueOf(textSecondary))
        v.setErrorTextColor(ColorStateList.valueOf(error))
        v.boxStrokeErrorColor = ColorStateList.valueOf(error)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            v.cursorColor = ColorStateList.valueOf(primary)
        }
    }

    private fun button(v: MaterialButton) {
        val bg = v.backgroundTintList
        val newBg = csl(bg, true)
        if (newBg !== bg) v.backgroundTintList = newBg
        val stroke = v.strokeColor
        val newStroke = csl(stroke, false)
        if (newStroke !== stroke) v.strokeColor = newStroke
        val icon = v.iconTint
        val newIcon = csl(icon, false)
        if (newIcon !== icon) v.iconTint = newIcon
        val ripple = v.rippleColor
        val newRipple = csl(ripple, false)
        if (newRipple !== ripple) v.rippleColor = newRipple
    }

    private fun card(v: MaterialCardView) {
        if (v.id == R.id.miniPlayerCard || v.id == R.id.miniPlayer) {
            v.setTag(R.id.cairn_theme_surface_overlay, true)
            v.setCardBackgroundColor(elevatedSurface(v.context, to.miniSurface, v.cardElevation))
        } else {
            val bg = v.cardBackgroundColor
            val isElevatedSurface = v.cardElevation > 0f && (
                v.getTag(R.id.cairn_theme_surface_overlay) == true ||
                    (bg.defaultColor and RGB) == (from[Role.SURFACE] and RGB)
                )
            if (isElevatedSurface) {
                v.setTag(R.id.cairn_theme_surface_overlay, true)
                v.setCardBackgroundColor(elevatedSurface(v.context, to[Role.SURFACE], v.cardElevation))
            } else {
                val newBg = csl(bg, true)
                if (newBg !== bg && newBg != null) v.setCardBackgroundColor(newBg)
            }
        }
        val stroke = v.strokeColorStateList
        val newStroke = csl(stroke, false)
        if (newStroke !== stroke && newStroke != null) v.setStrokeColor(newStroke)
        val ripple = v.rippleColor
        val newRipple = csl(ripple, false)
        if (newRipple !== ripple && newRipple != null) v.rippleColor = newRipple
    }

    private fun chip(v: Chip) {
        val night = (v.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val surface = to[Role.SURFACE]
        val primary = to[Role.PRIMARY]
        val secondary = to[Role.SECONDARY]
        val onSurface = to[Role.TEXT_PRIMARY]
        val disabledBg = MaterialColors.layer(surface, onSurface, 0.08f)
        val disabledText = ColorUtils.setAlphaComponent(onSurface, (255 * 0.38f).toInt())

        if (v.isCheckable) {
            val checkedBg = MaterialColors.layer(surface, primary, if (night) 0.28f else 0.18f)
            val uncheckedBg = if (to.isTinted) {
                MaterialColors.layer(surface, secondary, if (night) 0.14f else 0.09f)
            } else {
                MaterialColors.layer(surface, onSurface, 0.10f)
            }
            v.chipBackgroundColor = ColorStateList(CHIP_CHOICE_STATES, intArrayOf(checkedBg, uncheckedBg, disabledBg))
            v.setTextColor(ColorStateList(CHIP_CHOICE_STATES, intArrayOf(primary, onSurface, disabledText)))
        } else {
            val enabledBg = if (to.isTinted) {
                MaterialColors.layer(surface, secondary, if (night) 0.18f else 0.12f)
            } else {
                MaterialColors.layer(surface, onSurface, 0.10f)
            }
            v.chipBackgroundColor = ColorStateList(CHIP_ACTION_STATES, intArrayOf(enabledBg, disabledBg))
            v.setTextColor(ColorStateList(CHIP_ACTION_STATES, intArrayOf(onSurface, disabledText)))
        }

        v.rippleColor = ColorStateList.valueOf(ColorUtils.setAlphaComponent(primary, 0x29))
        val stroke = v.chipStrokeColor
        val newStroke = csl(stroke, false)
        if (newStroke !== stroke) v.chipStrokeColor = newStroke
        val icon = v.chipIconTint
        val newIcon = csl(icon, false)
        if (newIcon !== icon) v.chipIconTint = newIcon
        val checked = v.checkedIconTint
        val newChecked = csl(checked, false)
        if (newChecked !== checked) v.checkedIconTint = newChecked
    }

    private fun fab(v: FloatingActionButton) {
        val bg = v.backgroundTintList
        val newBg = csl(bg, true)
        if (newBg !== bg) v.backgroundTintList = newBg
        val ripple = v.rippleColorStateList
        val newRipple = csl(ripple, false)
        if (newRipple !== ripple && newRipple != null) v.setRippleColor(newRipple)
    }

    private fun slider(v: Slider) {
        v.thumbTintList = remap(v.thumbTintList)
        v.haloTintList = remap(v.haloTintList)
        v.trackActiveTintList = remap(v.trackActiveTintList)
        v.trackInactiveTintList = remap(v.trackInactiveTintList)
        v.tickActiveTintList = remap(v.tickActiveTintList)
        v.tickInactiveTintList = remap(v.tickInactiveTintList)
    }

    private fun remap(list: ColorStateList): ColorStateList = csl(list, false) ?: list

    private fun progress(v: BaseProgressIndicator<*>) {
        val colors = v.indicatorColor
        val mapped = IntArray(colors.size) { mapFg(colors[it]) }
        if (!mapped.contentEquals(colors)) v.setIndicatorColor(*mapped)
        val track = v.trackColor
        val newTrack = mapBg(track)
        if (newTrack != track) v.trackColor = newTrack
    }

    private fun navigation(v: NavigationBarView) {
        val icons = v.itemIconTintList
        val newIcons = csl(icons, false)
        if (newIcons !== icons) v.itemIconTintList = newIcons
        val text = v.itemTextColor
        val newText = csl(text, false)
        if (newText !== text) v.itemTextColor = newText
        val ripple = v.itemRippleColor
        val newRipple = csl(ripple, false)
        if (newRipple !== ripple) v.itemRippleColor = newRipple
    }

    private fun tabs(v: TabLayout) {
        val text = v.tabTextColors
        val newText = csl(text, false)
        if (newText !== text && newText != null) {
            v.tabTextColors = newText
            val selected = newText.getColorForState(intArrayOf(android.R.attr.state_selected), newText.defaultColor)
            v.setSelectedTabIndicatorColor(selected)
        }
        val icon = v.tabIconTint
        val newIcon = csl(icon, false)
        if (newIcon !== icon) v.tabIconTint = newIcon
        val ripple = v.tabRippleColor
        val newRipple = csl(ripple, false)
        if (newRipple !== ripple) v.tabRippleColor = newRipple
    }

    private fun compound(v: CompoundButton) {
        val tint = CompoundButtonCompat.getButtonTintList(v)
        val newTint = csl(tint, false)
        if (newTint !== tint) CompoundButtonCompat.setButtonTintList(v, newTint)
    }

    private fun checkedText(v: CheckedTextView) {
        val tint = CheckedTextViewCompat.getCheckMarkTintList(v)
        val newTint = csl(tint, false)
        if (newTint !== tint) CheckedTextViewCompat.setCheckMarkTintList(v, newTint)
        drawable(v.checkMarkDrawable)

        // MaterialAlertDialog single/multi-choice rows render the radio/checkbox via start compound
        // drawable whose theme tint is baked into the drawable rather than compoundDrawableTintList.
        val isDialogChoiceRow = v.id == android.R.id.text1 &&
            (v.parent as? AbsListView)?.choiceMode?.let { it != AbsListView.CHOICE_MODE_NONE } == true
        if (isDialogChoiceRow) {
            val choiceTint = choiceIndicatorTint()
            if (v.compoundDrawablesRelative[0] != null || v.compoundDrawables[0] != null) {
                TextViewCompat.setCompoundDrawableTintMode(v, PorterDuff.Mode.SRC_IN)
                TextViewCompat.setCompoundDrawableTintList(v, choiceTint)
            } else if (v.checkMarkDrawable != null && tint == null) {
                CheckedTextViewCompat.setCheckMarkTintList(v, choiceTint)
            }
        }
    }

    private fun choiceIndicatorTint(): ColorStateList {
        val onSurface = to[Role.TEXT_PRIMARY]
        return ColorStateList(
            CHOICE_INDICATOR_STATES,
            intArrayOf(
                to[Role.SECONDARY],
                ColorUtils.setAlphaComponent(onSurface, 0x99),
                ColorUtils.setAlphaComponent(onSurface, 0x61)
            )
        )
    }

    private fun switchMaterial(v: SwitchMaterial) {
        val density = v.resources.displayMetrics.density
        val surface = to[Role.SURFACE]
        val accent = to[Role.SECONDARY]
        val onSurface = to[Role.TEXT_PRIMARY]
        val isDark = ColorUtils.calculateLuminance(surface) < 0.5
        val thumbOff = if (isDark) {
            MaterialColors.layer(surface, onSurface, 0.74f)
        } else {
            overlayProvider(v.context).let {
                if (it.isThemeElevationOverlayEnabled) it.compositeOverlay(surface, 1f * density) else surface
            }
        }
        val trackOff = MaterialColors.layer(surface, onSurface, if (isDark) 0.42f else 0.34f)

        v.thumbTintList = ColorStateList(
            SWITCH_STATES,
            intArrayOf(
                accent,
                thumbOff,
                MaterialColors.layer(surface, accent, MaterialColors.ALPHA_DISABLED),
                MaterialColors.layer(surface, onSurface, if (isDark) 0.36f else MaterialColors.ALPHA_LOW)
            )
        )
        v.trackTintList = ColorStateList(
            SWITCH_STATES,
            intArrayOf(
                MaterialColors.layer(surface, accent, MaterialColors.ALPHA_MEDIUM),
                trackOff,
                MaterialColors.layer(surface, accent, MaterialColors.ALPHA_LOW),
                MaterialColors.layer(surface, onSurface, if (isDark) 0.22f else MaterialColors.ALPHA_LOW)
            )
        )
    }

    private fun switchCompat(v: SwitchCompat) {
        val thumb = v.thumbTintList
        val newThumb = csl(thumb, false)
        if (newThumb !== thumb) v.thumbTintList = newThumb
        val track = v.trackTintList
        val newTrack = csl(track, false)
        if (newTrack !== track) v.trackTintList = newTrack
    }

    companion object {
        private const val RGB = 0x00FFFFFF
        private const val ALPHA = 0xFF000000.toInt()

        private val SWITCH_STATES = arrayOf(
            intArrayOf(android.R.attr.state_enabled, android.R.attr.state_checked),
            intArrayOf(android.R.attr.state_enabled, -android.R.attr.state_checked),
            intArrayOf(-android.R.attr.state_enabled, android.R.attr.state_checked),
            intArrayOf(-android.R.attr.state_enabled, -android.R.attr.state_checked)
        )

        private val CHOICE_INDICATOR_STATES = arrayOf(
            intArrayOf(android.R.attr.state_enabled, android.R.attr.state_checked),
            intArrayOf(android.R.attr.state_enabled, -android.R.attr.state_checked),
            intArrayOf()
        )

        private val CHIP_CHOICE_STATES = arrayOf(
            intArrayOf(android.R.attr.state_enabled, android.R.attr.state_checked),
            intArrayOf(android.R.attr.state_enabled),
            intArrayOf()
        )

        private val CHIP_ACTION_STATES = arrayOf(
            intArrayOf(android.R.attr.state_enabled),
            intArrayOf()
        )

        private val PROBE_ATTRS = intArrayOf(
            android.R.attr.state_enabled,
            android.R.attr.state_pressed,
            android.R.attr.state_focused,
            android.R.attr.state_selected,
            android.R.attr.state_checked,
            android.R.attr.state_activated
        )

        private val PROBE_POSITIVE_STATES: Array<IntArray> = Array(1 shl PROBE_ATTRS.size) { mask ->
            val count = Integer.bitCount(mask)
            val arr = IntArray(count)
            var idx = 0
            for (i in PROBE_ATTRS.indices) {
                if ((mask ushr i) and 1 == 1) arr[idx++] = PROBE_ATTRS[i]
            }
            arr
        }

        private val PROBE_EXPLICIT_STATES: Array<IntArray> = Array(1 shl PROBE_ATTRS.size) { mask ->
            IntArray(PROBE_ATTRS.size) { i ->
                if ((mask ushr i) and 1 == 1) PROBE_ATTRS[i] else -PROBE_ATTRS[i]
            }
        }

        private val FOREGROUND_ORDER = arrayOf(
            Role.TEXT_PRIMARY, Role.TEXT_SECONDARY, Role.ON_PRIMARY, Role.ON_SECONDARY, Role.ON_ERROR,
            Role.PRIMARY, Role.SECONDARY, Role.SECONDARY_TEXT, Role.PRIMARY_VARIANT, Role.SECONDARY_VARIANT,
            Role.BADGE_ONLINE_TEXT, Role.ERROR, Role.FAVORITE_ACTIVE,
            Role.BACKGROUND, Role.SURFACE, Role.SURFACE_ELEVATED, Role.DIVIDER, Role.BADGE_ONLINE_BG
        )

        private val BACKGROUND_ORDER = arrayOf(
            Role.BACKGROUND, Role.SURFACE, Role.SURFACE_ELEVATED, Role.DIVIDER, Role.BADGE_ONLINE_BG,
            Role.PRIMARY, Role.SECONDARY, Role.PRIMARY_VARIANT, Role.SECONDARY_VARIANT, Role.ERROR,
            Role.SECONDARY_TEXT, Role.FAVORITE_ACTIVE, Role.BADGE_ONLINE_TEXT,
            Role.ON_PRIMARY, Role.ON_SECONDARY, Role.ON_ERROR, Role.TEXT_PRIMARY, Role.TEXT_SECONDARY
        )
    }
}

/** Custom views that draw with palette colors implement this to refresh their own paints. */
interface CairnThemeAware {
    fun onCairnThemeChanged(from: CairnPalette, to: CairnPalette)
}
