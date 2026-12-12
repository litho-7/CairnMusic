package com.litho.cairn.ui.common

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityOptions
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Rect
import java.lang.ref.WeakReference
import android.os.Build
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.Interpolator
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
import com.litho.cairn.R

/**
 * Shared Material Design 2 (MD2) Motion utilities.
 * Keeps transitions hardware-accelerated (150ms–300ms) and zero-leak across Activities and Fragments.
 */
object CairnMotion {

    const val DURATION_FADE: Long = 160L
    const val DURATION_FADE_THROUGH: Long = 220L
    const val DURATION_VISIBILITY_IN: Long = 220L
    const val DURATION_VISIBILITY_OUT: Long = 180L

    const val EXTRA_ORIGIN_RECT: String = "extra_origin_rect"

    private var returnCoverTargetRef: WeakReference<View>? = null

    val standardInterpolator: Interpolator = FastOutSlowInInterpolator()
    val decelerateInterpolator: Interpolator = LinearOutSlowInInterpolator()
    val accelerateInterpolator: Interpolator = FastOutLinearInInterpolator()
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

    fun captureScreenRect(view: View?): Rect? {
        if (view == null || !view.isAttachedToWindow || view.width <= 0 || view.height <= 0) {
            return null
        }
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        return Rect(loc[0], loc[1], loc[0] + view.width, loc[1] + view.height)
    }

    fun startPlayerWithOrigin(
        context: Context,
        intent: Intent,
        originRect: Rect?,
        returnCoverView: View? = null
    ) {
        originRect?.let { intent.putExtra(EXTRA_ORIGIN_RECT, it) }
        val resolvedReturnView = returnCoverView
            ?: findActivity(context)?.findViewById<View>(R.id.miniCover)
        returnCoverTargetRef = resolvedReturnView?.let { WeakReference(it) }
        startWithAnim(context, intent, 0, 0)
    }

    fun captureReturnMiniCoverRect(): Rect? {
        val target = returnCoverTargetRef?.get() ?: return null
        if (!target.isAttachedToWindow || !target.isShown || target.width <= 0 || target.height <= 0) {
            return null
        }
        return captureScreenRect(target)
    }

    fun clearReturnMiniCoverTarget() {
        returnCoverTargetRef = null
    }

    private tailrec fun findActivity(context: Context?): Activity? = when (context) {
        is Activity -> context
        is ContextWrapper -> findActivity(context.baseContext)
        else -> null
    }

    fun configureNoSystemClose(activity: Activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            activity.overrideActivityTransition(Activity.OVERRIDE_TRANSITION_CLOSE, 0, 0)
        }
    }

    fun finishNoSystemClose(activity: Activity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            @Suppress("DEPRECATION")
            activity.overridePendingTransition(0, 0)
        }
    }

    fun startSharedAxisX(context: Context, intent: Intent) {
        startWithAnim(context, intent, R.anim.cairn_shared_x_enter, R.anim.cairn_shared_x_exit)
    }

    fun startSearch(context: Context, intent: Intent) {
        startWithAnim(context, intent, R.anim.cairn_search_enter, R.anim.cairn_hold_out)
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
        if (context is Activity && (enterAnim == 0 && exitAnim == 0 || areAnimatorsEnabled(context))) {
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
