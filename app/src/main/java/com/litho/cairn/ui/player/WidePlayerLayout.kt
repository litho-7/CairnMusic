package com.litho.cairn.ui.player

import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import com.litho.cairn.databinding.ActivityPlayerBinding
import kotlin.math.roundToInt

/** Keep the original controls and cover views so bindings and the shared cover transition stay valid. */
internal fun ActivityPlayerBinding.arrangeWidePlayer() {
    val ctx = root.context
    fun dp(value: Int) = (value * ctx.resources.displayMetrics.density).roundToInt()

    val panes = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        isBaselineAligned = false
    }
    centerStage.removeView(coverPanel)
    centerStage.removeView(lyricsPanel)
    centerStage.addView(panes, MATCH_PARENT, MATCH_PARENT)
    panes.addView(coverPanel, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
    panes.addView(lyricsPanel, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
    coverPanel.clipChildren = true
    coverFrame.clipChildren = true
    lyricsPanel.visibility = View.VISIBLE
    btnToggleLyrics.visibility = View.GONE
    btnToggleLyricsExpand.visibility = View.GONE

    // On short windows, keep the utility actions by the title and share one row below both panes.
    playerContentContainer.removeView(bottomActionBar)
    topBarEndSpacer.visibility = View.GONE
    bottomActionBar.setPadding(0, 0, 0, 0)
    playerTopBar.addView(bottomActionBar, dp(208), dp(48))
    val controls = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isBaselineAligned = false
        clipChildren = false
    }
    playerContentContainer.removeView(seekSection)
    playerContentContainer.removeView(transportSection)
    playerContentContainer.addView(controls, MATCH_PARENT, WRAP_CONTENT)
    transportSection.setPadding(0, 0, dp(8), 0)
    controls.addView(seekSection, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
    controls.addView(transportSection, WRAP_CONTENT, WRAP_CONTENT)
}
