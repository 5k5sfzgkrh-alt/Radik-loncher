package com.lighttv.launcher

import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import java.text.DateFormat
import java.util.Date
import java.util.Locale

class RadikNativeFilesAdapter(
    private val onClick: (RadikNativeFileItem) -> Unit,
    private val onLongClick: (RadikNativeFileItem) -> Unit
) : ListAdapter<RadikNativeFileItem, RadikNativeFilesAdapter.FileHolder>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        FileHolder(LayoutInflater.from(parent.context).inflate(R.layout.item_radik_native_file, parent, false))

    override fun onBindViewHolder(holder: FileHolder, position: Int) = holder.bind(getItem(position))

    inner class FileHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val icon: TextView = itemView.findViewById(R.id.fileIcon)
        private val name: TextView = itemView.findViewById(R.id.fileName)
        private val meta: TextView = itemView.findViewById(R.id.fileMeta)

        fun bind(item: RadikNativeFileItem) {
            icon.text = when {
                item.isDirectory -> "📁"
                item.name.endsWith(".apk", true) -> "▣"
                item.name.matches(Regex(".*\\.(mp4|mkv|avi|mov|webm)$", RegexOption.IGNORE_CASE)) -> "▶"
                item.name.matches(Regex(".*\\.(mp3|wav|flac|m4a|ogg)$", RegexOption.IGNORE_CASE)) -> "♫"
                item.name.matches(Regex(".*\\.(jpg|jpeg|png|gif|webp|heic)$", RegexOption.IGNORE_CASE)) -> "▧"
                item.name.matches(Regex(".*\\.(zip|rar|7z|tar|gz)$", RegexOption.IGNORE_CASE)) -> "▤"
                item.name.matches(Regex(".*\\.(txt|json|xml|log|md|ini|cfg)$", RegexOption.IGNORE_CASE)) -> "≡"
                else -> "•"
            }
            icon.setTextColor(if (item.isDirectory) Color.rgb(0, 122, 255) else Color.rgb(110, 115, 125))
            name.text = item.name
            name.isSingleLine = true
            name.ellipsize = android.text.TextUtils.TruncateAt.END
            val detail = if (item.isDirectory) "${item.sizeOrCount} элементов" else formatSize(item.sizeOrCount)
            val date = if (item.modifiedAtSeconds > 0) {
                DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                    .format(Date(item.modifiedAtSeconds * 1000))
            } else "Дата неизвестна"
            meta.text = "$detail  ·  $date"
            itemView.setOnClickListener { onClick(item) }
            itemView.setOnLongClickListener { onLongClick(item); true }
            itemView.setOnKeyListener { _, keyCode, event ->
                if (event.action == android.view.KeyEvent.ACTION_UP &&
                    (keyCode == android.view.KeyEvent.KEYCODE_MENU || keyCode == android.view.KeyEvent.KEYCODE_INFO)) {
                    onLongClick(item)
                    true
                } else false
            }
            itemView.isFocusable = true
            itemView.isClickable = true
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<RadikNativeFileItem>() {
            override fun areItemsTheSame(old: RadikNativeFileItem, new: RadikNativeFileItem) = old.path == new.path
            override fun areContentsTheSame(old: RadikNativeFileItem, new: RadikNativeFileItem) = old == new
        }
        private fun formatSize(bytes: Long): String = when {
            bytes < 1024 -> "$bytes Б"
            bytes < 1024L * 1024 -> String.format(Locale.getDefault(), "%.1f КБ", bytes / 1024.0)
            bytes < 1024L * 1024 * 1024 -> String.format(Locale.getDefault(), "%.1f МБ", bytes / (1024.0 * 1024))
            else -> String.format(Locale.getDefault(), "%.2f ГБ", bytes / (1024.0 * 1024 * 1024))
        }
    }
}
