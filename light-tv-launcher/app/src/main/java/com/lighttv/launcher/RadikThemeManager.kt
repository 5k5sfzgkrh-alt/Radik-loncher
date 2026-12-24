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
        LUNA("luna", "Luna"), DUSK("dusk", "Dusk"), FOREST("forest", "Forest"),
        OCEAN("ocean", "Ocean"), NIGHT("night", "Night sky"), SAKURA("sakura", "Sakura"),
        GRAPHITE("graphite", "Graphite"),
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
    fun primaryText(context: Context): Int = when {
        current(context) == Style.CUSTOM -> customColor(context, "custom_text", "#F5F7FA")
        isLunaPalette(current(context)) -> Color.parseColor("#F3F5F9")
        else -> Color.WHITE
    }
    /** High-contrast weather tint: keeps each theme's accent hue but lifts it toward white. */
    fun weatherText(context: Context): Int {
        val accent = accent(context)
        val mix = 0.62f
        val red = (Color.red(accent) * (1f - mix) + 255f * mix).toInt()
        val green = (Color.green(accent) * (1f - mix) + 255f * mix).toInt()
        val blue = (Color.blue(accent) * (1f - mix) + 255f * mix).toInt()
        return Color.rgb(red, green, blue)
    }

    fun secondaryText(context: Context): Int = when {
        current(context) == Style.CUSTOM -> customColor(context, "custom_muted", "#AAB8C9")
        isLunaPalette(current(context)) -> Color.parseColor("#A9B1C1")
        else -> Color.argb(190, 235, 242, 255)
    }

    fun isLunaPalette(style: Style = Style.CLASSIC): Boolean = style in setOf(
        Style.LUNA, Style.DUSK, Style.FOREST, Style.OCEAN, Style.NIGHT, Style.SAKURA, Style.GRAPHITE
    )
    fun accent(context: Context): Int = when (current(context)) {
        Style.CLASSIC -> Color.parseColor("#0A84FF")
        Style.SPATIAL -> Color.parseColor("#7CC4FA")
        Style.MIDNIGHT -> Color.parseColor("#4D9CFF")
        Style.LUNA -> Color.parseColor("#8AA4FF")
        Style.DUSK -> Color.parseColor("#FFAB80")
        Style.FOREST -> Color.parseColor("#7EE0A4")
        Style.OCEAN -> Color.parseColor("#6CCBFF")
        Style.NIGHT -> Color.parseColor("#C4B5FF")
        Style.SAKURA -> Color.parseColor("#FFA6C9")
        Style.GRAPHITE -> Color.parseColor("#E6E8EE")
        Style.CUSTOM -> customColor(context, "custom_focus", "#7CC4FA")
    }
    private fun paletteSurface(context: Context, high: Boolean = false, focused: Boolean = false): Int {
        val hex = when (current(context)) {
            Style.LUNA -> if (focused) "#2E3748" else if (high) "#1F2530" else "#151922"
            Style.DUSK -> if (focused) "#45303E" else if (high) "#2E1F2B" else "#211620"
            Style.FOREST -> if (focused) "#2A3D31" else if (high) "#1B2820" else "#121C16"
            Style.OCEAN -> if (focused) "#243A52" else if (high) "#172536" else "#0F1A28"
            Style.NIGHT -> if (focused) "#272B40" else if (high) "#191C2A" else "#10121C"
            Style.SAKURA -> if (focused) "#4D2C45" else if (high) "#331E2E" else "#24141F"
            Style.GRAPHITE -> if (focused) "#2A2A30" else if (high) "#18181C" else "#0E0E11"
            else -> "#151922"
        }
        return Color.parseColor(hex)
    }
    fun pageBackground(context: Context): Int = when (current(context)) {
        Style.CLASSIC -> Color.rgb(10, 10, 12)
        Style.SPATIAL -> Color.rgb(9, 14, 24)
        Style.MIDNIGHT -> Color.rgb(5, 9, 20)
        Style.LUNA -> Color.parseColor("#0B0D12")
        Style.DUSK -> Color.parseColor("#130B10")
        Style.FOREST -> Color.parseColor("#09120D")
        Style.OCEAN -> Color.parseColor("#07101A")
        Style.NIGHT -> Color.parseColor("#06070E")
        Style.SAKURA -> Color.parseColor("#150A14")
        Style.GRAPHITE -> Color.BLACK
        Style.CUSTOM -> customColor(context, "custom_bg", "#0B0F18")
    }

    fun surface(context: Context, focused: Boolean = false): GradientDrawable {
        val style = current(context)
        val density = context.resources.displayMetrics.density
        val fill = when {
            style == Style.CLASSIC -> if (focused) Color.rgb(48, 48, 52) else Color.rgb(28, 28, 30)
            style == Style.SPATIAL -> if (focused) Color.argb(59, 255, 255, 255) else Color.argb(38, 255, 255, 255)
            style == Style.MIDNIGHT -> if (focused) Color.rgb(28, 48, 76) else Color.rgb(17, 27, 45)
            style == Style.CUSTOM -> customColor(context, "custom_card", "#1B2737")
            isLunaPalette(style) -> paletteSurface(context, focused = focused)
            else -> Color.rgb(28, 28, 30)
        }
        val stroke = when {
            style == Style.CLASSIC -> if (focused) accent(context) else Color.TRANSPARENT
            style == Style.SPATIAL -> if (focused) accent(context) else Color.argb(85, 255, 255, 255)
            style == Style.MIDNIGHT -> if (focused) accent(context) else Color.rgb(38, 58, 84)
            style == Style.CUSTOM -> if (focused) accent(context) else customColor(context, "custom_line", "#40516A")
            isLunaPalette(style) -> if (focused) accent(context) else Color.argb(34, 255, 255, 255)
            else -> Color.TRANSPARENT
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
            val style = current(context)
            setColor(if (style == Style.CUSTOM) customColor(context, "custom_button", "#202E40")
                else if (isLunaPalette(style)) paletteSurface(context, high = true) else Color.rgb(32, 46, 64))
            cornerRadius = 24f * density
            setStroke((if (focused) 2f else 1f).times(density).toInt().coerceAtLeast(1),
                if (focused) accent(context) else if (style == Style.CUSTOM) customColor(context, "custom_line", "#40516A")
                else Color.argb(34, 255, 255, 255))
        }
    }
    fun wallpaper(context: Context): GradientDrawable {
        val style = current(context)
        val colors = when {
            style == Style.CLASSIC -> intArrayOf(Color.rgb(6, 11, 25), Color.rgb(14, 27, 61), Color.rgb(4, 6, 12))
            style == Style.SPATIAL -> intArrayOf(Color.rgb(11, 22, 39), Color.rgb(24, 49, 75), Color.rgb(5, 9, 18))
            style == Style.MIDNIGHT -> intArrayOf(Color.rgb(5, 10, 24), Color.rgb(13, 30, 58), Color.rgb(3, 6, 14))
            style == Style.CUSTOM -> intArrayOf(pageBackground(context), customColor(context, "custom_card", "#1B2737"), pageBackground(context))
            isLunaPalette(style) -> intArrayOf(pageBackground(context), paletteSurface(context, high = true), pageBackground(context))
            else -> intArrayOf(pageBackground(context), pageBackground(context), pageBackground(context))
        }
        return GradientDrawable(GradientDrawable.Orientation.TL_BR, colors)
    }
}
