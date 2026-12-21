package com.lighttv.launcher

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable

/** Lightweight, preference-backed theme helpers for the TV home screen. */
object RadikMetroTheme {
    private const val PREFS = "radik_home_preferences"
    private const val KEY_ACCENT = "accent_color"
    private const val KEY_WALLPAPER = "wallpaper_style"

    val background: Int = Color.rgb(5, 7, 14)
    val surface: Int = Color.argb(34, 255, 255, 255)
    val surfaceAlt: Int = Color.argb(58, 255, 255, 255)
    val text: Int = Color.WHITE
    val secondaryText: Int = Color.argb(190, 235, 242, 255)
    val blue: Int = Color.rgb(10, 132, 255)
    val cyan: Int = Color.rgb(90, 200, 250)
    val green: Int = Color.rgb(48, 209, 88)
    val orange: Int = Color.rgb(255, 159, 10)
    val purple: Int = Color.rgb(191, 90, 242)
    val teal: Int = Color.rgb(100, 210, 255)
    val red: Int = Color.rgb(255, 69, 58)

    fun accent(context: Context): Int =
        if (RadikThemeManager.isLunaPalette(RadikThemeManager.current(context))) RadikThemeManager.accent(context)
        else context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_ACCENT, blue)

    /** Backward-compatible default wallpaper for remote/pairing screens. */
    fun wallpaper(): GradientDrawable = GradientDrawable(
        GradientDrawable.Orientation.TL_BR,
        intArrayOf(Color.rgb(6, 11, 25), Color.rgb(14, 27, 61), Color.rgb(4, 6, 12))
    )

    fun wallpaper(context: Context): GradientDrawable {
        val index = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_WALLPAPER, 0)
        val colors = when (index) {
            1 -> intArrayOf(Color.rgb(28, 12, 48), Color.rgb(57, 25, 88), Color.rgb(8, 7, 18))
            2 -> intArrayOf(Color.rgb(5, 35, 32), Color.rgb(10, 66, 58), Color.rgb(3, 12, 15))
            3 -> intArrayOf(Color.rgb(25, 27, 34), Color.rgb(45, 48, 58), Color.rgb(8, 9, 12))
            else -> intArrayOf(Color.rgb(6, 11, 25), Color.rgb(14, 27, 61), Color.rgb(4, 6, 12))
        }
        return GradientDrawable(GradientDrawable.Orientation.TL_BR, colors)
    }

    fun focusOutline(context: Context, accentColor: Int = accent(context)): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(Color.TRANSPARENT)
            cornerRadius = 24f * context.resources.displayMetrics.density
            setStroke(
                (2f * context.resources.displayMetrics.density).toInt().coerceAtLeast(2),
                accentColor
            )
        }

    fun glassCard(context: Context, accent: Int): StateListDrawable {
        val density = context.resources.displayMetrics.density
        fun card(focused: Boolean) = if (RadikThemeManager.current(context) == RadikThemeManager.Style.CLASSIC) {
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(if (focused) Color.argb(52, 255, 255, 255) else Color.argb(31, 255, 255, 255))
                cornerRadius = 24f * density
                setStroke(
                    (if (focused) 2f else 1f).times(density).toInt().coerceAtLeast(1),
                    if (focused) accent else Color.argb(56, 255, 255, 255)
                )
            }
        } else RadikThemeManager.surface(context, focused).apply {
            setStroke((if (focused) 2f else 1f).times(density).toInt().coerceAtLeast(1),
                if (focused) accent else Color.argb(85, 255, 255, 255))
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), card(true))
            addState(intArrayOf(), card(false))
        }
    }

    fun tile(context: Context, color: Int, focused: Boolean = false): GradientDrawable {
        if (color == blue && RadikThemeManager.current(context) != RadikThemeManager.Style.CLASSIC) {
            return RadikThemeManager.surface(context, focused).apply {
                setStroke((if (focused) 2f else 1f).times(context.resources.displayMetrics.density).toInt().coerceAtLeast(1),
                    if (focused) accent(context) else Color.argb(85, 255, 255, 255))
            }
        }
        return tile(color, focused)
    }

    fun tile(color: Int, focused: Boolean = false): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(if (color == blue) Color.argb(155, 10, 132, 255) else color)
        cornerRadius = 24f
        setStroke(
            if (focused) 3 else 1,
            if (focused) Color.WHITE else Color.argb(72, 255, 255, 255)
        )
    }
}
