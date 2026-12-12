package com.lighttv.launcher

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.content.res.Resources

/** Radik 1.0 Spatial visual system ported from the iOS 20 Spatial TV launcher. */
object RadikMetroTheme {
    val background: Int = Color.rgb(5, 7, 14)
    val surface: Int = Color.argb(34, 255, 255, 255)
    val surfaceAlt: Int = Color.argb(58, 255, 255, 255)
    val text: Int = Color.WHITE
    val secondaryText: Int = Color.argb(190, 235, 242, 255)
    val focus: Int get() = blue
    val blue: Int = Color.rgb(10, 132, 255)
    val cyan: Int = Color.rgb(90, 200, 250)
    val green: Int = Color.rgb(48, 209, 88)
    val orange: Int = Color.rgb(255, 159, 10)
    val purple: Int = Color.rgb(191, 90, 242)
    val teal: Int = Color.rgb(100, 210, 255)
    val red: Int = Color.rgb(255, 69, 58)

    fun wallpaper(): GradientDrawable = GradientDrawable(
        GradientDrawable.Orientation.TL_BR,
        intArrayOf(Color.rgb(6, 11, 25), Color.rgb(14, 27, 61), Color.rgb(4, 6, 12))
    )

    fun tile(color: Int, focused: Boolean = false): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(if (color == blue || color == focus) Color.argb(155, 10, 132, 255) else color)
        cornerRadius = 24f * Resources.getSystem().displayMetrics.density
        setStroke((if (focused) 2.5f else 1f).times(Resources.getSystem().displayMetrics.density).toInt().coerceAtLeast(1),
            if (focused) Color.WHITE else Color.argb(72, 255, 255, 255))
    }
}
