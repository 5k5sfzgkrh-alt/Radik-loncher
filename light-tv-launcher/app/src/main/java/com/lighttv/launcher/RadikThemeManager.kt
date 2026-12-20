package com.lighttv.launcher

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable

/** Shared, lightweight visual theme for every Radik screen. */
object RadikThemeManager {
    const val PREFS = "radik_visual_preferences"
    const val KEY_STYLE = "visual_style"

    enum class Style(val id: String, val title: String) {
        CLASSIC("classic", "Классический"),
        SPATIAL("spatial", "Spatial Glass"),
        MIDNIGHT("midnight", "Midnight Blue");

        companion object {
            fun fromId(id: String?): Style = entries.firstOrNull { it.id == id } ?: CLASSIC
        }
    }

    fun current(context: Context): Style {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return Style.fromId(prefs.getString(KEY_STYLE, Style.CLASSIC.id))
    }

    fun set(context: Context, id: String): Style {
        val style = Style.fromId(id)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_STYLE, style.id).apply()
        return style
    }

    fun accent(context: Context): Int = when (current(context)) {
        Style.CLASSIC -> Color.parseColor("#0A84FF")
        Style.SPATIAL -> Color.parseColor("#7CC4FA")
        Style.MIDNIGHT -> Color.parseColor("#4D9CFF")
    }

    fun pageBackground(context: Context): Int = when (current(context)) {
        Style.CLASSIC -> Color.rgb(10, 10, 12)
        Style.SPATIAL -> Color.rgb(9, 14, 24)
        Style.MIDNIGHT -> Color.rgb(5, 9, 20)
    }

    fun surface(context: Context, focused: Boolean = false): GradientDrawable {
        val style = current(context)
        val density = context.resources.displayMetrics.density
        val fill = when (style) {
            Style.CLASSIC -> if (focused) Color.rgb(48, 48, 52) else Color.rgb(28, 28, 30)
            Style.SPATIAL -> if (focused) Color.argb(59, 255, 255, 255) else Color.argb(38, 255, 255, 255)
            Style.MIDNIGHT -> if (focused) Color.rgb(28, 48, 76) else Color.rgb(17, 27, 45)
        }
        val stroke = when (style) {
            Style.CLASSIC -> if (focused) accent(context) else Color.TRANSPARENT
            Style.SPATIAL -> if (focused) accent(context) else Color.argb(85, 255, 255, 255)
            Style.MIDNIGHT -> if (focused) accent(context) else Color.rgb(38, 58, 84)
        }
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(fill)
            cornerRadius = 24f * density
            setStroke((if (focused) 2f else 1f).times(density).toInt().coerceAtLeast(1), stroke)
        }
    }

    fun wallpaper(context: Context): GradientDrawable {
        val colors = when (current(context)) {
            Style.CLASSIC -> intArrayOf(Color.rgb(6, 11, 25), Color.rgb(14, 27, 61), Color.rgb(4, 6, 12))
            Style.SPATIAL -> intArrayOf(Color.rgb(11, 22, 39), Color.rgb(24, 49, 75), Color.rgb(5, 9, 18))
            Style.MIDNIGHT -> intArrayOf(Color.rgb(5, 10, 24), Color.rgb(13, 30, 58), Color.rgb(3, 6, 14))
        }
        return GradientDrawable(GradientDrawable.Orientation.TL_BR, colors)
    }
}
