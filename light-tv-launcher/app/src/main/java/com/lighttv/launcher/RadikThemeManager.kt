package com.lighttv.launcher

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import org.json.JSONObject

/** Shared, lightweight visual theme for every Radik screen. */
object RadikThemeManager {
    const val PREFS = "radik_visual_preferences"
    const val KEY_STYLE = "visual_style"

    enum class Style(val id: String, val title: String) {
        CLASSIC("classic", "Классический"),
        SPATIAL("spatial", "Spatial Glass"),
        MIDNIGHT("midnight", "Midnight Blue"),
        CUSTOM("custom", "Моя тема");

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

    private fun customColor(context: Context, key: String, fallback: String): Int {
        val value = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(key, fallback)
        return try { Color.parseColor(value) } catch (_: Exception) { Color.parseColor(fallback) }
    }

    fun customColors(context: Context): JSONObject {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return JSONObject().put("bg", p.getString("custom_bg", "#0B0F18"))
            .put("side", p.getString("custom_side", "#141D2B"))
            .put("card", p.getString("custom_card", "#1B2737"))
            .put("button", p.getString("custom_button", "#202E40"))
            .put("focus", p.getString("custom_focus", "#7CC4FA"))
            .put("text", p.getString("custom_text", "#F5F7FA"))
            .put("muted", p.getString("custom_muted", "#AAB8C9"))
            .put("line", p.getString("custom_line", "#40516A"))
    }

    fun saveCustom(context: Context, colors: JSONObject) {
        val keys = listOf("bg", "side", "card", "button", "focus", "text", "muted", "line")
        val editor = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        keys.forEach { key ->
            val value = colors.getString(key).uppercase()
            require(value.matches(Regex("#[0-9A-F]{6}"))) { "Некорректный цвет $key" }
            editor.putString("custom_$key", value)
        }
        editor.putString(KEY_STYLE, Style.CUSTOM.id).apply()
    }
    fun primaryText(context: Context): Int = if (current(context) == Style.CUSTOM) customColor(context, "custom_text", "#F5F7FA") else Color.WHITE
    fun secondaryText(context: Context): Int = if (current(context) == Style.CUSTOM) customColor(context, "custom_muted", "#AAB8C9") else Color.argb(190, 235, 242, 255)
    fun accent(context: Context): Int = when (current(context)) {
        Style.CLASSIC -> Color.parseColor("#0A84FF")
        Style.SPATIAL -> Color.parseColor("#7CC4FA")
        Style.MIDNIGHT -> Color.parseColor("#4D9CFF")
        Style.CUSTOM -> customColor(context, "custom_focus", "#7CC4FA")
    }

    fun pageBackground(context: Context): Int = when (current(context)) {
        Style.CLASSIC -> Color.rgb(10, 10, 12)
        Style.SPATIAL -> Color.rgb(9, 14, 24)
        Style.MIDNIGHT -> Color.rgb(5, 9, 20)
        Style.CUSTOM -> customColor(context, "custom_bg", "#0B0F18")
    }

    fun surface(context: Context, focused: Boolean = false): GradientDrawable {
        val style = current(context)
        val density = context.resources.displayMetrics.density
        val fill = when (style) {
            Style.CLASSIC -> if (focused) Color.rgb(48, 48, 52) else Color.rgb(28, 28, 30)
            Style.SPATIAL -> if (focused) Color.argb(59, 255, 255, 255) else Color.argb(38, 255, 255, 255)
            Style.MIDNIGHT -> if (focused) Color.rgb(28, 48, 76) else Color.rgb(17, 27, 45)
            Style.CUSTOM -> customColor(context, "custom_card", "#1B2737")
        }
        val stroke = when (style) {
            Style.CLASSIC -> if (focused) accent(context) else Color.TRANSPARENT
            Style.SPATIAL -> if (focused) accent(context) else Color.argb(85, 255, 255, 255)
            Style.MIDNIGHT -> if (focused) accent(context) else Color.rgb(38, 58, 84)
            Style.CUSTOM -> if (focused) accent(context) else customColor(context, "custom_line", "#40516A")
        }
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(fill)
            cornerRadius = 24f * density
            setStroke((if (focused) 2f else 1f).times(density).toInt().coerceAtLeast(1), stroke)
        }
    }

    fun buttonSurface(context: Context, focused: Boolean = false): GradientDrawable {
        val density = context.resources.displayMetrics.density
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(customColor(context, "custom_button", "#202E40"))
            cornerRadius = 24f * density
            setStroke((if (focused) 2f else 1f).times(density).toInt().coerceAtLeast(1),
                if (focused) accent(context) else customColor(context, "custom_line", "#40516A"))
        }
    }
    fun wallpaper(context: Context): GradientDrawable {
        val colors = when (current(context)) {
            Style.CLASSIC -> intArrayOf(Color.rgb(6, 11, 25), Color.rgb(14, 27, 61), Color.rgb(4, 6, 12))
            Style.SPATIAL -> intArrayOf(Color.rgb(11, 22, 39), Color.rgb(24, 49, 75), Color.rgb(5, 9, 18))
            Style.MIDNIGHT -> intArrayOf(Color.rgb(5, 10, 24), Color.rgb(13, 30, 58), Color.rgb(3, 6, 14))
            Style.CUSTOM -> intArrayOf(pageBackground(context), customColor(context, "custom_card", "#1B2737"), pageBackground(context))
        }
        return GradientDrawable(GradientDrawable.Orientation.TL_BR, colors)
    }
}
