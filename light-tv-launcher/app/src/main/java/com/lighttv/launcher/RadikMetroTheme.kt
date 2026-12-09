package com.lighttv.launcher

import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Color
import android.graphics.drawable.GradientDrawable

/**
 * Lightweight Radik iOS visual system.
 * Uses opaque Android views only: no blur, glass, Compose or animation dependency.
 * Colors follow the system light/dark appearance automatically.
 */
object RadikMetroTheme {
    private val dark: Boolean
        get() = (Resources.getSystem().configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) != Configuration.UI_MODE_NIGHT_NO

    val background: Int get() = if (dark) Color.rgb(0, 0, 0) else Color.rgb(242, 242, 247)
    val surface: Int get() = if (dark) Color.rgb(28, 28, 30) else Color.WHITE
    val surfaceAlt: Int get() = if (dark) Color.rgb(44, 44, 46) else Color.rgb(229, 229, 234)
    val text: Int get() = if (dark) Color.WHITE else Color.rgb(0, 0, 0)
    val secondaryText: Int get() = if (dark) Color.rgb(152, 152, 157) else Color.rgb(108, 108, 112)
    val focus: Int get() = blue

    val blue: Int = Color.rgb(10, 132, 255)
    val cyan: Int = Color.rgb(90, 200, 250)
    val green: Int = Color.rgb(48, 209, 88)
    val orange: Int = Color.rgb(255, 159, 10)
    val purple: Int = Color.rgb(191, 90, 242)
    val teal: Int = Color.rgb(100, 210, 255)
    val red: Int = Color.rgb(255, 69, 58)

    fun tile(color: Int, focused: Boolean = false): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(if (color == blue || color == focus) blue else color)
            cornerRadius = 16f * Resources.getSystem().displayMetrics.density
            if (focused) setStroke((3f * Resources.getSystem().displayMetrics.density).toInt().coerceAtLeast(3), blue)
        }
}
