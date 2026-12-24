package com.lighttv.launcher

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

class AppAdapter(
    private var items: List<AppInfo>,
    private val onAppClick: (AppInfo) -> Unit,
    private val accentColorProvider: () -> Int = { RadikMetroTheme.blue }
) : RecyclerView.Adapter<AppAdapter.Holder>() {

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val icon: ImageView = view.findViewById(R.id.ivAppIcon)
        val name: TextView = view.findViewById(R.id.tvAppName)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_app_tile, parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val app = items[position]
        holder.name.text = shortDisplayName(app.label, app.packageName)
        holder.name.setTextColor(RadikThemeManager.primaryText(holder.itemView.context))
        holder.icon.setImageDrawable(app.icon)
        holder.itemView.background = RadikThemeManager.surface(holder.itemView.context, holder.itemView.hasFocus())
        holder.itemView.setOnFocusChangeListener { view, focused ->
            val scale = if (focused) 1.07f else 1f
            view.animate().cancel()
            view.animate().scaleX(scale).scaleY(scale).setDuration(120).start()
            view.background = RadikThemeManager.surface(view.context, focused)
            view.foreground = if (focused) RadikMetroTheme.focusOutline(view.context, accentColorProvider()) else null
            holder.name.setTextColor(if (focused) accentColorProvider() else RadikThemeManager.primaryText(view.context))
        }
        holder.itemView.setOnClickListener { onAppClick(app) }
    }

    private fun shortDisplayName(label: String, packageName: String): String {
        val key = (label + " " + packageName).lowercase()
        return when {
            "trace" in key || "трассиров" in key -> "Трассировка"
            "bluetooth" in key -> "Bluetooth"
            "wifi" in key || "wi-fi" in key -> "Wi-Fi"
            "settings" in key || "настройк" in key -> "Настройки"
            "file" in key || "проводник" in key -> "Файлы"
            label.length > 18 -> label.take(17).trimEnd() + "…"
            else -> label
        }
    }

    override fun getItemCount() = items.size

    fun updateList(values: List<AppInfo>) {
        items = values
        notifyDataSetChanged()
    }
}