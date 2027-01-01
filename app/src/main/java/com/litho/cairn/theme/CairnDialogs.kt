package com.litho.cairn.theme

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.view.animation.Interpolator
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.view.WindowCallbackWrapper
import androidx.core.view.ViewCompat
import androidx.core.view.doOnPreDraw
import androidx.interpolator.view.animation.FastOutLinearInInterpolator
import androidx.interpolator.view.animation.LinearOutSlowInInterpolator
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.shape.MaterialShapeDrawable
import com.litho.cairn.R
import com.litho.cairn.ui.common.CairnMotion
import kotlin.math.roundToInt

/** [MaterialAlertDialogBuilder] whose dialogs follow runtime theme color changes. */
class CairnAlertDialogBuilder(context: Context) : MaterialAlertDialogBuilder(context) {
    override fun create(): AlertDialog = super.create().cairnThemed()
}

/** [BottomSheetDialog] with full-height slide transitions and an alpha-faded scrim. */
class CairnBottomSheetDialog(context: Context) : BottomSheetDialog(context) {

    private var scrimProgress: Float = 0f
    private var enterAnimated: Boolean = false
    private var isDismissingWithAnim: Boolean = false
    private var dismissImmediately: Boolean = false
    private var activeAnimator: ValueAnimator? = null
    private var currentSheet: View? = null
    private var scrimView: View? = null
    private val scrimDrawable = ColorDrawable(Color.BLACK).apply { alpha = 0 }

    init {
        window?.let { w ->
            w.setWindowAnimations(0)
            w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            w.setDimAmount(0f)
        }
        dismissWithAnimation = false
    }

    override fun onStart() {
        super.onStart()
        window?.let { w ->
            w.setWindowAnimations(0)
            w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            w.setDimAmount(0f)
        }
        if (enterAnimated) return
        enterAnimated = true

        val sheet = findViewById<View>(com.google.android.material.R.id.design_bottom_sheet) ?: return
        applyThemedSheetBackground(sheet)
        val outside = findViewById<View>(com.google.android.material.R.id.touch_outside)
        currentSheet = sheet
        scrimView = outside
        outside?.apply {
            setTag(R.id.cairn_theme_skip, true)
            background = scrimDrawable
        }
        installDragScrimSync(sheet)

        if (!CairnMotion.areAnimatorsEnabled(context)) {
            sheet.visibility = View.VISIBLE
            sheet.translationY = 0f
            applyScrim(1f)
            return
        }

        // Hide sheet until pre-draw computes the exact travel distance so it never flashes at rest.
        applyScrim(0f)
        sheet.visibility = View.INVISIBLE
        sheet.doOnPreDraw {
            if (isDismissingWithAnim || dismissImmediately) return@doOnPreDraw
            val travelPx = computeTravelPx(sheet)
            if (travelPx <= 0f) {
                sheet.translationY = 0f
                sheet.visibility = View.VISIBLE
                applyScrim(1f)
                return@doOnPreDraw
            }
            sheet.translationY = travelPx
            sheet.visibility = View.VISIBLE
            startSheetTransition(
                sheet = sheet,
                fromY = travelPx,
                toY = 0f,
                fromScrim = 0f,
                toScrim = 1f,
                durationMs = ENTER_DURATION_MS,
                interpolator = enterInterpolator
            )
        }
    }

    private fun applyThemedSheetBackground(sheet: View) {
        val bg = sheet.background
        val elev = ViewCompat.getElevation(sheet).takeIf { it > 0f }
            ?: (16f * sheet.resources.displayMetrics.density)
        val surfaceColor = CairnTheme.elevatedSurfaceColor(sheet.context, elev)
        if (bg is MaterialShapeDrawable) {
            bg.fillColor = ColorStateList.valueOf(surfaceColor)
            sheet.setTag(R.id.cairn_theme_surface_overlay, true)
        }
    }

    private fun installDragScrimSync(sheet: View) {
        val behavior = runCatching { BottomSheetBehavior.from(sheet) }.getOrNull() ?: return
        behavior.addBottomSheetCallback(object : BottomSheetBehavior.BottomSheetCallback() {
            override fun onStateChanged(bottomSheet: View, newState: Int) {
                if (newState == BottomSheetBehavior.STATE_HIDDEN && !isDismissingWithAnim) {
                    dismissSilently()
                }
            }

            override fun onSlide(bottomSheet: View, slideOffset: Float) {
                if (isDismissingWithAnim || activeAnimator?.isRunning == true) return
                val factor = if (slideOffset >= 0f) 1f else (1f + slideOffset).coerceIn(0f, 1f)
                applyScrim(factor)
            }
        })
    }

    override fun dismiss() {
        if (dismissImmediately || !isShowing) {
            cancelAnimator()
            super.dismiss()
            return
        }
        if (isDismissingWithAnim) return

        val sheet = currentSheet ?: findViewById(com.google.android.material.R.id.design_bottom_sheet)
        if (sheet == null || !sheet.isAttachedToWindow || !CairnMotion.areAnimatorsEnabled(context)) {
            cancelAnimator()
            super.dismiss()
            return
        }

        val travelPx = computeTravelPx(sheet)
        if (travelPx <= 1f || sheet.translationY >= travelPx - 1f) {
            cancelAnimator()
            super.dismiss()
            return
        }

        isDismissingWithAnim = true
        sheet.visibility = View.VISIBLE
        startSheetTransition(
            sheet = sheet,
            fromY = sheet.translationY,
            toY = travelPx,
            fromScrim = scrimProgress,
            toScrim = 0f,
            durationMs = EXIT_DURATION_MS,
            interpolator = exitInterpolator,
            onEnd = {
                isDismissingWithAnim = false
                super.dismiss()
            }
        )
    }

    fun dismissSilently() {
        dismissImmediately = true
        cancelAnimator()
        window?.setWindowAnimations(0)
        runCatching { super.dismiss() }
    }

    override fun onDetachedFromWindow() {
        cancelAnimator()
        super.onDetachedFromWindow()
    }

    private fun computeTravelPx(sheet: View): Float {
        val parent = sheet.parent as? View
        return if (parent != null && parent.height > sheet.top) {
            (parent.height - sheet.top).toFloat()
        } else {
            sheet.height.toFloat()
        }
    }

    private fun applyScrim(progress: Float) {
        scrimProgress = progress.coerceIn(0f, 1f)
        scrimDrawable.alpha = (SCRIM_MAX_ALPHA * scrimProgress).roundToInt()
        scrimView?.invalidate()
    }

    private fun startSheetTransition(
        sheet: View,
        fromY: Float,
        toY: Float,
        fromScrim: Float,
        toScrim: Float,
        durationMs: Long,
        interpolator: Interpolator,
        onEnd: (() -> Unit)? = null
    ) {
        cancelAnimator()
        sheet.translationY = fromY
        applyScrim(fromScrim)
        var cancelled = false
        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            this.interpolator = interpolator
            addUpdateListener { va ->
                val f = va.animatedFraction
                sheet.translationY = fromY + (toY - fromY) * f
                applyScrim(fromScrim + (toScrim - fromScrim) * f)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (activeAnimator === animation) {
                        activeAnimator = null
                    }
                    if (!cancelled) {
                        sheet.translationY = toY
                        applyScrim(toScrim)
                        onEnd?.invoke()
                    }
                }
            })
        }
        activeAnimator = animator
        animator.start()
    }

    private fun cancelAnimator() {
        activeAnimator?.cancel()
        activeAnimator = null
    }

    companion object {
        private const val ENTER_DURATION_MS = 250L
        private const val EXIT_DURATION_MS = 200L
        // Matches PlayerActivity scrim opacity (0.32f).
        private const val SCRIM_MAX_ALPHA = 82
        private val enterInterpolator = LinearOutSlowInInterpolator()
        private val exitInterpolator = FastOutLinearInInterpolator()
    }
}

/** Registers a dialog window with [CairnTheme] once attached. */
fun <T : Dialog> T.cairnThemed(): T {
    val dialogWindow = window ?: return this
    val original = dialogWindow.callback ?: return this
    if (original is ThemedCallback) return this
    dialogWindow.callback = ThemedCallback(original, dialogWindow)
    return this
}

@SuppressLint("RestrictedApi")
private class ThemedCallback(delegate: Window.Callback, private val window: Window) : WindowCallbackWrapper(delegate) {
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        val decor = window.decorView
        decor.findViewById<View?>(com.google.android.material.R.id.design_bottom_sheet)?.let { sheet ->
            val bg = sheet.background
            if (bg is MaterialShapeDrawable) {
                val elev = ViewCompat.getElevation(sheet).takeIf { it > 0f }
                    ?: (16f * sheet.resources.displayMetrics.density)
                bg.fillColor = ColorStateList.valueOf(CairnTheme.elevatedSurfaceColor(sheet.context, elev))
                sheet.setTag(R.id.cairn_theme_surface_overlay, true)
            }
        }
        val bg = decor.background
        if (bg is MaterialShapeDrawable) {
            val elev = ViewCompat.getElevation(decor).takeIf { it > 0f }
                ?: (24f * decor.resources.displayMetrics.density)
            bg.fillColor = ColorStateList.valueOf(CairnTheme.elevatedSurfaceColor(decor.context, elev))
            decor.setTag(R.id.cairn_theme_surface_overlay, true)
        }
        CairnTheme.attachWindow(window)
        CairnTypography.attachWindow(window)
        CairnTypography.applyToHierarchy(decor)
        // Second pass covers AlertDialog ListView single-choice rows laid out on first frame.
        decor.post {
            if (decor.isAttachedToWindow) {
                CairnTypography.applyToHierarchy(decor)
            }
        }
    }
}
