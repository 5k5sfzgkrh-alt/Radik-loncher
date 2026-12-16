package com.lighttv.launcher

data class RadikNativeFileItem(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val sizeOrCount: Long,
    val modifiedAtSeconds: Long
) {
    val isHidden: Boolean get() = name.startsWith(".")
}
