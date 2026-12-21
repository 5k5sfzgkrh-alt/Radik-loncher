package com.lighttv.launcher

import android.app.Activity
import android.content.Context
import android.view.PointerIcon
import android.view.View
import android.view.ViewGroup

/** Applies Android's native arrow pointer to Radik-owned views. */
internal object RadikSystemPointer {
    fun apply(activity: Activity) {
        val arrow = PointerIcon.getSystemIcon(activity, PointerIcon.TYPE_ARROW)
        applyTree(activity.window.decorView, arrow)
    }

    fun apply(view: View, context: Context) {
        val arrow = PointerIcon.getSystemIcon(context, PointerIcon.TYPE_ARROW)
        applyTree(view, arrow)
    }

    private fun applyTree(view: View, arrow: PointerIcon) {
        view.pointerIcon = arrow
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                applyTree(view.getChildAt(index), arrow)
            }
        }
    }
}
