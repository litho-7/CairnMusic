package com.litho.cairn.ui.common

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.util.AttributeSet
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.view.isVisible
import com.litho.cairn.R
import com.litho.cairn.theme.CairnColorMath
import com.litho.cairn.theme.CairnPalette
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnThemeAware
import com.litho.cairn.theme.CairnTypography
import com.litho.cairn.theme.Role
import kotlin.math.roundToInt

/** Shared track badges with an optional artist line. Badges wrap as whole units. */
class TrackMetadataLayout(context: Context, attrs: AttributeSet?) : ViewGroup(context, attrs), CairnThemeAware {
    private lateinit var resolving: TextView
    private lateinit var downloaded: ImageView
    private lateinit var source: TextView
    private lateinit var original: TextView
    private lateinit var artist: TextView
    private lateinit var bounds: Array<Rect>
    private val gap = (4 * resources.displayMetrics.density).roundToInt()
    private var neutralSource = false

    override fun onFinishInflate() {
        super.onFinishInflate()
        resolving = findViewById(R.id.tagTrackResolving)
        downloaded = findViewById(R.id.iconDownloadedCheck)
        source = findViewById(R.id.tagTrackSource)
        original = findViewById(R.id.tagTrackOriginal)
        artist = findViewById(R.id.trackSubtitle)
        bounds = Array(childCount) { Rect() }
        for (tag in arrayOf(resolving, source, original)) {
            CairnTypography.markRole(tag, CairnTypography.Role.SANS_MEDIUM)
            tag.background = GradientDrawable().apply { cornerRadius = 999f * resources.displayMetrics.density }
            tag.setTag(R.id.cairn_theme_skip, true)
        }
        downloaded.setTag(R.id.cairn_theme_skip, true)
    }

    fun bind(tags: SearchTrackDisplayTags, subtitle: String?, unavailable: Boolean = false) {
        val showTags = !tags.isResolving && !unavailable
        resolving.isVisible = tags.isResolving && !unavailable
        downloaded.isVisible = showTags && tags.isDownloaded
        source.isVisible = unavailable || (showTags && !tags.sourceLabel.isNullOrBlank())
        source.text = if (unavailable) context.getString(R.string.track_unavailable) else tags.sourceLabel
        neutralSource = unavailable || tags.sourceLabel == "本地"
        original.isVisible = showTags && tags.isOriginal
        artist.isVisible = !subtitle.isNullOrBlank()
        artist.text = subtitle
        applyColors(CairnTheme.palette(context))
    }

    override fun onCairnThemeChanged(from: CairnPalette, to: CairnPalette) = applyColors(to)

    private fun applyColors(palette: CairnPalette) {
        val ink = palette[Role.TEXT_PRIMARY]
        val paper = palette[Role.SURFACE]
        val onlineBg = palette[Role.BADGE_ONLINE_BG]
        val onlineText = palette[Role.BADGE_ONLINE_TEXT]
        fun TextView.tint(fill: Int, text: Int) {
            if (!isVisible) return
            val readable = CairnColorMath.contrast(text, fill) >= 4.5
            (background as GradientDrawable).setColor(if (readable) fill else ink)
            setTextColor(if (readable) text else paper)
        }
        downloaded.imageTintList = ColorStateList.valueOf(palette[Role.SECONDARY_TEXT])
        resolving.tint(onlineBg, onlineText)
        if (neutralSource) {
            // Dark MD2 sheets are elevated above the base surface. Keep the badge visible there.
            val mix = if (CairnColorMath.relativeLuminance(paper) < 0.5) 0.28f else 0.16f
            source.tint(CairnColorMath.blend(paper, ink, mix), ink)
        } else {
            source.tint(onlineBg, onlineText)
        }
        original.tint(palette[Role.PRIMARY], palette[Role.ON_PRIMARY])
        artist.setTextColor(palette[Role.TEXT_SECONDARY])
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        var x = 0
        var y = 0
        var lineHeight = 0
        var lineStart = 0
        fun alignLine(end: Int) {
            for (i in lineStart until end) {
                val box = bounds[i]
                box.offsetTo(box.left, y + (lineHeight - box.height()) / 2)
            }
        }

        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (!child.isVisible) continue
            val spacing = if (child === artist) gap * 2 else gap
            // Leave at least four characters of artist text before allowing ellipsis.
            val minimum = if (child === artist) {
                minOf(artist.paint.measureText(artist.text.toString()), artist.textSize * 4).roundToInt()
            } else {
                measureChild(child, widthMeasureSpec, heightMeasureSpec)
                child.measuredWidth
            }
            if (x > 0 && x + spacing + minimum > width) {
                alignLine(i)
                lineStart = i
                y += lineHeight + gap
                lineHeight = 0
                x = 0
            }
            if (x > 0) x += spacing
            if (child === artist) {
                child.measure(
                    MeasureSpec.makeMeasureSpec((width - x).coerceAtLeast(0), MeasureSpec.AT_MOST),
                    getChildMeasureSpec(heightMeasureSpec, y, child.layoutParams.height)
                )
            }
            bounds[i].set(x, y, x + child.measuredWidth, y + child.measuredHeight)
            x += child.measuredWidth
            lineHeight = maxOf(lineHeight, child.measuredHeight)
        }
        alignLine(childCount)
        setMeasuredDimension(width, resolveSize(y + lineHeight, heightMeasureSpec))
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (!child.isVisible) continue
            val box = bounds[i]
            val x = if (layoutDirection == LAYOUT_DIRECTION_RTL) width - box.right else box.left
            child.layout(x, box.top, x + box.width(), box.bottom)
        }
    }
}
