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
        holder.icon.setImageDrawable(app.icon)
        holder.itemView.setOnFocusChangeListener { view, focused ->
            val scale = if (focused) 1.06f else 1f
            view.animate().scaleX(scale).scaleY(scale).setDuration(120).start()
            view.foreground = if (focused) RadikMetroTheme.focusOutline(view.context, accentColorProvider()) else null
            holder.name.setTextColor(
                if (focused) accentColorProvider() else android.graphics.Color.WHITE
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
