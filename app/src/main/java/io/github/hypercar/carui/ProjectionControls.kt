package io.github.hypercar.carui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

internal fun Context.projectionDp(value: Int) =
    (value * resources.displayMetrics.density).roundToInt()

internal fun Context.projectionPanel(titleRes: Int) = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    gravity = Gravity.CENTER
    val inset = projectionDp(24)
    setPadding(inset, inset, inset, inset)
    background = GradientDrawable(
        GradientDrawable.Orientation.TL_BR,
        intArrayOf(0xFF16263A.toInt(), 0xFF0C131F.toInt())
    )
    addView(TextView(context).apply {
        setText(titleRes)
        setTextColor(0xFFF4F8FF.toInt())
        textSize = 26f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        gravity = Gravity.CENTER
    })
}

internal fun Context.projectionButton(label: CharSequence, primary: Boolean = false) =
    Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 21f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        minimumHeight = projectionDp(88)
        val horizontalInset = projectionDp(16)
        val verticalInset = projectionDp(12)
        setPadding(horizontalInset, verticalInset, horizontalInset, verticalInset)
        setTextColor(ColorStateList(
            arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(0xFF96A6BC.toInt(), 0xFFF4F8FF.toInt())
        ))
        backgroundTintList = null
        defaultFocusHighlightEnabled = false

        fun surface(fill: Long, stroke: Long, strokeWidth: Int = 1) = GradientDrawable().apply {
            cornerRadius = projectionDp(18).toFloat()
            setColor(fill.toInt())
            setStroke(projectionDp(strokeWidth), stroke.toInt())
        }

        background = StateListDrawable().apply {
            val focused = android.R.attr.state_focused
            val pressed = android.R.attr.state_pressed
            addState(intArrayOf(-android.R.attr.state_enabled), surface(0xFF192331, 0xFF344257))
            addState(intArrayOf(focused, pressed), surface(0xFF335B86, 0xFFB9E3FF, 3))
            addState(intArrayOf(focused), surface(0xFF25466A, 0xFFB9E3FF, 3))
            addState(intArrayOf(pressed), surface(0xFF335B86, 0xFF7098BD))
            addState(intArrayOf(), surface(if (primary) 0xFF25466A else 0xFF1C2B3F, 0xFF526C87))
        }
    }
