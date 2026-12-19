package com.litho.cairn.ui.common

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityOptions
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Outline
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.DrawableWrapper
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.Interpolator
import android.view.animation.PathInterpolator
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.widget.ActionMenuView
import androidx.appcompat.widget.Toolbar
import androidx.core.content.ContextCompat
import androidx.core.view.ViewGroupCompat
import androidx.core.view.children
import androidx.interpolator.view.animation.FastOutLinearInInterpolator
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import androidx.interpolator.view.animation.LinearOutSlowInInterpolator
import androidx.recyclerview.widget.LinearSmoothScroller
import androidx.recyclerview.widget.RecyclerView
import androidx.transition.TransitionManager
import com.litho.cairn.theme.CairnBottomSheetDialog
import com.google.android.material.card.MaterialCardView
import com.google.android.material.elevation.ElevationOverlayProvider
import com.google.android.material.transition.MaterialFade
import com.google.android.material.transition.MaterialFadeThrough
import com.litho.cairn.R
import java.lang.ref.WeakReference
import kotlin.math.roundToInt

/**
 * Standard Material Design 2 (MD2) Motion System utilities (https://m2.material.io/design/motion).
 * Uses MaterialContainerTransform, MaterialSharedAxis, MaterialFadeThrough, and MaterialFade
 * with official MD2 durations and cubic-bezier easing curves.
 */
object CairnMotion {

    const val DURATION_FADE_ENTER: Long = 150L
    const val DURATION_FADE_EXIT: Long = 75L
    const val DURATION_FADE: Long = DURATION_FADE_ENTER
    const val DURATION_VISIBILITY_IN: Long = 220L
    const val DURATION_VISIBILITY_OUT: Long = 180L

    const val DURATION_PLAYER_ENTER: Long = 380L
    const val DURATION_PLAYER_EXIT: Long = 350L
    const val DURATION_FADE_THROUGH: Long = 300L
    private const val DURATION_TITLE_FADE_OUT: Long = 105L
    private const val DURATION_TITLE_FADE_IN: Long = 195L

    const val EXTRA_ORIGIN_RECT: String = "extra_origin_rect"
    const val EXTRA_ORIGIN_CARD_RECT: String = "extra_origin_card_rect"

    private class HeroOrigin(val view: WeakReference<View>, var hidden: Boolean = false)

    private class ToolbarTitleState(var fadingOut: Boolean = false, var update: (() -> Unit)? = null)

    private class MiniPlayerLiftOutlineProvider : ViewOutlineProvider() {
        var topLiftPx: Float = 0f
        var bottomExtPx: Float = 0f

        override fun getOutline(view: View, outline: Outline) {
            val w = view.width
            val h = view.height
            if (w <= 0 || h <= 0) return
            val top = (-topLiftPx).roundToInt().coerceAtMost(0)
            val bottom = (h + bottomExtPx).roundToInt().coerceAtLeast(h)
            outline.setRect(0, top, w, bottom)
            outline.alpha = 1f
        }
    }

    private var heroOrigin: HeroOrigin? = null
    private var heroReturnTarget: HeroOrigin? = null
    private var playerHostRef: WeakReference<Activity>? = null
    private var originDialogRef: WeakReference<Dialog>? = null
    private val miniLiftOutlineProvider = MiniPlayerLiftOutlineProvider()
    private var savedMiniOutline: Pair<WeakReference<View>, ViewOutlineProvider?>? = null

    @Volatile
    var isPlayerTransitionRunning: Boolean = false

    val standardInterpolator: Interpolator = FastOutSlowInInterpolator()
    val decelerateInterpolator: Interpolator = LinearOutSlowInInterpolator()
    val accelerateInterpolator: Interpolator = FastOutLinearInInterpolator()
    val pageInterpolator: Interpolator = PathInterpolator(0.32f, 0.72f, 0.0f, 1.0f)
    val playerExitInterpolator: Interpolator = PathInterpolator(0.28f, 0.80f, 0.0f, 1.0f)

    fun areAnimatorsEnabled(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ValueAnimator.areAnimatorsEnabled()
        } else {
            runCatching {
                Settings.Global.getFloat(
                    context.contentResolver,
                    Settings.Global.ANIMATOR_DURATION_SCALE,
                    1f
                ) > 0f
            }.getOrDefault(true)
        }
    }

    fun captureScreenRect(view: View?): Rect? {
        if (view == null || !view.isAttachedToWindow || !view.isShown || view.width <= 0 || view.height <= 0) {
            return null
        }
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        return Rect(loc[0], loc[1], loc[0] + view.width, loc[1] + view.height)
    }

    /**
     * Picks the cover the player should morph from: the artwork the user tapped, otherwise the
     * mini-player cover. Opening and closing always resolve through the same cover.
     */
    fun resolvePlayerOrigin(context: Context, sharedCoverView: View?): Pair<Rect, View>? {
        val candidates = listOfNotNull(
            sharedCoverView,
            findActivity(context)?.findViewById<View>(R.id.miniCover)
        )
        candidates.forEach { candidate ->
            captureScreenRect(candidate)?.let { rect -> return rect to candidate }
        }
        return null
    }

    /**
     * Launches PlayerActivity with zero window transition so PlayerActivity can run its
     * slide-up/down sheet motion paired with continuous cover hero flight.
     */
    fun startPlayerWithOrigin(
        context: Context,
        intent: Intent,
        origin: Pair<Rect, View>?
    ) {
        revealHeroOrigin()
        revealHeroReturnTarget()
        dismissOriginDialogSilently()
        val host = findActivity(context)
        playerHostRef = host?.let { WeakReference(it) }
        if (origin != null) {
            intent.putExtra(EXTRA_ORIGIN_RECT, origin.first)
            heroOrigin = HeroOrigin(WeakReference(origin.second))
            if (origin.second.id == R.id.miniCover) {
                host?.let(::findMiniPlayerView)
                    ?.let(::captureScreenRect)
                    ?.let { cardRect -> intent.putExtra(EXTRA_ORIGIN_CARD_RECT, cardRect) }
            }
        }
        if (host != null) {
            val options = ActivityOptions.makeCustomAnimation(host, 0, 0)
            host.startActivity(intent, options.toBundle())
        } else {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
    }

    fun registerOriginDialog(dialog: Dialog) {
        originDialogRef = WeakReference(dialog)
    }

    fun dismissOriginDialogSilently() {
        val dialog = originDialogRef?.get()
        originDialogRef = null
        if (dialog != null && dialog.isShowing) {
            if (dialog is CairnBottomSheetDialog) {
                dialog.dismissSilently()
            } else {
                dialog.window?.setWindowAnimations(0)
                runCatching { dialog.dismiss() }
            }
        }
    }

    fun isHeroHidden(view: View): Boolean {
        val originHidden = heroOrigin?.let { it.hidden && it.view.get() === view } == true
        val returnHidden = heroReturnTarget?.let { it.hidden && it.view.get() === view } == true
        return originHidden || returnHidden
    }

    fun peekHeroOriginDrawable(context: Context): Drawable? {
        val drawable = (heroOrigin?.view?.get() as? ImageView)?.drawable ?: return null
        val bitmapDrawable = drawable as? BitmapDrawable ?: return null
        val bitmap = bitmapDrawable.bitmap ?: return null
        if (bitmap.isRecycled) return null
        return bitmapDrawable.constantState?.newDrawable(context.resources)?.mutate() ?: bitmapDrawable
    }

    fun hideHeroOrigin() {
        val origin = heroOrigin ?: return
        val view = origin.view.get() ?: return
        if (origin.hidden || !view.isAttachedToWindow) return
        view.animate().cancel()
        view.alpha = 0f
        origin.hidden = true
    }

    fun revealHeroOrigin() {
        val origin = heroOrigin ?: return
        heroOrigin = null
        val view = origin.view.get()
        if (view != null) {
            if (origin.hidden) {
                view.animate().cancel()
                view.alpha = 1f
            }
            clearRippleState(findClickableAncestor(view))
        }
    }

    /**
     * Always lands the closing player cover onto the host Activity's MiniPlayer cover,
     * regardless of whether the player was opened from a list item, sheet, or MiniPlayer.
     */
    fun captureHeroReturnRect(): Rect? {
        resetHostChrome()
        val host = playerHostRef?.get() ?: return null
        val target = host.findViewById<View>(R.id.miniCover) ?: return null
        if (!isUsableCover(target)) return null
        heroReturnTarget = HeroOrigin(WeakReference(target))
        return captureScreenRect(target)
    }

    private fun findMiniPlayerView(host: Activity): View? =
        host.findViewById<View?>(R.id.miniPlayer)
            ?: host.findViewById<View?>(R.id.miniPlayerCard)

    fun captureHeroReturnCardRect(): Rect? {
        resetHostChrome()
        val host = playerHostRef?.get() ?: return null
        val miniCard = findMiniPlayerView(host) ?: return null
        if (!miniCard.isAttachedToWindow || !miniCard.isShown || miniCard.width <= 0 || miniCard.height <= 0) {
            return null
        }
        return captureScreenRect(miniCard)
    }

    private fun resolveMiniPlayerSurfaceColor(miniCard: View): Int {
        val baseColor = (miniCard as? MaterialCardView)?.cardBackgroundColor?.defaultColor
            ?: ContextCompat.getColor(miniCard.context, R.color.cairn_surface)
        val elevation = (miniCard as? MaterialCardView)?.cardElevation ?: miniCard.elevation
        return ElevationOverlayProvider(miniCard.context)
            .compositeOverlayIfNeeded(baseColor, elevation)
    }

    fun hostMiniPlayerSurfaceColor(): Int? {
        val host = playerHostRef?.get() ?: return null
        val miniCard = findMiniPlayerView(host) ?: return null
        return resolveMiniPlayerSurfaceColor(miniCard)
    }

    private fun applyMiniPlayerLift(
        miniCard: View,
        liftPx: Float,
        bottomExtPx: Float = 0f,
        collapseRevealProgress: Float? = null
    ) {
        val lift = liftPx.coerceAtLeast(0f)
        val bottomExt = bottomExtPx.coerceAtLeast(0f)
        val topShadow = miniCard.findViewById<View?>(R.id.miniPlayerTopShadow)
        val surfaceExt = miniCard.findViewById<View?>(R.id.miniPlayerSurfaceExtension)
        val headerRow = miniCard.findViewById<View?>(R.id.miniPlayerHeaderRow)
        val progressBar = miniCard.findViewById<View?>(R.id.miniProgressBar)
        val miniH = miniCard.height.toFloat()

        if ((lift > 0.5f || bottomExt > 0.5f) && miniH > 0f) {
            if (savedMiniOutline?.first?.get() !== miniCard) {
                savedMiniOutline = WeakReference(miniCard) to miniCard.outlineProvider
            }
            miniLiftOutlineProvider.topLiftPx = lift
            miniLiftOutlineProvider.bottomExtPx = bottomExt
            if (miniCard.outlineProvider !== miniLiftOutlineProvider) {
                miniCard.outlineProvider = miniLiftOutlineProvider
            }
            miniCard.invalidateOutline()
            topShadow?.alpha = if (lift > 0.5f) 0f else 1f

            if (surfaceExt != null && surfaceExt.height > 0) {
                val extH = surfaceExt.height.toFloat()
                surfaceExt.setBackgroundColor(resolveMiniPlayerSurfaceColor(miniCard))
                surfaceExt.pivotX = 0f
                surfaceExt.pivotY = extH
                surfaceExt.translationY = bottomExt
                surfaceExt.scaleY = ((miniH + lift + bottomExt) / extH).coerceAtLeast(1f)
                surfaceExt.alpha = 1f
            }
            headerRow?.translationY = 0f
            // Keep the progress bar docked flush on top of the sliding bottom navigation bar.
            progressBar?.translationY = bottomExt
            applyMiniArrivalStagger(miniCard, collapseRevealProgress)
        } else {
            restoreMiniPlayerOutline(miniCard)
            topShadow?.alpha = 1f
            if (surfaceExt != null) {
                surfaceExt.alpha = 0f
                surfaceExt.scaleY = 1f
                surfaceExt.translationY = 0f
            }
            headerRow?.translationY = 0f
            progressBar?.translationY = 0f
            applyMiniArrivalStagger(miniCard, null)
        }
    }

    private fun easeOutCubic(t: Float): Float {
        val inv = 1f - t.coerceIn(0f, 1f)
        return 1f - inv * inv * inv
    }

    private fun applyMiniArrivalStagger(miniCard: View, revealProgress: Float?) {
        val title = miniCard.findViewById<View?>(R.id.miniTitle)
        val subtitle = miniCard.findViewById<View?>(R.id.miniSubtitle)
        val playBtn = miniCard.findViewById<View?>(R.id.btnMiniPlayPause)
        val nextBtn = miniCard.findViewById<View?>(R.id.btnMiniNext)
        if (revealProgress == null) {
            title?.apply { translationY = 0f; alpha = 1f }
            subtitle?.apply { translationY = 0f; alpha = 1f }
            playBtn?.apply { translationY = 0f; alpha = 1f; scaleX = 1f; scaleY = 1f }
            nextBtn?.apply { translationY = 0f; alpha = 1f; scaleX = 1f; scaleY = 1f }
            return
        }
        val density = miniCard.resources.displayMetrics.density
        val revT = ((revealProgress - 0.46f) / 0.48f).coerceIn(0f, 1f)

        val titleEase = easeOutCubic(revT / 0.72f)
        title?.translationY = -10f * density * (1f - titleEase)
        title?.alpha = HeroCoverTransitionMath.smoothstep(0f, 0.36f, revT)

        val subEase = easeOutCubic((revT - 0.10f) / 0.72f)
        subtitle?.translationY = -8f * density * (1f - subEase)
        subtitle?.alpha = HeroCoverTransitionMath.smoothstep(0.10f, 0.48f, revT)

        val btnEase = easeOutCubic((revT - 0.18f) / 0.77f)
        val btnOffsetY = -6f * density * (1f - btnEase)
        val btnAlpha = HeroCoverTransitionMath.smoothstep(0.18f, 0.56f, revT)
        val btnScale = 0.92f + 0.08f * btnEase
        playBtn?.apply {
            translationY = btnOffsetY
            alpha = btnAlpha
            scaleX = btnScale
            scaleY = btnScale
        }
        nextBtn?.apply {
            translationY = btnOffsetY
            alpha = btnAlpha
            scaleX = btnScale
            scaleY = btnScale
        }
    }

    private fun restoreMiniPlayerOutline(miniCard: View) {
        val saved = savedMiniOutline
        if (saved != null && saved.first.get() === miniCard) {
            val original = saved.second
            if (miniCard.outlineProvider === miniLiftOutlineProvider) {
                miniCard.outlineProvider = original ?: ViewOutlineProvider.BACKGROUND
                miniCard.invalidateOutline()
            }
            savedMiniOutline = null
        } else if (miniCard.outlineProvider === miniLiftOutlineProvider) {
            miniCard.outlineProvider = ViewOutlineProvider.BACKGROUND
            miniCard.invalidateOutline()
        }
        miniLiftOutlineProvider.topLiftPx = 0f
        miniLiftOutlineProvider.bottomExtPx = 0f
    }

    /**
     * Synchronizes the underlying host Activity's bottom navigation bar (docking slide) and
     * MiniPlayer (top-rising, bottom-anchored catch/expand) with the player sheet transition.
     */
    fun updateHostChromeForPlayerProgress(
        navDockFraction: Float,
        miniLiftPx: Float = 0f,
        collapseRevealProgress: Float? = null
    ) {
        val host = playerHostRef?.get() ?: return
        val bottomNav = host.findViewById<View>(R.id.bottomNav)
        val navShiftY = if (bottomNav != null && bottomNav.height > 0) {
            val shiftY = bottomNav.height.toFloat() * navDockFraction.coerceIn(0f, 1f)
            bottomNav.animate().cancel()
            bottomNav.translationY = shiftY
            shiftY
        } else {
            0f
        }
        val miniCard = findMiniPlayerView(host)
        if (miniCard != null && miniCard.visibility == View.VISIBLE) {
            miniCard.animate().cancel()
            miniCard.translationY = 0f
            miniCard.alpha = 1f
            applyMiniPlayerLift(miniCard, miniLiftPx, bottomExtPx = navShiftY, collapseRevealProgress = collapseRevealProgress)
        }
    }

    fun resetHostChrome() {
        val host = playerHostRef?.get() ?: return
        host.findViewById<View>(R.id.bottomNav)?.let { nav ->
            nav.animate().cancel()
            nav.translationY = 0f
        }
        findMiniPlayerView(host)?.let { miniCard ->
            miniCard.animate().cancel()
            miniCard.translationY = 0f
            miniCard.alpha = 1f
            applyMiniPlayerLift(miniCard, 0f)
            clearRippleState(miniCard)
        }
    }

    private fun findClickableAncestor(view: View): View? {
        var current: View? = view
        repeat(4) {
            val v = current ?: return null
            if (v.isClickable) return v
            current = v.parent as? View
        }
        return null
    }

    private fun clearRippleState(view: View?) {
        if (view == null) return
        view.isPressed = false
        view.jumpDrawablesToCurrentState()
        clearRippleInDrawable(view.foreground)
        clearRippleInDrawable(view.background)
        view.invalidate()
    }

    private fun clearRippleInDrawable(drawable: Drawable?) {
        when (drawable) {
            is RippleDrawable -> {
                drawable.state = IntArray(0)
                drawable.jumpToCurrentState()
                if (drawable.isVisible) {
                    drawable.setVisible(false, false)
                    drawable.setVisible(true, false)
                }
            }
            is LayerDrawable -> {
                for (i in 0 until drawable.numberOfLayers) {
                    clearRippleInDrawable(drawable.getDrawable(i))
                }
            }
            is DrawableWrapper -> clearRippleInDrawable(drawable.drawable)
        }
    }

    fun hideHeroReturnTarget() {
        val target = heroReturnTarget ?: return
        val view = target.view.get() ?: return
        if (target.hidden || !view.isAttachedToWindow) return
        view.animate().cancel()
        view.alpha = 0f
        target.hidden = true
    }

    fun revealHeroReturnTarget() {
        resetHostChrome()
        val target = heroReturnTarget ?: return
        heroReturnTarget = null
        val view = target.view.get()
        if (view != null && target.hidden) {
            view.animate().cancel()
            view.alpha = 1f
        }
    }

    private fun isUsableCover(view: View): Boolean {
        if (!view.isAttachedToWindow || !view.isShown || view.width <= 0 || view.height <= 0) {
            return false
        }
        val root = view.rootView
        val rootLoc = IntArray(2)
        root.getLocationOnScreen(rootLoc)
        val screen = Rect(rootLoc[0], rootLoc[1], rootLoc[0] + root.width, rootLoc[1] + root.height)
        return Rect.intersects(screen, captureScreenRect(view) ?: return false)
    }

    fun configureNoSystemPlayerTransitions(activity: Activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            activity.overrideActivityTransition(Activity.OVERRIDE_TRANSITION_OPEN, 0, 0)
            activity.overrideActivityTransition(Activity.OVERRIDE_TRANSITION_CLOSE, 0, 0)
        }
    }

    fun finishNoSystemPlayerTransitions(activity: Activity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            @Suppress("DEPRECATION")
            activity.overridePendingTransition(0, 0)
        }
    }

    private tailrec fun findActivity(context: Context?): Activity? = when (context) {
        is Activity -> context
        is ContextWrapper -> findActivity(context.baseContext)
        else -> null
    }

    /**
     * Standard horizontal push/pop page transition: outgoing shifts left (-100%p) while
     * incoming enters from the right (+100%p -> 0); closing reverses the exact motion.
     */
    fun startSlidePage(context: Context, intent: Intent) {
        val host = findActivity(context)
        if (host != null && areAnimatorsEnabled(host)) {
            val options = ActivityOptions.makeCustomAnimation(
                host,
                R.anim.cairn_page_enter,
                R.anim.cairn_page_exit
            )
            host.startActivity(intent, options.toBundle())
        } else {
            if (host == null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    fun configureSlidePageTarget(activity: Activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            if (areAnimatorsEnabled(activity)) {
                activity.overrideActivityTransition(
                    Activity.OVERRIDE_TRANSITION_OPEN,
                    R.anim.cairn_page_enter,
                    R.anim.cairn_page_exit
                )
                activity.overrideActivityTransition(
                    Activity.OVERRIDE_TRANSITION_CLOSE,
                    R.anim.cairn_page_pop_enter,
                    R.anim.cairn_page_pop_exit
                )
            } else {
                activity.overrideActivityTransition(Activity.OVERRIDE_TRANSITION_OPEN, 0, 0)
                activity.overrideActivityTransition(Activity.OVERRIDE_TRANSITION_CLOSE, 0, 0)
            }
        }
    }

    fun finishSlidePage(activity: Activity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            @Suppress("DEPRECATION")
            if (areAnimatorsEnabled(activity)) {
                activity.overridePendingTransition(
                    R.anim.cairn_page_pop_enter,
                    R.anim.cairn_page_pop_exit
                )
            } else {
                activity.overridePendingTransition(0, 0)
            }
        }
    }

    /**
     * Smoothly scrolls [recyclerView] so [position] lands centered vertically inside the viewport.
     */
    fun beginFadeThrough(container: ViewGroup, durationMs: Long = DURATION_FADE_THROUGH) {
        if (!areAnimatorsEnabled(container.context)) return
        container.children.forEach { child ->
            if (child is ViewGroup) {
                ViewGroupCompat.setTransitionGroup(child, true)
            }
        }
        TransitionManager.endTransitions(container)
        TransitionManager.beginDelayedTransition(
            container,
            MaterialFadeThrough().apply {
                duration = durationMs
            }
        )
    }

    /**
     * Crossfades the toolbar title in step with a fade through: fade the old title out, swap the
     * text, fade the new one in. Rapid changes reuse the running fade and show the latest title.
     */
    fun crossfadeToolbarTitle(toolbar: Toolbar, update: () -> Unit) {
        val title = findToolbarTitleView(toolbar)
        if (title == null || !areAnimatorsEnabled(toolbar.context)) {
            update()
            return
        }
        val state = title.getTag(R.id.tag_toolbar_title_state) as? ToolbarTitleState
            ?: ToolbarTitleState().also { title.setTag(R.id.tag_toolbar_title_state, it) }
        state.update = update
        if (state.fadingOut) return

        state.fadingOut = true
        title.animate().cancel()
        title.animate()
            .alpha(0f)
            .setDuration(DURATION_TITLE_FADE_OUT)
            .setInterpolator(accelerateInterpolator)
            .withEndAction {
                state.update?.invoke()
                state.update = null
                state.fadingOut = false
                title.animate()
                    .alpha(1f)
                    .setDuration(DURATION_TITLE_FADE_IN)
                    .setInterpolator(decelerateInterpolator)
                    .start()
            }
            .start()
    }

    /**
     * Runs an MD2 Fade Through transition on [toolbar]'s ActionMenuView right before toggling
     * menu item visibility so icons fade cleanly in place without horizontal jumping.
     */
    fun beginMenuFadeThrough(toolbar: Toolbar, durationMs: Long = DURATION_FADE_THROUGH) {
        if (!areAnimatorsEnabled(toolbar.context)) return
        for (i in 0 until toolbar.childCount) {
            val menuView = toolbar.getChildAt(i) as? ActionMenuView ?: continue
            TransitionManager.endTransitions(menuView)
            TransitionManager.beginDelayedTransition(
                menuView,
                MaterialFadeThrough().apply {
                    duration = durationMs
                }
            )
        }
    }

    fun cancelToolbarTransitions(toolbar: Toolbar) {
        findToolbarTitleView(toolbar)?.let { title ->
            title.animate().cancel()
            (title.getTag(R.id.tag_toolbar_title_state) as? ToolbarTitleState)?.let {
                it.fadingOut = false
                it.update = null
            }
            title.alpha = 1f
        }
        for (i in 0 until toolbar.childCount) {
            val menuView = toolbar.getChildAt(i) as? ActionMenuView ?: continue
            TransitionManager.endTransitions(menuView)
        }
    }

    private fun findToolbarTitleView(toolbar: Toolbar): TextView? {
        val currentTitle = toolbar.title?.toString()
        var fallback: TextView? = null
        for (i in 0 until toolbar.childCount) {
            val tv = toolbar.getChildAt(i) as? TextView ?: continue
            if (tv.text?.toString() == currentTitle) return tv
            if (fallback == null) fallback = tv
        }
        return fallback
    }

    /**
     * Runs a standard MD2 Fade transition inside [container].
     */
    fun beginFade(container: ViewGroup, durationMs: Long = DURATION_FADE_ENTER) {
        if (!areAnimatorsEnabled(container.context)) return
        TransitionManager.endTransitions(container)
        TransitionManager.beginDelayedTransition(
            container,
            MaterialFade().apply {
                duration = durationMs
            }
        )
    }

    /**
     * Smooth GPU-composited visibility toggle for bottom-docked persistent elements such as MiniPlayer.
     */
    fun setBottomBarVisible(
        view: View,
        visible: Boolean,
        animate: Boolean,
        onVisibilityCommitted: (() -> Unit)? = null
    ) {
        view.animate().cancel()
        if (!animate || !areAnimatorsEnabled(view.context)) {
            val changed = (view.visibility == View.VISIBLE) != visible
            view.alpha = 1f
            view.translationY = 0f
            view.visibility = if (visible) View.VISIBLE else View.GONE
            if (changed) onVisibilityCommitted?.invoke()
            return
        }

        val offsetPx = 16f * view.resources.displayMetrics.density
        if (visible) {
            if (view.visibility == View.VISIBLE && view.alpha >= 0.99f && view.translationY == 0f) {
                return
            }
            val wasHidden = view.visibility != View.VISIBLE
            view.alpha = 0f
            view.translationY = offsetPx
            view.visibility = View.VISIBLE
            if (wasHidden) onVisibilityCommitted?.invoke()
            view.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(DURATION_VISIBILITY_IN)
                .setInterpolator(decelerateInterpolator)
                .start()
        } else {
            if (view.visibility != View.VISIBLE) {
                view.visibility = View.GONE
                view.alpha = 1f
                view.translationY = 0f
                return
            }
            view.animate()
                .alpha(0f)
                .translationY(offsetPx)
                .setDuration(DURATION_VISIBILITY_OUT)
                .setInterpolator(accelerateInterpolator)
                .withEndAction {
                    view.visibility = View.GONE
                    view.alpha = 1f
                    view.translationY = 0f
                    onVisibilityCommitted?.invoke()
                }
                .start()
        }
    }

    /**
     * Smoothly fades a view in/out using standard MD2 Fade durations (150ms in / 75ms out).
     */
    fun setAlphaVisible(view: View, visible: Boolean, animate: Boolean = true, invisibleWhenHidden: Boolean = false) {
        val targetVis = if (visible) View.VISIBLE else if (invisibleWhenHidden) View.INVISIBLE else View.GONE
        view.animate().cancel()
        if (!animate || !areAnimatorsEnabled(view.context)) {
            view.alpha = 1f
            view.visibility = targetVis
            return
        }
        if (visible) {
            if (view.visibility == View.VISIBLE && view.alpha >= 0.99f) return
            view.alpha = 0f
            view.visibility = View.VISIBLE
            view.animate()
                .alpha(1f)
                .setDuration(DURATION_FADE_ENTER)
                .setInterpolator(decelerateInterpolator)
                .start()
        } else {
            if (view.visibility != View.VISIBLE) {
                view.visibility = targetVis
                view.alpha = 1f
                return
            }
            view.animate()
                .alpha(0f)
                .setDuration(DURATION_FADE_EXIT)
                .setInterpolator(accelerateInterpolator)
                .withEndAction {
                    view.visibility = targetVis
                    view.alpha = 1f
                }
                .start()
        }
    }

    /**
     * Gentle artwork / list crossfade on content change.
     */
    fun pulseContentCrossfade(view: View, fromAlpha: Float = 0.5f, durationMs: Long = DURATION_FADE_ENTER) {
        view.animate().cancel()
        if (!areAnimatorsEnabled(view.context)) {
            view.alpha = 1f
            return
        }
        view.alpha = fromAlpha
        view.animate()
            .alpha(1f)
            .setDuration(durationMs)
            .setInterpolator(standardInterpolator)
            .start()
    }

    /**
     * Scales [view] down immediately on finger press (ACTION_DOWN) and springs back on release
     * without intercepting click or ripple handling.
     */
    @SuppressLint("ClickableViewAccessibility")
    fun attachPressScale(view: View, pressedScale: Float = 0.92f) {
        view.setOnTouchListener { v, event ->
            if (!v.isEnabled || !areAnimatorsEnabled(v.context)) {
                if (v.scaleX != 1f || v.scaleY != 1f) {
                    v.scaleX = 1f
                    v.scaleY = 1f
                }
                return@setOnTouchListener false
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().cancel()
                    v.animate()
                        .scaleX(pressedScale)
                        .scaleY(pressedScale)
                        .setDuration(70L)
                        .setInterpolator(standardInterpolator)
                        .start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().cancel()
                    v.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(130L)
                        .setInterpolator(decelerateInterpolator)
                        .start()
                }
            }
            false
        }
    }

    /**
     * Smoothly scrolls [recyclerView] so [position] lands centered vertically inside the viewport
     * using a unified [FastOutSlowInInterpolator] curve without linear-to-decelerate hitching.
     */
    fun smoothScrollToCenter(recyclerView: RecyclerView, position: Int) {
        val lm = recyclerView.layoutManager ?: return
        if (position < 0) return
        val scroller = object : LinearSmoothScroller(recyclerView.context) {
            override fun calculateDtToFit(
                viewStart: Int,
                viewEnd: Int,
                boxStart: Int,
                boxEnd: Int,
                snapPreference: Int
            ): Int = (boxStart + (boxEnd - boxStart) / 2) - (viewStart + (viewEnd - viewStart) / 2)

            override fun calculateSpeedPerPixel(displayMetrics: android.util.DisplayMetrics): Float {
                return 120f / displayMetrics.densityDpi
            }

            override fun calculateTimeForScrolling(dx: Int): Int {
                return super.calculateTimeForScrolling(dx).coerceIn(180, 360)
            }

            override fun onTargetFound(
                targetView: View,
                state: RecyclerView.State,
                action: RecyclerView.SmoothScroller.Action
            ) {
                val dy = calculateDyToMakeVisible(targetView, verticalSnapPreference)
                val dx = calculateDxToMakeVisible(targetView, horizontalSnapPreference)
                val distance = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toInt()
                val time = calculateTimeForDeceleration(distance).coerceIn(240, 380)
                if (time > 0) {
                    action.update(-dx, -dy, time, standardInterpolator)
                }
            }
        }
        scroller.targetPosition = position
        lm.startSmoothScroll(scroller)
    }
}
