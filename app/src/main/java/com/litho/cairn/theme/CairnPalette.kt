package com.litho.cairn.theme

import android.content.Context
import androidx.annotation.ColorInt
import androidx.annotation.ColorRes
import androidx.core.content.ContextCompat
import com.litho.cairn.R

/**
 * Every `cairn_*` color role used by layouts, drawables and Kotlin code.
 *
 * Accent roles plus neutral background/surface/divider/badge roles are dynamic so non-brand
 * themes can softly harmonize the entire app while preserving MD2 elevation overlays and contrast.
 * Core text & error roles remain anchored for consistent legibility.
 */
enum class Role(@param:ColorRes val res: Int, val dynamic: Boolean) {
    TEXT_PRIMARY(R.color.cairn_text_primary, false),
    TEXT_SECONDARY(R.color.cairn_text_secondary, false),
    ON_PRIMARY(R.color.cairn_on_primary, true),
    ON_SECONDARY(R.color.cairn_on_secondary, true),
    ON_ERROR(R.color.cairn_on_error, false),
    BACKGROUND(R.color.cairn_background, true),
    SURFACE(R.color.cairn_surface, true),
    ERROR(R.color.cairn_error, false),
    FAVORITE_ACTIVE(R.color.cairn_favorite_active, false),
    PRIMARY(R.color.cairn_primary, true),
    PRIMARY_VARIANT(R.color.cairn_primary_variant, true),
    SECONDARY(R.color.cairn_secondary, true),
    SECONDARY_VARIANT(R.color.cairn_secondary_variant, true),
    SECONDARY_TEXT(R.color.cairn_secondary_text, true),
    SURFACE_ELEVATED(R.color.cairn_surface_elevated, true),
    DIVIDER(R.color.cairn_divider, true),
    BADGE_ONLINE_BG(R.color.cairn_badge_online_bg, true),
    BADGE_ONLINE_TEXT(R.color.cairn_badge_online_text, true);

    companion object {
        private val byRes: Map<Int, Role> = entries.associateBy { it.res }

        fun fromRes(@ColorRes res: Int): Role? = byRes[res]
    }
}

/**
 * Immutable set of resolved ARGB colors, one per [Role], plus optional subtle ambient tones
 * for non-player backgrounds and the MiniPlayer card. Compared by identity on purpose:
 * [CairnTheme] hands out cached instances so views can be tagged with the palette they reflect.
 */
class CairnPalette(
    private val colors: IntArray,
    val ambientTop: Int = colors[Role.BACKGROUND.ordinal],
    val miniSurface: Int = colors[Role.SURFACE.ordinal]
) {

    val isTinted: Boolean
        get() = ambientTop != this[Role.BACKGROUND] || miniSurface != this[Role.SURFACE]

    operator fun get(role: Role): Int = colors[role.ordinal]

    fun copy(
        overrides: Map<Role, Int>,
        ambientTop: Int = this.ambientTop,
        miniSurface: Int = this.miniSurface
    ): CairnPalette {
        val next = colors.copyOf()
        for ((role, color) in overrides) next[role.ordinal] = color
        return CairnPalette(next, ambientTop = ambientTop, miniSurface = miniSurface)
    }

    companion object {
        /** Reads the compiled `@color/cairn_*` values for the configuration (day / night) of [context]. */
        fun fromResources(context: Context): CairnPalette {
            val values = IntArray(Role.entries.size) { ContextCompat.getColor(context, Role.entries[it].res) }
            return CairnPalette(values)
        }

        /** Pure-JVM constructor for unit tests. */
        internal fun fromArray(colors: IntArray): CairnPalette {
            require(colors.size == Role.entries.size) {
                "Expected ${Role.entries.size} roles, got ${colors.size}"
            }
            return CairnPalette(colors.copyOf())
        }
    }
}

@ColorInt
internal fun CairnPalette.accent(): Int = this[Role.SECONDARY]
