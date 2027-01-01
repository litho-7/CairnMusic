package com.litho.cairn.ui.settings

import android.app.AlertDialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputFilter
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.content.res.AppCompatResources
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.litho.cairn.R
import com.litho.cairn.theme.CairnAlertDialogBuilder
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.ui.common.CairnThemeControls
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * Interactive HSV color picker dialog featuring a smooth circular hue/saturation wheel,
 * a brightness bar, split before/after live preview swatch, quick presets, and two-way
 * synced HEX input.
 */
object CairnColorPickerDialog {

    private val QUICK_PRESETS = intArrayOf(
        0xFF2A9D8F.toInt(),
        0xFF1E88E5.toInt(),
        0xFF5C6BC0.toInt(),
        0xFF8E24AA.toInt(),
        0xFFD81B60.toInt(),
        0xFFE53935.toInt(),
        0xFFFB8C00.toInt(),
        0xFF43A047.toInt()
    )

    fun show(
        context: Context,
        initialColor: Int,
        onColorConfirmed: (Int) -> Unit
    ) {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val hsv = FloatArray(3)
        Color.colorToHSV(initialColor or 0xFF000000.toInt(), hsv)
        if (hsv[2] < 0.2f) hsv[2] = 0.7f
        var currentColor = Color.HSVToColor(hsv)
        var syncingText = false

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(16), dp(24), dp(8))
        }

        // Top row: split before/after color preview swatch + synced HEX input
        val previewRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val swatchCard = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(dp(80), dp(48))
            setTag(R.id.cairn_theme_skip, true)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(4).toFloat()
                setStroke(dp(1), CairnTheme.color(context, R.color.cairn_divider))
            }
            clipToOutline = true
        }
        val oldSwatch = View(context).apply {
            setTag(R.id.cairn_theme_skip, true)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
            setBackgroundColor(initialColor or 0xFF000000.toInt())
        }
        val newSwatch = View(context).apply {
            setTag(R.id.cairn_theme_skip, true)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
            setBackgroundColor(currentColor)
        }
        swatchCard.addView(oldSwatch)
        swatchCard.addView(newSwatch)

        val inputLayout = TextInputLayout(
            context,
            null,
            com.google.android.material.R.attr.textInputOutlinedStyle
        ).apply {
            hint = "HEX"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(16)
            }
        }
        val hexInput = TextInputEditText(inputLayout.context).apply {
            setSingleLine(true)
            filters = arrayOf(InputFilter.LengthFilter(7))
            setText(formatHex(currentColor))
        }
        inputLayout.addView(hexInput)
        CairnThemeControls.applyTextInputStyle(inputLayout, hexInput, context)

        previewRow.addView(swatchCard)
        previewRow.addView(inputLayout)
        root.addView(previewRow)

        // Interactive Hue/Saturation color wheel
        val wheelView = ColorWheelView(context).apply {
            setTag(R.id.cairn_theme_skip, true)
            layoutParams = LinearLayout.LayoutParams(dp(208), dp(208)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(16)
            }
        }
        root.addView(wheelView)

        // Brightness (Value) label + bar
        val valueLabel = TextView(context).apply {
            text = "明度 ${(hsv[2] * 100).toInt()}%"
            setTextAppearance(com.google.android.material.R.style.TextAppearance_MaterialComponents_Caption)
            setTextColor(CairnTheme.color(context, R.color.cairn_text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(12)
            }
        }
        val valueBar = ColorValueBarView(context).apply {
            setTag(R.id.cairn_theme_skip, true)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(40)
            )
        }
        root.addView(valueLabel)
        root.addView(valueBar)

        // Quick preset swatches (2 rows x 4 columns so every cell stays square and unclipped)
        val presetRow = android.widget.GridLayout(context).apply {
            columnCount = 4
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8)
            }
        }

        fun syncAll(updateText: Boolean) {
            currentColor = Color.HSVToColor(hsv)
            newSwatch.setBackgroundColor(currentColor)
            wheelView.setHsv(hsv[0], hsv[1], hsv[2])
            valueBar.setHsv(hsv[0], hsv[1], hsv[2])
            valueLabel.text = "明度 ${(hsv[2] * 100).toInt()}%"
            if (updateText) {
                syncingText = true
                val formatted = formatHex(currentColor)
                hexInput.setText(formatted)
                hexInput.setSelection(formatted.length)
                inputLayout.error = null
                syncingText = false
            }
        }

        wheelView.onHueSatChanged = { hue, sat ->
            hsv[0] = hue
            hsv[1] = sat
            syncAll(updateText = true)
        }
        valueBar.onValueChanged = { value ->
            hsv[2] = value
            syncAll(updateText = true)
        }

        for (preset in QUICK_PRESETS) {
            val slot = FrameLayout(context).apply {
                layoutParams = android.widget.GridLayout.LayoutParams().apply {
                    width = 0
                    height = dp(48)
                    columnSpec = android.widget.GridLayout.spec(android.widget.GridLayout.UNDEFINED, 1f)
                }
            }
            // Keep the ripple host strictly square so ripple_circle_bounded stays a true circle.
            val cell = FrameLayout(context).apply {
                layoutParams = FrameLayout.LayoutParams(dp(40), dp(40), Gravity.CENTER)
                isClickable = true
                isFocusable = true
                background = AppCompatResources.getDrawable(context, R.drawable.ripple_circle_bounded)
                contentDescription = formatHex(preset)
            }
            val dot = View(context).apply {
                setTag(R.id.cairn_theme_skip, true)
                layoutParams = FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(preset)
                }
            }
            cell.addView(dot)
            cell.setOnClickListener {
                Color.colorToHSV(preset, hsv)
                syncAll(updateText = true)
            }
            slot.addView(cell)
            presetRow.addView(slot)
        }
        root.addView(presetRow)

        hexInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (syncingText) return
                val raw = s?.toString()?.trim().orEmpty()
                val normalized = if (raw.startsWith("#")) raw else "#$raw"
                if (normalized.length == 7) {
                    val parsed = runCatching { Color.parseColor(normalized) }.getOrNull()
                    if (parsed != null) {
                        Color.colorToHSV(parsed, hsv)
                        inputLayout.error = null
                        syncAll(updateText = false)
                    } else {
                        inputLayout.error = "格式无效"
                    }
                } else {
                    inputLayout.error = null
                }
            }
        })

        syncAll(updateText = true)

        val dialog = CairnAlertDialogBuilder(context)
            .setTitle(R.string.settings_theme_source_custom)
            .setView(root)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_confirm, null)
            .create()

        dialog.setOnShowListener {
            CairnThemeControls.applyTextInputStyle(inputLayout, hexInput, context)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val raw = hexInput.text?.toString()?.trim().orEmpty()
                val normalized = if (raw.startsWith("#")) raw else "#$raw"
                val parsed = runCatching { Color.parseColor(normalized) }.getOrNull()
                if (parsed == null) {
                    inputLayout.error = "请输入有效 6 位色值"
                    return@setOnClickListener
                }
                dialog.dismiss()
                onColorConfirmed(parsed or 0xFF000000.toInt())
            }
        }
        dialog.show()
    }

    private fun formatHex(color: Int): String = String.format("#%06X", color and 0xFFFFFF)
}

/** Smooth shader-based circular HSV hue/saturation wheel with draggable thumb. */
private class ColorWheelView(context: Context) : View(context) {

    var onHueSatChanged: ((hue: Float, sat: Float) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val huePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val satPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dimPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = Color.argb(40, 0, 0, 0)
    }
    private val thumbFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val thumbOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
        color = Color.WHITE
    }
    private val thumbShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f * density
        color = Color.argb(72, 0, 0, 0)
    }

    private var cx = 0f
    private var cy = 0f
    private var radius = 0f
    private var hue = 0f
    private var sat = 0f
    private var value = 1f

    fun setHsv(h: Float, s: Float, v: Float) {
        hue = h
        sat = s
        value = v
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        cx = w / 2f
        cy = h / 2f
        radius = (min(w, h) / 2f - 12f * density).coerceAtLeast(1f)

        val hues = intArrayOf(
            Color.RED,
            Color.MAGENTA,
            Color.BLUE,
            Color.CYAN,
            Color.GREEN,
            Color.YELLOW,
            Color.RED
        )
        huePaint.shader = SweepGradient(cx, cy, hues, null)
        satPaint.shader = RadialGradient(
            cx,
            cy,
            radius,
            Color.WHITE,
            Color.TRANSPARENT,
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (radius <= 0f) return
        canvas.drawCircle(cx, cy, radius, huePaint)
        canvas.drawCircle(cx, cy, radius, satPaint)
        val dimAlpha = ((1f - value.coerceIn(0f, 1f)) * 220f).toInt().coerceIn(0, 220)
        if (dimAlpha > 0) {
            dimPaint.color = Color.argb(dimAlpha, 0, 0, 0)
            canvas.drawCircle(cx, cy, radius, dimPaint)
        }
        canvas.drawCircle(cx, cy, radius, borderPaint)

        val angleRad = Math.toRadians((-hue).toDouble())
        val dist = sat * radius
        val tx = cx + (cos(angleRad) * dist).toFloat()
        val ty = cy + (sin(angleRad) * dist).toFloat()
        val thumbRadius = 10f * density
        thumbFillPaint.color = Color.HSVToColor(floatArrayOf(hue, sat, value))
        canvas.drawCircle(tx, ty, thumbRadius, thumbShadowPaint)
        canvas.drawCircle(tx, ty, thumbRadius, thumbFillPaint)
        canvas.drawCircle(tx, ty, thumbRadius, thumbOuterPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val dx = event.x - cx
                val dy = event.y - cy
                val dist = hypot(dx, dy)
                val nextSat = (dist / radius).coerceIn(0f, 1f)
                var deg = -Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
                if (deg < 0f) deg += 360f
                hue = deg
                sat = nextSat
                onHueSatChanged?.invoke(hue, sat)
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}

/** Rounded horizontal brightness slider bar synchronized with the color wheel. */
private class ColorValueBarView(context: Context) : View(context) {

    var onValueChanged: ((Float) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = Color.argb(40, 0, 0, 0)
    }
    private val thumbFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val thumbOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
        color = Color.WHITE
    }
    private val thumbShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f * density
        color = Color.argb(72, 0, 0, 0)
    }
    private val trackRect = RectF()
    private var hue = 0f
    private var sat = 0f
    private var value = 1f

    fun setHsv(h: Float, s: Float, v: Float) {
        hue = h
        sat = s
        value = v.coerceIn(0.1f, 1f)
        updateShader()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val pad = 12f * density
        val trackH = 14f * density
        trackRect.set(pad, (h - trackH) / 2f, w - pad, (h + trackH) / 2f)
        updateShader()
    }

    private fun updateShader() {
        if (trackRect.width() <= 0f) return
        val fullColor = Color.HSVToColor(floatArrayOf(hue, sat, 1f))
        trackPaint.shader = LinearGradient(
            trackRect.left,
            0f,
            trackRect.right,
            0f,
            Color.BLACK,
            fullColor,
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (trackRect.width() <= 0f) return
        val r = trackRect.height() / 2f
        canvas.drawRoundRect(trackRect, r, r, trackPaint)
        canvas.drawRoundRect(trackRect, r, r, borderPaint)

        val thumbX = trackRect.left + trackRect.width() * value.coerceIn(0f, 1f)
        val thumbY = trackRect.centerY()
        val thumbR = 10f * density
        thumbFillPaint.color = Color.HSVToColor(floatArrayOf(hue, sat, value))
        canvas.drawCircle(thumbX, thumbY, thumbR, thumbShadowPaint)
        canvas.drawCircle(thumbX, thumbY, thumbR, thumbFillPaint)
        canvas.drawCircle(thumbX, thumbY, thumbR, thumbOuterPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val next = ((event.x - trackRect.left) / trackRect.width()).coerceIn(0.1f, 1f)
                value = next
                onValueChanged?.invoke(value)
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
