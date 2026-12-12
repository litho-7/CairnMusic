package com.litho.cairn.ui.common

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.provider.Settings
import android.transition.Slide
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.OvershootInterpolator
import androidx.core.view.ViewGroupCompat
import androidx.core.view.children
import androidx.interpolator.view.animation.FastOutLinearInInterpolator
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import androidx.interpolator.view.animation.LinearOutSlowInInterpolator
import androidx.recyclerview.widget.LinearSmoothScroller
import androidx.recyclerview.widget.RecyclerView
import androidx.transition.TransitionManager
import com.google.android.material.transition.MaterialFade
import com.google.android.material.transition.MaterialFadeThrough
import com.google.android.material.transition.platform.MaterialArcMotion
import com.google.android.material.transition.platform.MaterialContainerTransform
import com.google.android.material.transition.platform.MaterialContainerTransformSharedElementCallback
import com.litho.cairn.R

/**
 * Shared Material Design 2 (MD2) Motion utilities.
 * Keeps transitions hardware-accelerated (150ms–280ms) and zero-leak across Activities and Fragments.
 */
object CairnMotion {

    const val DURATION_FADE: Long = 160L
    const val DURATION_FADE_THROUGH: Long = 220L
    const val DURATION_VISIBILITY_IN: Long = 220L
    const val DURATION_VISIBILITY_OUT: Long = 180L
    const val SHARED_PLAYER_COVER_TRANSITION: String = "cairn_player_cover"
    const val EXTRA_SHARED_COVER: String = "extra_shared_cover"

    private val standardInterpolator = FastOutSlowInInterpolator()
    private val decelerateInterpolator = LinearOutSlowInInterpolator()
    private val accelerateInterpolator = FastOutLinearInInterpolator()
    private val heartOvershootInterpolator = OvershootInterpolator(1.5f)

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

    fun startModalPlayer(context: Context, intent: Intent) {
        intent.putExtra(EXTRA_SHARED_COVER, false)
        startWithAnim(context, intent, R.anim.cairn_modal_enter, R.anim.cairn_modal_parent_exit)
    }

    fun startSharedPlayerCover(context: Context, intent: Intent, sharedCoverView: View) {
        if (context is Activity &&
            areAnimatorsEnabled(context) &&
            sharedCoverView.isAttachedToWindow &&
            sharedCoverView.width > 0 &&
            sharedCoverView.height > 0
        ) {
            intent.putExtra(EXTRA_SHARED_COVER, true)
            val options = ActivityOptions.makeSceneTransitionAnimation(
                context,
                sharedCoverView,
                SHARED_PLAYER_COVER_TRANSITION
            )
            context.startActivity(intent, options.toBundle())
        } else {
            startModalPlayer(context, intent)
        }
    }

    fun configureSharedHost(activity: Activity) {
        activity.setExitSharedElementCallback(MaterialContainerTransformSharedElementCallback())
        activity.window.sharedElementsUseOverlay = false
    }

    fun configureSharedPlayerTransitions(activity: Activity, coverTarget: View) {
        activity.setEnterSharedElementCallback(MaterialContainerTransformSharedElementCallback())
        activity.window.enterTransition = Slide(Gravity.BOTTOM).apply {
            duration = 280L
            interpolator = standardInterpolator
            excludeTarget(android.R.id.statusBarBackground, true)
            excludeTarget(android.R.id.navigationBarBackground, true)
            excludeTarget(coverTarget, true)
        }
        activity.window.returnTransition = Slide(Gravity.BOTTOM).apply {
            duration = 240L
            interpolator = accelerateInterpolator
            excludeTarget(android.R.id.statusBarBackground, true)
            excludeTarget(android.R.id.navigationBarBackground, true)
            excludeTarget(coverTarget, true)
        }
        activity.window.sharedElementEnterTransition = MaterialContainerTransform().apply {
            addTarget(coverTarget)
            duration = 300L
            scrimColor = Color.TRANSPARENT
            containerColor = Color.TRANSPARENT
            fadeMode = MaterialContainerTransform.FADE_MODE_CROSS
            setPathMotion(MaterialArcMotion())
            interpolator = standardInterpolator
        }
        activity.window.sharedElementReturnTransition = MaterialContainerTransform().apply {
            addTarget(coverTarget)
            duration = 260L
            scrimColor = Color.TRANSPARENT
            containerColor = Color.TRANSPARENT
            fadeMode = MaterialContainerTransform.FADE_MODE_CROSS
            setPathMotion(MaterialArcMotion())
            interpolator = standardInterpolator
        }
    }

    fun startSharedAxisX(context: Context, intent: Intent) {
        startWithAnim(context, intent, R.anim.cairn_shared_x_enter, R.anim.cairn_shared_x_exit)
    }

    fun startSearch(context: Context, intent: Intent) {
        startWithAnim(context, intent, R.anim.cairn_search_enter, R.anim.cairn_hold_out)
    }

    fun configureModalClose(activity: Activity) {
        configureClose(activity, R.anim.cairn_modal_parent_enter, R.anim.cairn_modal_exit)
    }

    fun finishModalClose(activity: Activity) {
        finishWithLegacyFallback(activity, R.anim.cairn_modal_parent_enter, R.anim.cairn_modal_exit)
    }

    fun configureSharedAxisXClose(activity: Activity) {
        configureClose(activity, R.anim.cairn_shared_x_pop_enter, R.anim.cairn_shared_x_pop_exit)
    }

    fun finishSharedAxisXClose(activity: Activity) {
        finishWithLegacyFallback(activity, R.anim.cairn_shared_x_pop_enter, R.anim.cairn_shared_x_pop_exit)
    }

    fun configureSearchClose(activity: Activity) {
        configureClose(activity, R.anim.cairn_hold_in, R.anim.cairn_search_exit)
    }

    fun finishSearchClose(activity: Activity) {
        finishWithLegacyFallback(activity, R.anim.cairn_hold_in, R.anim.cairn_search_exit)
    }

    private fun startWithAnim(context: Context, intent: Intent, enterAnim: Int, exitAnim: Int) {
        if (context is Activity && areAnimatorsEnabled(context)) {
            val options = ActivityOptions.makeCustomAnimation(context, enterAnim, exitAnim)
            context.startActivity(intent, options.toBundle())
        } else {
            if (context !is Activity) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    private fun configureClose(activity: Activity, enterAnim: Int, exitAnim: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            activity.overrideActivityTransition(Activity.OVERRIDE_TRANSITION_CLOSE, enterAnim, exitAnim)
        }
    }

    private fun finishWithLegacyFallback(activity: Activity, enterAnim: Int, exitAnim: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE && areAnimatorsEnabled(activity)) {
            @Suppress("DEPRECATION")
            activity.overridePendingTransition(enterAnim, exitAnim)
        }
    }

    /**
     * Prepares a container for an MD2 Fade Through transition, grouping direct child ViewGroups
     * so whole pages/panels crossfade cleanly without per-row jitter.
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
     * Runs a lightweight MD2 Fade transition inside [container].
     */
    fun beginFade(container: ViewGroup, durationMs: Long = DURATION_FADE) {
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
     * Smoothly fades a view in/out with hardware alpha without triggering parent relayout.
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
                .setDuration(DURATION_FADE)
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
                .setDuration(DURATION_FADE)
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
    fun pulseContentCrossfade(view: View, fromAlpha: Float = 0.5f, durationMs: Long = DURATION_FADE) {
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
     * Crisp MD2 tactile scale feedback for primary transport buttons (e.g., Play/Pause FAB).
     */
    fun pulseScale(view: View, minScale: Float = 0.92f) {
        view.animate().cancel()
        if (!areAnimatorsEnabled(view.context)) {
            view.scaleX = 1f
            view.scaleY = 1f
            return
        }
        view.scaleX = 1f
        view.scaleY = 1f
        view.animate()
            .scaleX(minScale)
            .scaleY(minScale)
            .setDuration(75L)
            .setInterpolator(standardInterpolator)
            .withEndAction {
                view.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(110L)
                    .setInterpolator(decelerateInterpolator)
                    .start()
            }
            .start()
    }

    /**
     * Subtle MD2 heart pop animation when favoriting a track.
     */
    fun popFavorite(view: View) {
        view.animate().cancel()
        if (!areAnimatorsEnabled(view.context)) {
            view.scaleX = 1f
            view.scaleY = 1f
            return
        }
        view.scaleX = 0.84f
        view.scaleY = 0.84f
        view.animate()
            .scaleX(1.16f)
            .scaleY(1.16f)
            .setDuration(120L)
            .setInterpolator(heartOvershootInterpolator)
            .withEndAction {
                view.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(100L)
                    .setInterpolator(standardInterpolator)
                    .start()
            }
            .start()
    }

    /**
     * Smoothly scrolls [recyclerView] so [position] lands centered vertically inside the viewport.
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

            override fun calculateTimeForScrolling(dx: Int): Int {
                return super.calculateTimeForScrolling(dx).coerceIn(120, 260)
            }
        }
        scroller.targetPosition = position
        lm.startSmoothScroll(scroller)
    }
}
