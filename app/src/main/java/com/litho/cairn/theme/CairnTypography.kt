package com.litho.cairn.theme

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.tabs.TabLayout
import com.google.android.material.textfield.TextInputLayout
import com.litho.cairn.R
import com.litho.cairn.ui.player.VerbatimLyricTextView
import java.util.WeakHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Runtime typography engine pairing metric-normalized Noto Serif SC (600 SemiBold) for editorial
 * display titles & primary lyrics with Noto Sans SC (400 Regular / 500 Medium / 700 Bold) for
 * crisp MD2 UI hierarchy, with lossless zero-recreate switching back to Android's system font.
 */
object CairnTypography {

    enum class FontMode(val code: Int) {
        /** Noto Serif SC (display titles & primary lyrics) + Noto Sans SC (400/500/700 UI hierarchy). */
        EDITORIAL(0),
        /** Standard Android system typeface everywhere. */
        SYSTEM(1);

        companion object {
            fun fromCode(code: Int): FontMode = entries.firstOrNull { it.code == code } ?: EDITORIAL
            fun fromName(name: String?): FontMode? = entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
        }
    }

    enum class Role {
        SERIF_DISPLAY,
        SANS_REGULAR,
        SANS_MEDIUM,
        SANS_BOLD
    }

    fun interface Listener {
        fun onTypographyChanged(mode: FontMode)
    }

    private data class TextOrigin(
        val typeface: Typeface?,
        val style: Int,
        val weight: Int
    )

    private data class InputLayoutOrigin(
        val typeface: Typeface?
    )

    private const val KEY_FONT_MODE = "typography_font_mode"

    private var initialized = false
    private lateinit var prefs: SharedPreferences

    @Volatile
    var mode: FontMode = FontMode.EDITORIAL
        private set

    private val activities = WeakHashMap<Activity, Boolean>()
    private val attachedWindows = WeakHashMap<Window, Boolean>()
    private val listeners = CopyOnWriteArrayList<Listener>()

    @Volatile private var cachedSerifDisplay: Typeface? = null
    @Volatile private var cachedSansRegular: Typeface? = null
    @Volatile private var cachedSansMedium: Typeface? = null
    @Volatile private var cachedSansBold: Typeface? = null
    private val systemMedium: Typeface by lazy { Typeface.create("sans-serif-medium", Typeface.NORMAL) }

    fun init(app: Application) {
        if (initialized) return
        initialized = true
        prefs = app.getSharedPreferences(CairnTheme.PREFS_NAME, Context.MODE_PRIVATE)
        mode = FontMode.fromCode(prefs.getInt(KEY_FONT_MODE, FontMode.EDITORIAL.code))

        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityPostCreated(activity: Activity, savedInstanceState: Bundle?) {
                activities[activity] = true
                // Apply synchronously right after setContentView() on API 29+ to prevent Frame-1 jump.
                activity.window?.decorView?.let { decor ->
                    applyToHierarchy(decor)
                }
            }

            override fun onActivityStarted(activity: Activity) {
                activities[activity] = true
                val decor = activity.window?.decorView ?: return
                applyToHierarchy(decor)
                // Second pass catches lazily attached Fragment views & Toolbar titles.
                decor.post {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        applyToHierarchy(decor)
                    }
                }
            }

            override fun onActivityResumed(activity: Activity) {
                activities[activity] = true
            }

            override fun onActivityDestroyed(activity: Activity) {
                activities.remove(activity)
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        })
    }

    fun attachWindow(window: Window) {
        attachedWindows[window] = true
    }

    fun setMode(context: Context, newMode: FontMode) {
        if (!initialized) {
            val app = context.applicationContext as? Application
            if (app != null) init(app)
        }
        if (mode == newMode) return
        mode = newMode
        if (initialized) {
            prefs.edit().putInt(KEY_FONT_MODE, newMode.code).apply()
        } else {
            context.applicationContext.getSharedPreferences(CairnTheme.PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_FONT_MODE, newMode.code)
                .apply()
        }
        applyToAllActiveWindows()
        for (listener in listeners) {
            listener.onTypographyChanged(newMode)
        }
    }

    fun addListener(listener: Listener) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun markRole(view: TextView, role: Role) {
        view.setTag(R.id.cairn_typography_role, role)
        applyToTextView(view)
    }

    fun serifDisplay(context: Context): Typeface {
        if (mode == FontMode.SYSTEM) return Typeface.DEFAULT_BOLD
        return cachedSerifDisplay ?: loadFont(context, R.font.noto_serif_sc_semibold, Typeface.SERIF)
            .also { cachedSerifDisplay = it }
    }

    fun sansRegular(context: Context): Typeface {
        if (mode == FontMode.SYSTEM) return Typeface.DEFAULT
        return cachedSansRegular ?: loadFont(context, R.font.noto_sans_sc_regular, Typeface.SANS_SERIF)
            .also { cachedSansRegular = it }
    }

    fun sansMedium(context: Context): Typeface {
        if (mode == FontMode.SYSTEM) return systemMedium
        return cachedSansMedium ?: loadFont(context, R.font.noto_sans_sc_medium, systemMedium)
            .also { cachedSansMedium = it }
    }

    fun sansBold(context: Context): Typeface {
        if (mode == FontMode.SYSTEM) return Typeface.DEFAULT_BOLD
        return cachedSansBold ?: loadFont(context, R.font.noto_sans_sc_bold, Typeface.DEFAULT_BOLD)
            .also { cachedSansBold = it }
    }

    fun lyricPrimary(context: Context): Typeface =
        if (mode == FontMode.EDITORIAL) serifDisplay(context) else systemMedium

    fun applyToHierarchy(root: View) {
        when (root) {
            is MaterialToolbar -> {
                for (i in 0 until root.childCount) {
                    val child = root.getChildAt(i)
                    if (child is TextView) {
                        if (child.getTag(R.id.cairn_typography_role) == null && textSizeSp(child) >= 17f) {
                            child.setTag(R.id.cairn_typography_role, Role.SERIF_DISPLAY)
                        }
                        applyToTextView(child)
                    } else if (child is ViewGroup) {
                        applyToHierarchy(child)
                    }
                }
                return
            }

            is TextInputLayout -> {
                applyToTextInputLayout(root)
                for (i in 0 until root.childCount) {
                    applyToHierarchy(root.getChildAt(i))
                }
                return
            }

            is TabLayout -> {
                applyToTabLayoutRecursive(root)
                return
            }

            is BottomNavigationView -> {
                applyToBottomNavRecursive(root)
                return
            }

            is TextView -> {
                applyToTextView(root)
                return
            }

            is ViewGroup -> {
                for (i in 0 until root.childCount) {
                    applyToHierarchy(root.getChildAt(i))
                }
            }
        }
    }

    fun applyToTextView(tv: TextView) {
        if (tv is VerbatimLyricTextView) {
            tv.refreshTypography()
            return
        }
        // Never overwrite monospace code/log views (e.g. crash stack traces).
        if (tv.typeface === Typeface.MONOSPACE) return

        val origin = captureTextOrigin(tv)
        val explicitRole = tv.getTag(R.id.cairn_typography_role) as? Role
        val effectiveExplicit = explicitRole ?: when {
            tv is Chip && tv.isCheckable -> if (tv.isChecked) Role.SANS_MEDIUM else Role.SANS_REGULAR
            else -> null
        }

        val resolvedRole = resolveRole(
            explicitRole = effectiveExplicit,
            origWeight = origin.weight,
            textSizeSp = textSizeSp(tv)
        )

        val ctx = tv.context
        val isItalic = (origin.style and Typeface.ITALIC) != 0
        val target = if (mode == FontMode.SYSTEM) {
            when {
                effectiveExplicit == Role.SANS_MEDIUM && origin.weight < 450 -> systemMedium
                effectiveExplicit == Role.SANS_BOLD && origin.weight < 650 -> Typeface.DEFAULT_BOLD
                else -> origin.typeface ?: Typeface.DEFAULT
            }
        } else {
            when (resolvedRole) {
                Role.SERIF_DISPLAY -> serifDisplay(ctx)
                Role.SANS_BOLD -> sansBold(ctx)
                Role.SANS_MEDIUM -> sansMedium(ctx)
                Role.SANS_REGULAR -> sansRegular(ctx)
            }
        }
        applyTypefaceSafely(tv, target, isItalic)
    }

    internal fun resolveRole(
        explicitRole: Role?,
        origWeight: Int,
        textSizeSp: Float
    ): Role = explicitRole ?: when {
        textSizeSp >= 19.5f -> Role.SERIF_DISPLAY
        origWeight >= 650 -> Role.SANS_BOLD
        origWeight >= 450 -> Role.SANS_MEDIUM
        else -> Role.SANS_REGULAR
    }

    private fun applyToTextInputLayout(inputLayout: TextInputLayout) {
        val origin = (inputLayout.getTag(R.id.cairn_typography_orig_state) as? InputLayoutOrigin) ?: run {
            InputLayoutOrigin(inputLayout.typeface).also {
                inputLayout.setTag(R.id.cairn_typography_orig_state, it)
            }
        }
        val target = if (mode == FontMode.SYSTEM) origin.typeface else sansRegular(inputLayout.context)
        if (inputLayout.typeface !== target) {
            inputLayout.typeface = target
        }
    }

    private fun applyToTabLayoutRecursive(view: View) {
        if (view is TextView) {
            if (view.getTag(R.id.cairn_typography_role) == null) {
                view.setTag(R.id.cairn_typography_role, Role.SANS_MEDIUM)
            }
            applyToTextView(view)
            return
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                applyToTabLayoutRecursive(view.getChildAt(i))
            }
        }
    }

    private fun applyToBottomNavRecursive(view: View) {
        if (view is TextView) {
            if (view.getTag(R.id.cairn_typography_role) == null) {
                val role = when (view.id) {
                    com.google.android.material.R.id.navigation_bar_item_large_label_view -> Role.SANS_MEDIUM
                    com.google.android.material.R.id.navigation_bar_item_small_label_view -> Role.SANS_REGULAR
                    else -> null
                }
                if (role != null) {
                    view.setTag(R.id.cairn_typography_role, role)
                }
            }
            applyToTextView(view)
            return
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                applyToBottomNavRecursive(view.getChildAt(i))
            }
        }
    }

    private fun captureTextOrigin(tv: TextView): TextOrigin {
        val existing = tv.getTag(R.id.cairn_typography_orig_state) as? TextOrigin
        if (existing != null) return existing
        val origTf = tv.typeface
        val origStyle = origTf?.style ?: Typeface.NORMAL
        val weight = detectWeight(tv, origTf, origStyle)
        return TextOrigin(origTf, origStyle, weight).also {
            tv.setTag(R.id.cairn_typography_orig_state, it)
        }
    }

    private fun detectWeight(tv: TextView, tf: Typeface?, style: Int): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && tf != null) {
            val w = tf.weight
            if (w in 100..900) return w
        }
        if ((style and Typeface.BOLD) != 0) return 700
        if (tf != null && tf == systemMedium) return 500
        if (tv is MaterialButton || tv.parent is TabLayout.TabView) return 500
        return 400
    }

    private fun applyTypefaceSafely(tv: TextView, target: Typeface, italic: Boolean) {
        if (italic) {
            if (tv.typeface !== target || ((tv.typeface?.style ?: 0) and Typeface.ITALIC) == 0) {
                tv.setTypeface(target, Typeface.ITALIC)
            }
        } else if (tv.typeface !== target) {
            // 1-arg setter avoids Typeface.create(tf, 0) wrapper allocations and preserves exact OEM/TTF weight.
            tv.typeface = target
        }
    }

    private fun applyToAllActiveWindows() {
        val activitySnapshot = activities.keys.toList()
        for (act in activitySnapshot) {
            if (act.isFinishing || act.isDestroyed) continue
            val decor = act.window?.decorView ?: continue
            applyToHierarchy(decor)
        }
        val windowSnapshot = attachedWindows.keys.toList()
        for (win in windowSnapshot) {
            val decor = win.peekDecorView() ?: continue
            if (decor.isAttachedToWindow) {
                applyToHierarchy(decor)
            }
        }
    }

    private fun textSizeSp(tv: TextView): Float {
        val dm = tv.resources.displayMetrics
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            TypedValue.deriveDimension(TypedValue.COMPLEX_UNIT_SP, tv.textSize, dm)
        } else {
            val scale = (dm.density * tv.resources.configuration.fontScale).coerceAtLeast(0.5f)
            tv.textSize / scale
        }
    }

    private fun loadFont(context: Context, fontRes: Int, fallback: Typeface): Typeface =
        runCatching { ResourcesCompat.getFont(context.applicationContext, fontRes) }.getOrNull() ?: fallback
}
