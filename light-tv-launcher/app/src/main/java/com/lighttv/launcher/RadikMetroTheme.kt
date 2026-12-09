package com.lighttv.launcher

import android.graphics.Color
import android.graphics.drawable.GradientDrawable

/**
 * Shared, dependency-free Lumia/Metro palette for every on-device Radik screen.
 * Keep shapes flat and focus states high-contrast for TV D-pad navigation.
 */
object RadikMetroTheme {
    val background: Int = Color.rgb(0, 0, 0)
    val surface: Int = Color.rgb(32, 32, 32)
    val surfaceAlt: Int = Color.rgb(48, 48, 48)
    val text: Int = Color.WHITE
    val secondaryText: Int = Color.rgb(190, 190, 190)
    val focus: Int = Color.rgb(27, 161, 226)

    val blue: Int = Color.rgb(0, 80, 239)
    val cyan: Int = Color.rgb(27, 161, 226)
    val green: Int = Color.rgb(96, 169, 23)
    val orange: Int = Color.rgb(250, 104, 0)
    val purple: Int = Color.rgb(170, 0, 255)
    val teal: Int = Color.rgb(0, 171, 169)
    val red: Int = Color.rgb(229, 20, 0)

    fun tile(color: Int, focused: Boolean = false): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(color)
            cornerRadius = 0f
            if (focused) setStroke(3, Color.WHITE)
        }
}
