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
        holder.name.text = app.label
        holder.name.setTextColor(RadikThemeManager.primaryText(holder.itemView.context))
        holder.icon.setImageDrawable(app.icon)
        holder.itemView.background = if (RadikThemeManager.current(holder.itemView.context) == RadikThemeManager.Style.CLASSIC) {
            holder.itemView.context.getDrawable(R.drawable.bg_app_squircle_selector)
        } else RadikThemeManager.surface(holder.itemView.context, holder.itemView.hasFocus())
        holder.itemView.setOnFocusChangeListener { view, focused ->
            val scale = if (focused) view.resources.getFraction(R.fraction.radik_focus_scale, 1, 1) else 1f
            view.animate().scaleX(scale).scaleY(scale).setDuration(120).start()
            if (RadikThemeManager.current(view.context) != RadikThemeManager.Style.CLASSIC) {
                view.background = RadikThemeManager.surface(view.context, focused)
            }
            view.foreground = if (focused) RadikMetroTheme.focusOutline(view.context, accentColorProvider()) else null
            holder.name.setTextColor(
                if (focused) accentColorProvider() else RadikThemeManager.primaryText(view.context)
            )
        }
        holder.itemView.setOnClickListener { onAppClick(app) }
    }

    override fun getItemCount() = items.size

    fun updateList(values: List<AppInfo>) {
        items = values
        notifyDataSetChanged()
    }
}
