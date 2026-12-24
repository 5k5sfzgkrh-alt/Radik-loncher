package com.lighttv.launcher

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import kotlin.math.max

/**
 * Lightweight, single-overlay browser cursor. A black outer stroke and white
 * inner stroke keep the pointer legible on both bright and dark page content.
 */
internal class RadikBrowserCursorView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {
    enum class Kind { ARROW, HAND, TEXT }

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 3.2f * density
    }
    private var cursorX = 0f
    private var cursorY = 0f
    private var kind = Kind.ARROW
    private var cursorVisible = false

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        setWillNotDraw(false)
    }

    fun moveTo(screenX: Float, screenY: Float, rootScreenX: Int, rootScreenY: Int) {
        cursorX = screenX - rootScreenX
        cursorY = screenY - rootScreenY
        cursorVisible = true
        invalidate()
    }

    fun setKind(value: String?) {
        val next = when (value?.lowercase()) {
            "text", "ibeam", "input" -> Kind.TEXT
            "hand", "link", "button" -> Kind.HAND
            else -> Kind.ARROW
        }
        if (next != kind) {
            kind = next
            invalidate()
        }
    }

    fun hideCursor() {
        cursorVisible = false
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!cursorVisible) return
        val save = canvas.save()
        canvas.translate(cursorX, cursorY)
        when (kind) {
            Kind.ARROW -> drawArrow(canvas)
            Kind.HAND -> drawHand(canvas)
            Kind.TEXT -> drawIBeam(canvas)
        }
        canvas.restoreToCount(save)
    }

    private fun drawPath(canvas: Canvas, path: Path) {
        paint.color = 0xFF000000.toInt()
        paint.strokeWidth = 4.2f * density
        canvas.drawPath(path, paint)
        paint.color = 0xFFFFFFFF.toInt()
        paint.strokeWidth = 1.8f * density
        canvas.drawPath(path, paint)
    }

    private fun drawArrow(canvas: Canvas) {
        val p = Path().apply {
            moveTo(1f * density, 1f * density)
            lineTo(1f * density, 27f * density)
            lineTo(7.5f * density, 20.5f * density)
            lineTo(13f * density, 32f * density)
            lineTo(18f * density, 29.5f * density)
            lineTo(12.5f * density, 18f * density)
            lineTo(22f * density, 18f * density)
            close()
        }
        drawPath(canvas, p)
    }

    private fun drawIBeam(canvas: Canvas) {
        val x = 8f * density
        val top = 1f * density
        val bottom = 27f * density
        val p = Path().apply {
            moveTo(x, top); lineTo(x, bottom)
            moveTo(2f * density, top); lineTo(14f * density, top)
            moveTo(2f * density, bottom); lineTo(14f * density, bottom)
        }
        drawPath(canvas, p)
    }

    private fun drawHand(canvas: Canvas) {
        val d = density
        val p = Path().apply {
            moveTo(8f*d, 27f*d)
            lineTo(4f*d, 17f*d)
            quadTo(2f*d, 12f*d, 6f*d, 11f*d)
            lineTo(9f*d, 16f*d)
            lineTo(9f*d, 3f*d)
            quadTo(9f*d, 0f, 12f*d, 1f*d)
            quadTo(15f*d, 1f*d, 15f*d, 4f*d)
            lineTo(15f*d, 13f*d)
            lineTo(18f*d, 9f*d)
            quadTo(21f*d, 7f, 23f*d, 10f*d)
            lineTo(26f*d, 14f*d)
            lineTo(25f*d, 23f*d)
            quadTo(24f*d, 31f*d, 17f*d, 32f*d)
            lineTo(13f*d, 32f*d)
            close()
        }
        drawPath(canvas, p)
    }
}
