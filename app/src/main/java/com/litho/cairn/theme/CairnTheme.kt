package com.litho.cairn.theme

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import android.widget.FrameLayout
import androidx.annotation.ColorInt
import androidx.annotation.ColorRes
import androidx.core.content.ContextCompat
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import com.google.android.material.elevation.ElevationOverlayProvider
import com.litho.cairn.R
import com.litho.cairn.artwork.CoverColorExtractor
import com.litho.cairn.diagnostics.CairnLogger
import com.litho.cairn.ui.common.CairnMotion
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.math.hypot
import kotlin.math.max

/**
 * App-wide runtime theme engine (brand / system / custom / cover color) with in-place recoloring.
 *
 * Activities are never recreated for a color change: every window's view tree is recolored in place
 * ([ViewRetinter]) and a circular-reveal (or crossfade) overlay of the old frame hides the switch.
 * Each view carries a tag with the palette it currently reflects, so views created later (RecyclerView
 * rows, dialogs, internal Material views) are lazily brought up to date right before they are drawn.
 */
object CairnTheme {

    enum class Source(val code: Int) {
        BRAND(0), SYSTEM(1), CUSTOM(2);

        companion object {
            fun fromCode(code: Int): Source = entries.firstOrNull { it.code == code } ?: BRAND
        }
    }

    enum class Transition { NONE, REVEAL, FADE }

    fun interface Listener {
        fun onThemeChanged()
    }

    const val PREFS_NAME = "cairn_prefs"
    private const val KEY_SOURCE = "theme_source"
    private const val KEY_CUSTOM_SEED = "theme_custom_seed"
    private const val KEY_COVER_ENABLED = "theme_cover_enabled"
    private const val DEFAULT_CUSTOM_SEED = 0xFF2A9D8F.toInt()
    private const val COVER_FALLBACK = 0xFF2A9D8F.toInt()

    private lateinit var prefs: SharedPreferences
    private var initialized = false

    var source: Source = Source.BRAND
        private set
    var customSeed: Int = DEFAULT_CUSTOM_SEED
        private set
    var coverEnabled: Boolean = false
        private set
    private var coverSeed: Int? = null
    private var lastRequestedCoverTrackId: String? = null
    private var lastRequestedCoverHadBitmap: Boolean = false
    private var playerForegroundRef: WeakReference<Activity>? = null
    private var coverRequest = 0
    private var captureRequest = 0
    private val pendingMutations = ArrayList<() -> Unit>()
    private var coverTransitionsDeferred = false
    private var hasPendingCoverSeed = false
    private var pendingCoverSeed: Int? = null
    private var pendingNightReveal: PendingNightReveal? = null

    private class PendingNightReveal(
        val snapshot: Bitmap,
        val originX: Float,
        val originY: Float,
        val oldIsNight: Boolean,
        val sourceActivityClass: Class<*>,
        val sourceActivityHash: Int,
        val createdAtMs: Long
    )

    private val hosts = WeakHashMap<Activity, ViewTreeObserver.OnPreDrawListener>()
    private var resumed: WeakReference<Activity>? = null
    private val listeners = CopyOnWriteArrayList<Listener>()
    private val bases = arrayOfNulls<CairnPalette>(2)
    private val generated = HashMap<Long, CairnPalette>()
    private val retinters = object : LinkedHashMap<Pair<Int, Int>, ViewRetinter>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<Int, Int>, ViewRetinter>?): Boolean = size > 6
    }
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    /** Becomes true once any non-brand palette has been applied; until then no per-frame work happens. */
    @Volatile
    private var active = false

    val isSystemSourceAvailable: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    fun init(app: Application) {
        if (initialized) return
        initialized = true
        prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        source = Source.fromCode(prefs.getInt(KEY_SOURCE, Source.BRAND.code))
        if (source == Source.SYSTEM && !isSystemSourceAvailable) source = Source.BRAND
        customSeed = prefs.getInt(KEY_CUSTOM_SEED, DEFAULT_CUSTOM_SEED)
        coverEnabled = prefs.getBoolean(KEY_COVER_ENABLED, false)
        active = source != Source.BRAND || coverEnabled

        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                attach(activity)
                maybePlayPendingNightReveal(activity)
            }
            override fun onActivityResumed(activity: Activity) {
                resumed = WeakReference(activity)
                maybePlayPendingNightReveal(activity)
            }
            override fun onActivityDestroyed(activity: Activity) {
                hosts.remove(activity)
            }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        })
    }

    // region palettes

    private fun isNight(context: Context): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    /** The compiled `@color/cairn_*` palette for the day / night configuration of [context]. */
    fun base(context: Context): CairnPalette {
        val index = if (isNight(context)) 1 else 0
        return bases[index] ?: CairnPalette.fromResources(context).also { bases[index] = it }
    }

    /** The palette every window should currently be showing. */
    fun palette(context: Context): CairnPalette {
        val base = base(context)
        val seed = effectiveSeed(context) ?: return base
        val night = isNight(context)
        val key = (seed.toLong() and 0xFFFFFFFFL) shl 1 or (if (night) 1L else 0L)
        return generated.getOrPut(key) { PaletteGenerator.generate(base, seed, night) }
    }

    @ColorInt
    fun effectiveSeed(context: Context): Int? {
        val cover = coverSeed
        if (coverEnabled && cover != null) return cover
        return when (source) {
            Source.BRAND -> null
            Source.CUSTOM -> customSeed
            Source.SYSTEM -> systemSeed(context)
        }
    }

    private fun systemSeed(context: Context): Int? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.getColor(context, android.R.color.system_accent1_600)
        } else {
            null
        }

    /** Current value of a `cairn_*` color resource; use instead of `ContextCompat.getColor` in code. */
    @ColorInt
    fun color(context: Context, @ColorRes res: Int): Int {
        val role = Role.fromRes(res) ?: return ContextCompat.getColor(context, res)
        return palette(context)[role]
    }

    fun colorStateList(context: Context, @ColorRes res: Int): ColorStateList {
        val role = Role.fromRes(res) ?: return ContextCompat.getColorStateList(context, res)!!
        return ColorStateList.valueOf(palette(context)[role])
    }

    /** The accent shown in the settings color dot. */
    @ColorInt
    fun accent(context: Context): Int = palette(context)[Role.SECONDARY]

    /** Marks a root container to receive a subtle top ambient wash when a non-brand theme is active. */
    fun markAmbientHost(view: View) {
        view.setTag(R.id.cairn_theme_ambient_host, true)
    }

    /** Surface color with MD2 dark-mode elevation overlay applied when needed for [elevationPx]. */
    @ColorInt
    fun elevatedSurfaceColor(context: Context, elevationPx: Float): Int {
        val current = palette(context)
        val surface = current[Role.SURFACE]
        if (elevationPx <= 0f) return surface
        val provider = ElevationOverlayProvider(context)
        if (!provider.isThemeElevationOverlayEnabled) return surface
        return provider.compositeOverlay(surface, elevationPx)
    }

    // endregion

    // region state changes

    fun addListener(listener: Listener) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun setSource(activity: Activity?, originX: Float, originY: Float, newSource: Source) {
        val target = if (newSource == Source.SYSTEM && !isSystemSourceAvailable) Source.BRAND else newSource
        CairnLogger.i("CairnTheme", "Theme source changed to $target")
        update(activity, originX, originY, Transition.REVEAL) {
            source = target
            prefs.edit().putInt(KEY_SOURCE, target.code).apply()
        }
    }

    fun setCustomSeed(activity: Activity?, originX: Float, originY: Float, @ColorInt seed: Int) {
        update(activity, originX, originY, Transition.REVEAL) {
            customSeed = seed or 0xFF000000.toInt()
            source = Source.CUSTOM
            coverEnabled = false
            prefs.edit()
                .putInt(KEY_CUSTOM_SEED, customSeed)
                .putInt(KEY_SOURCE, Source.CUSTOM.code)
                .putBoolean(KEY_COVER_ENABLED, false)
                .apply()
        }
    }

    fun setCoverEnabled(activity: Activity?, originX: Float, originY: Float, enabled: Boolean) {
        CairnLogger.i("CairnTheme", "Cover-driven theme enabled=$enabled")
        update(activity, originX, originY, Transition.REVEAL) {
            coverEnabled = enabled
            prefs.edit().putBoolean(KEY_COVER_ENABLED, enabled).apply()
        }
    }

    /** Atomically updates both theme color source and cover-driven override in a single reveal. */
    fun setThemeColorMode(
        activity: Activity?,
        originX: Float,
        originY: Float,
        newSource: Source,
        newCoverEnabled: Boolean
    ) {
        val target = if (newSource == Source.SYSTEM && !isSystemSourceAvailable) Source.BRAND else newSource
        CairnLogger.i("CairnTheme", "Theme color mode changed to source=$target cover=$newCoverEnabled")
        update(activity, originX, originY, Transition.REVEAL) {
            source = target
            coverEnabled = newCoverEnabled
            prefs.edit()
                .putInt(KEY_SOURCE, target.code)
                .putBoolean(KEY_COVER_ENABLED, newCoverEnabled)
                .apply()
        }
    }

    /**
     * Switches AppCompat night mode with the same circular reveal overlay used by accent changes.
     * Captures the current window before Activity recreation and replays it on the recreated host.
     */
    fun applyNightModeWithReveal(
        activity: Activity,
        originX: Float,
        originY: Float,
        nightMode: Int,
        applyMode: () -> Unit
    ) {
        val currentDefault = androidx.appcompat.app.AppCompatDelegate.getDefaultNightMode()
        val oldIsNight = isNight(activity)
        val window = activity.window
        val decor = window?.decorView
        val shouldCapture = currentDefault != nightMode &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !activity.isFinishing &&
            !activity.isDestroyed &&
            decor != null &&
            decor.isAttachedToWindow &&
            decor.width > 0 &&
            decor.height > 0 &&
            animationsEnabled(activity)

        CairnLogger.i(
            "CairnTheme",
            "applyNightModeWithReveal from=$currentDefault to=$nightMode oldIsNight=$oldIsNight capture=$shouldCapture"
        )

        if (!shouldCapture) {
            applyMode()
            return
        }

        val targetDecor = decor!!
        val targetWindow = window!!
        val sourceHash = System.identityHashCode(activity)
        val sourceClass = activity.javaClass
        val bitmap = try {
            Bitmap.createBitmap(targetDecor.width, targetDecor.height, Bitmap.Config.ARGB_8888)
        } catch (_: OutOfMemoryError) {
            applyMode()
            return
        }

        val accepted = runCatching {
            PixelCopy.request(
                targetWindow,
                bitmap,
                { result ->
                    if (result == PixelCopy.SUCCESS && !activity.isFinishing && !activity.isDestroyed) {
                        clearPendingNightReveal()
                        pendingNightReveal = PendingNightReveal(
                            snapshot = bitmap,
                            originX = originX,
                            originY = originY,
                            oldIsNight = oldIsNight,
                            sourceActivityClass = sourceClass,
                            sourceActivityHash = sourceHash,
                            createdAtMs = android.os.SystemClock.uptimeMillis()
                        )
                        // Safety cleanup in case no visual change/recreation occurs (e.g. system matches target).
                        main.postDelayed({
                            val pending = pendingNightReveal
                            if (pending != null && pending.sourceActivityHash == sourceHash) {
                                CairnLogger.d("CairnTheme", "Night reveal snapshot expired without recreation")
                                clearPendingNightReveal()
                            }
                        }, 2500L)
                    } else {
                        CairnLogger.w("CairnTheme", "Night reveal PixelCopy failed result=$result")
                        if (!bitmap.isRecycled) bitmap.recycle()
                    }
                    applyMode()
                },
                main
            )
        }.isSuccess
        if (!accepted) {
            if (!bitmap.isRecycled) bitmap.recycle()
            applyMode()
        }
    }

    private fun clearPendingNightReveal() {
        val old = pendingNightReveal
        pendingNightReveal = null
        if (old != null && !old.snapshot.isRecycled) {
            old.snapshot.recycle()
        }
    }

    private fun maybePlayPendingNightReveal(activity: Activity) {
        val pending = pendingNightReveal ?: return
        // Only the recreated instance of the originating Activity may consume the reveal;
        // otherwise back-stack Activities (e.g. MainActivity / SettingsActivity) steal it off-screen.
        if (activity.javaClass != pending.sourceActivityClass) return
        if (System.identityHashCode(activity) == pending.sourceActivityHash) return
        val ageMs = android.os.SystemClock.uptimeMillis() - pending.createdAtMs
        if (ageMs > 3000L || pending.snapshot.isRecycled) {
            clearPendingNightReveal()
            return
        }
        val newIsNight = isNight(activity)
        if (newIsNight == pending.oldIsNight) {
            CairnLogger.d("CairnTheme", "Skipping night reveal because polarity unchanged ($newIsNight)")
            clearPendingNightReveal()
            return
        }
        val decor = activity.window?.decorView as? ViewGroup ?: return
        pendingNightReveal = null
        decor.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (decor.width <= 0 || decor.height <= 0) return true
                if (decor.viewTreeObserver.isAlive) {
                    decor.viewTreeObserver.removeOnPreDrawListener(this)
                }
                if (activity.isFinishing || activity.isDestroyed || pending.snapshot.isRecycled) {
                    if (!pending.snapshot.isRecycled) pending.snapshot.recycle()
                    return true
                }
                CairnLogger.i(
                    "CairnTheme",
                    "Playing night reveal on ${activity.javaClass.simpleName} oldIsNight=${pending.oldIsNight} newIsNight=$newIsNight ageMs=$ageMs"
                )
                removeOverlays(decor)
                ThemeOverlay(decor.context, pending.snapshot)
                    .show(decor, Transition.REVEAL, pending.originX, pending.originY)
                // Redraw immediately so the first visible frame already carries the snapshot overlay.
                return false
            }
        })
    }

    /** Tracks whether PlayerActivity is foregrounded so background MiniPlayer binders don't trigger duplicate transitions. */
    fun setPlayerForeground(activity: Activity, active: Boolean) {
        if (active) {
            playerForegroundRef = WeakReference(activity)
        } else if (playerForegroundRef?.get() === activity) {
            playerForegroundRef = null
        }
    }

    /** Feed the artwork of the current track; no-op unless cover coloring is enabled (but remembered). */
    fun onCoverBitmap(bitmap: Bitmap?, trackId: String? = null, fromPlayer: Boolean = false) {
        if (!fromPlayer) {
            val player = playerForegroundRef?.get()
            if (player != null && !player.isFinishing && !player.isDestroyed) {
                return
            }
        }
        val safeBitmap = bitmap?.takeIf { !it.isRecycled }
        val hasBitmap = safeBitmap != null
        if (trackId != null && trackId == lastRequestedCoverTrackId && hasBitmap == lastRequestedCoverHadBitmap) {
            return
        }
        lastRequestedCoverTrackId = trackId
        lastRequestedCoverHadBitmap = hasBitmap
        val request = ++coverRequest
        if (safeBitmap == null) {
            main.post { if (request == coverRequest) applyCoverSeed(null) }
            return
        }
        worker.execute {
            val seed = runCatching {
                CoverColorExtractor.extractAccentColor(safeBitmap, COVER_FALLBACK)
            }.onFailure {
                CairnLogger.w("CairnTheme", "Cover color extraction failed", it)
            }.getOrDefault(COVER_FALLBACK)
            main.post { if (request == coverRequest) applyCoverSeed(seed) }
        }
    }

    /** Defers cover-driven theme transitions while an interactive cover swipe is active. */
    fun setCoverTransitionsDeferred(deferred: Boolean) {
        if (coverTransitionsDeferred == deferred) return
        coverTransitionsDeferred = deferred
        if (!deferred && hasPendingCoverSeed) {
            val seed = pendingCoverSeed
            pendingCoverSeed = null
            hasPendingCoverSeed = false
            applyCoverSeed(seed)
        }
    }

    private fun applyCoverSeed(seed: Int?) {
        if (coverTransitionsDeferred) {
            if (!coverEnabled) {
                coverSeed = seed
                pendingCoverSeed = null
                hasPendingCoverSeed = false
            } else {
                pendingCoverSeed = seed
                hasPendingCoverSeed = true
            }
            return
        }
        if (coverSeed == seed) return
        if (!coverEnabled) {
            coverSeed = seed
            return
        }
        update(resumed?.get(), 0f, 0f, Transition.FADE) { coverSeed = seed }
    }

    private fun update(activity: Activity?, originX: Float, originY: Float, transition: Transition, mutate: () -> Unit) {
        val host = activity ?: resumed?.get()
        val liveHost = host?.takeIf { !it.isFinishing && !it.isDestroyed }
        val window = liveHost?.window
        val decor = window?.decorView
        val shouldAnimate = transition != Transition.NONE &&
            !CairnMotion.isPlayerTransitionRunning &&
            liveHost != null &&
            window != null &&
            decor != null &&
            decor.isAttachedToWindow &&
            decor.width > 0 &&
            decor.height > 0 &&
            animationsEnabled(decor.context)

        pendingMutations.add(mutate)
        if (!shouldAnimate) {
            captureRequest++
            (decor as? ViewGroup)?.let { removeOverlays(it) }
            commitUpdate(decor, transition, originX, originY, snapshot = null)
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = ++captureRequest
            val targetHost = liveHost!!
            val targetWindow = window!!
            val targetDecor = decor!!
            (targetDecor as? ViewGroup)?.let { removeOverlays(it) }
            val bitmap = try {
                Bitmap.createBitmap(targetDecor.width, targetDecor.height, Bitmap.Config.ARGB_8888)
            } catch (_: OutOfMemoryError) {
                commitUpdate(targetDecor, transition, originX, originY, snapshot = null)
                return
            }
            val accepted = runCatching {
                PixelCopy.request(
                    targetWindow,
                    bitmap,
                    { result ->
                        if (req != captureRequest) {
                            if (!bitmap.isRecycled) bitmap.recycle()
                            return@request
                        }
                        val alive = !targetHost.isFinishing &&
                            !targetHost.isDestroyed &&
                            targetDecor.isAttachedToWindow
                        val snapshot = if (result == PixelCopy.SUCCESS && alive) {
                            bitmap
                        } else {
                            if (!bitmap.isRecycled) bitmap.recycle()
                            null
                        }
                        commitUpdate(
                            decor = targetDecor.takeIf { alive },
                            transition = transition,
                            originX = originX,
                            originY = originY,
                            snapshot = snapshot
                        )
                    },
                    main
                )
            }.isSuccess
            if (!accepted) {
                if (!bitmap.isRecycled) bitmap.recycle()
                if (req == captureRequest) {
                    commitUpdate(targetDecor, transition, originX, originY, snapshot = null)
                }
            }
            return
        }

        // Software decor.draw() ignores hardware clipToOutline (e.g. MaterialCardView cover corners),
        // so skip the snapshot below API 26 rather than flashing square cover corners.
        captureRequest++
        (decor as? ViewGroup)?.let { removeOverlays(it) }
        commitUpdate(decor, transition, originX, originY, snapshot = null)
    }

    private fun commitUpdate(
        decor: View?,
        transition: Transition,
        originX: Float,
        originY: Float,
        snapshot: Bitmap?
    ) {
        val before = decor?.let { palette(it.context) }
        val mutations = ArrayList(pendingMutations)
        pendingMutations.clear()
        for (mutation in mutations) mutation()
        active = true
        syncAll()

        if (snapshot != null && decor != null) {
            if (before === palette(decor.context)) {
                if (!snapshot.isRecycled) snapshot.recycle()
            } else {
                (decor as? ViewGroup)?.let {
                    removeOverlays(it)
                    ThemeOverlay(decor.context, snapshot).show(it, transition, originX, originY)
                } ?: run {
                    if (!snapshot.isRecycled) snapshot.recycle()
                }
            }
        }
        for (listener in listeners) listener.onThemeChanged()
    }

    // endregion

    // region tree synchronisation

    private fun attach(activity: Activity) {
        if (hosts.containsKey(activity)) return
        val decor = activity.window?.decorView ?: return
        val listener = ViewTreeObserver.OnPreDrawListener {
            if (active) sync(decor)
            true
        }
        hosts[activity] = listener
        decor.viewTreeObserver.addOnPreDrawListener(listener)
    }

    /** Keeps a dialog / bottom sheet window (which is not part of any activity's tree) in sync too. */
    fun attachWindow(window: Window?) {
        val decor = window?.decorView ?: return
        if (decor.getTag(R.id.cairn_theme_window) == true) return
        decor.setTag(R.id.cairn_theme_window, true)
        decor.viewTreeObserver.addOnPreDrawListener {
            if (active) sync(decor)
            true
        }
        if (active) sync(decor)
    }

    private fun syncAll() {
        for (activity in hosts.keys.toList()) {
            val decor = activity.window?.decorView ?: continue
            sync(decor)
        }
    }

    private fun sync(decor: View) {
        val context = decor.context
        sync(decor, palette(context), base(context))
    }

    private fun sync(view: View, desired: CairnPalette, base: CairnPalette) {
        if (view.getTag(R.id.cairn_theme_skip) == true) return
        val tagged = view.getTag(R.id.cairn_theme_palette) as? CairnPalette
        val from = tagged ?: base
        if (from !== desired) {
            retinter(from, desired, base).apply(view)
            view.setTag(R.id.cairn_theme_palette, desired)
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) sync(view.getChildAt(i), desired, base)
        }
    }

    private fun retinter(from: CairnPalette, to: CairnPalette, base: CairnPalette): ViewRetinter {
        val key = System.identityHashCode(from) to System.identityHashCode(to)
        return retinters.getOrPut(key) { ViewRetinter(from, to, base) }
    }

    private fun removeOverlays(decor: ViewGroup) {
        val overlays = ArrayList<ThemeOverlay>(2)
        for (i in 0 until decor.childCount) {
            val child = decor.getChildAt(i)
            if (child is ThemeOverlay) overlays.add(child)
        }
        for (overlay in overlays) {
            overlay.cancelAnimationOnly()
            decor.removeView(overlay)
        }
    }

    // endregion

    // region animation helpers

    private fun animationsEnabled(context: Context): Boolean =
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f

    // endregion

    /** Overlay showing the previous frame; a growing circular hole (or a fade) reveals the new colors. */
    private class ThemeOverlay(context: Context, private val snapshot: Bitmap) : View(context) {
        private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val clearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
        }
        private var centerX = 0f
        private var centerY = 0f
        private var radius = 0f
        private var fade = 1f
        private var animator: ValueAnimator? = null
        private var dismissed = false
        private var detaching = false

        init {
            setTag(R.id.cairn_theme_skip, true)
            setLayerType(LAYER_TYPE_HARDWARE, null)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        fun show(decor: ViewGroup, transition: Transition, screenX: Float, screenY: Float) {
            elevation = 1000f * resources.displayMetrics.density
            decor.addView(this, FrameLayout.LayoutParams(snapshot.width, snapshot.height))
            bringToFront()
            val animator: ValueAnimator
            if (transition == Transition.REVEAL) {
                val location = IntArray(2)
                decor.getLocationOnScreen(location)
                centerX = (screenX - location[0]).coerceIn(0f, snapshot.width.toFloat())
                centerY = (screenY - location[1]).coerceIn(0f, snapshot.height.toFloat())
                val maxRadius = max(
                    max(hypot(centerX, centerY), hypot(snapshot.width - centerX, centerY)),
                    max(hypot(centerX, snapshot.height - centerY), hypot(snapshot.width - centerX, snapshot.height - centerY))
                )
                animator = ValueAnimator.ofFloat(0f, maxRadius).apply {
                    duration = REVEAL_MS
                    interpolator = FastOutSlowInInterpolator()
                    addUpdateListener {
                        radius = it.animatedValue as Float
                        invalidate()
                    }
                }
            } else {
                animator = ValueAnimator.ofFloat(1f, 0f).apply {
                    duration = FADE_MS
                    interpolator = FastOutSlowInInterpolator()
                    addUpdateListener {
                        fade = it.animatedValue as Float
                        invalidate()
                    }
                }
            }
            animator.addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: Animator) = dismiss()
            })
            this.animator = animator
            animator.start()
        }

        fun cancelAnimationOnly() {
            dismissed = true
            val anim = animator
            animator = null
            // Strip listeners before cancelling so onAnimationEnd never re-enters dismiss()/removeView().
            anim?.removeAllListeners()
            anim?.cancel()
        }

        private fun dismiss() {
            if (dismissed || detaching) return
            dismissed = true
            animator = null
            (parent as? ViewGroup)?.removeView(this)
        }

        override fun onDraw(canvas: Canvas) {
            if (snapshot.isRecycled) return
            bitmapPaint.alpha = (fade * 255).toInt().coerceIn(0, 255)
            canvas.drawBitmap(snapshot, 0f, 0f, bitmapPaint)
            if (radius > 0f) canvas.drawCircle(centerX, centerY, radius, clearPaint)
        }

        override fun onDetachedFromWindow() {
            detaching = true
            super.onDetachedFromWindow()
            cancelAnimationOnly()
            if (!snapshot.isRecycled) snapshot.recycle()
        }

        companion object {
            private const val REVEAL_MS = 520L
            private const val FADE_MS = 360L
        }
    }
}

/** Center of this view in screen coordinates; origin for [CairnTheme] reveal animations. */
fun View.centerOnScreen(): Pair<Float, Float> {
    val location = IntArray(2)
    getLocationOnScreen(location)
    return (location[0] + width / 2f) to (location[1] + height / 2f)
}
