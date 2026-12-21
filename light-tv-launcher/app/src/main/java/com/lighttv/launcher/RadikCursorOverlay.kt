package com.lighttv.launcher

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import kotlin.math.max
import kotlin.math.min

/**
 * Visible touchpad pointer for TV firmware that does not render injected mouse cursors.
 * Mouse clicks and scrolls remain real SOURCE_MOUSE events from RootMouseInjector.
 */
internal class RadikCursorOverlay(context: Context) {
    private val appContext = context.applicationContext
    private val windowManager = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val density = appContext.resources.displayMetrics.density
    private val cursorSize = (42f * density).toInt().coerceAtLeast(32)
    private val cursorView = CursorView(appContext)
    private val handler = Handler(Looper.getMainLooper())
    private var attached = false
    private val hideTask = Runnable { hideInternal() }
    private val params = WindowManager.LayoutParams(
        cursorSize, cursorSize,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        title = "Radik touchpad pointer"
    }

    fun showAt(x: Int, y: Int) {
        if (!Settings.canDrawOverlays(appContext)) return
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        params.x = max(0, min(metrics.widthPixels - cursorSize, x))
        params.y = max(0, min(metrics.heightPixels - cursorSize, y))
        if (!attached) {
            try {
                windowManager.addView(cursorView, params)
                attached = true
            } catch (_: RuntimeException) {
                return
            }
        } else {
            try {
                windowManager.updateViewLayout(cursorView, params)
            } catch (_: RuntimeException) {
                attached = false
                return
            }
        }
        cursorView.alpha = 1f
        handler.removeCallbacks(hideTask)
        handler.postDelayed(hideTask, 12_000L)
    }

    fun clickPulse() {
        if (!attached) return
        cursorView.animate().cancel()
        cursorView.scaleX = 1f
        cursorView.scaleY = 1f
        cursorView.animate().scaleX(1.22f).scaleY(1.22f).setDuration(90)
            .withEndAction {
                cursorView.animate().scaleX(1f).scaleY(1f).setDuration(110).start()
            }.start()
    }

    fun hide() {
        handler.removeCallbacks(hideTask)
        hideInternal()
    }

    private fun hideInternal() {
        if (!attached) return
        try { windowManager.removeView(cursorView) } catch (_: RuntimeException) { }
        attached = false
    }

    private inner class CursorView(context: Context) : View(context) {
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF111827.toInt()
            style = Paint.Style.FILL
        }
        private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF55B8FF.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 2.2f * density
            strokeJoin = Paint.Join.ROUND
        }
        private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x77000000.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 5f * density
            strokeJoin = Paint.Join.ROUND
        }
        private val arrow = Path().apply {
            val d = density
            moveTo(2f * d, 2f * d)
            lineTo(2f * d, 29f * d)
            lineTo(9f * d, 22f * d)
            lineTo(14f * d, 33f * d)
            lineTo(19f * d, 31f * d)
            lineTo(14f * d, 20f * d)
            lineTo(25f * d, 20f * d)
            close()
        }

        init {
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            isClickable = false
            isFocusable = false
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.save()
            canvas.translate(1.2f * density, 1.6f * density)
            canvas.drawPath(arrow, shadow)
            canvas.restore()
            canvas.drawPath(arrow, fill)
            canvas.drawPath(arrow, edge)
        }
    }
}
