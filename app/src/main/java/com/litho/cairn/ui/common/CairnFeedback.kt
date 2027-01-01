package com.litho.cairn.ui.common

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.View
import android.widget.Toast
import androidx.core.view.ViewCompat
import com.google.android.material.snackbar.Snackbar
import com.litho.cairn.R
import com.litho.cairn.theme.CairnTypography

/**
 * Shared MD2 feedback helper using anchored Snackbars so transient notices never cover
 * the BottomNavigationView or persistent MiniPlayer.
 */
object CairnFeedback {

    fun show(
        context: Context,
        message: CharSequence,
        longDuration: Boolean = false,
        actionLabel: CharSequence? = null,
        onAction: (() -> Unit)? = null
    ) {
        val activity = context.findActivity()
        val host = activity?.findViewById<View?>(R.id.snackbarHost)
            ?: activity?.findViewById<View>(android.R.id.content)
        if (activity == null || host == null) {
            Toast.makeText(
                context,
                message,
                if (longDuration) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
            ).show()
            return
        }
        val duration = if (longDuration) Snackbar.LENGTH_LONG else Snackbar.LENGTH_SHORT
        val snackbar = Snackbar.make(host, message, duration)

        val anchor = resolveDefaultAnchor(activity)
        if (anchor != null && anchor.isAttachedToWindow && anchor.visibility == View.VISIBLE) {
            snackbar.anchorView = anchor
        }

        if (!actionLabel.isNullOrBlank() && onAction != null) {
            snackbar.setAction(actionLabel) { onAction() }
        }
        CairnTypography.applyToHierarchy(snackbar.view)
        snackbar.show()
    }

    fun showOnView(
        hostView: View,
        message: CharSequence,
        longDuration: Boolean = false,
        actionLabel: CharSequence? = null,
        onAction: (() -> Unit)? = null
    ) {
        val duration = if (longDuration) Snackbar.LENGTH_LONG else Snackbar.LENGTH_SHORT
        val snackbar = Snackbar.make(hostView, message, duration)
        if (!actionLabel.isNullOrBlank() && onAction != null) {
            snackbar.setAction(actionLabel) { onAction() }
        }
        // BottomSheetDialog containers sit at 16dp elevation while Snackbar defaults to 6dp,
        // causing Snackbars attached to BottomSheetDialog's CoordinatorLayout to draw underneath
        // the sheet. Lift translationZ above the highest ancestor elevation so it stays visible.
        val maxAncestorZ = findMaxAncestorZ(hostView)
        val snackbarView = snackbar.view
        val currentZ = ViewCompat.getZ(snackbarView)
        val extraLiftPx = 8f * hostView.resources.displayMetrics.density
        if (maxAncestorZ + extraLiftPx > currentZ) {
            snackbarView.translationZ = (maxAncestorZ - ViewCompat.getElevation(snackbarView)) + extraLiftPx
        }
        snackbarView.bringToFront()
        CairnTypography.applyToHierarchy(snackbarView)
        snackbar.show()
    }

    private fun findMaxAncestorZ(view: View): Float {
        var maxZ = ViewCompat.getZ(view)
        var cursor = view.parent
        while (cursor is View) {
            val z = ViewCompat.getZ(cursor)
            if (z > maxZ) maxZ = z
            cursor = cursor.parent
        }
        return maxZ
    }

    private fun resolveDefaultAnchor(activity: Activity): View? {
        // `<include android:id="@+id/miniPlayer" .../>` overrides the root id `miniPlayerCard`.
        val miniPlayer = activity.findViewById<View?>(R.id.miniPlayer)
            ?: activity.findViewById<View?>(R.id.miniPlayerCard)
        if (miniPlayer != null && miniPlayer.visibility == View.VISIBLE) {
            return miniPlayer
        }
        val bottomNav = activity.findViewById<View?>(R.id.bottomNav)
        if (bottomNav != null && bottomNav.visibility == View.VISIBLE) {
            return bottomNav
        }
        return null
    }

    private tailrec fun Context.findActivity(): Activity? = when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.findActivity()
        else -> null
    }
}
