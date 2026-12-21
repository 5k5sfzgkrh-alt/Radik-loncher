package com.lighttv.launcher

import android.view.InputDevice
import android.view.MotionEvent
import android.webkit.WebView
import java.util.Locale
import java.util.WeakHashMap
import kotlin.math.hypot

/**
 * Bridges injected SOURCE_MOUSE button events to DOM activation in Radik-owned
 * WebViews. Some vendor WebView builds accept the hover stream but do not
 * activate HTML controls from injected mouse button events.
 */
internal object RadikWebViewMouseBridge {
    private data class Press(val x: Float, val y: Float)
    private val presses = WeakHashMap<WebView, Press>()

    @Synchronized
    fun dispatch(web: WebView, event: MotionEvent): Boolean {
        if (!event.isFromSource(InputDevice.SOURCE_MOUSE)) return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                presses[web] = Press(event.rawX, event.rawY)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (presses.containsKey(web) && (event.buttonState and MotionEvent.BUTTON_PRIMARY) != 0) {
                    return true
                }
                return false
            }
            MotionEvent.ACTION_UP -> {
                val start = presses.remove(web) ?: return true
                if (hypot(event.rawX - start.x, event.rawY - start.y) > 24f) return true

                val location = IntArray(2)
                web.getLocationOnScreen(location)
                val scale = web.scale.takeIf { it > 0f } ?: web.resources.displayMetrics.density
                val x = ((event.rawX - location[0]) / scale).coerceIn(0f, web.width / scale)
                val y = ((event.rawY - location[1]) / scale).coerceIn(0f, web.height / scale)
                val jsX = String.format(Locale.US, "%.2f", x)
                val jsY = String.format(Locale.US, "%.2f", y)
                web.evaluateJavascript(
                    """(()=>{const hit=document.elementFromPoint($jsX,$jsY);if(!hit)return;const target=hit.closest?.('button,input,select,textarea,a,[role="button"],[onclick]')||hit;if(target!==document.body){target.focus?.({preventScroll:true});target.click?.();}})();""",
                    null
                )
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                presses.remove(web)
                return true
            }
        }
        return false
    }
}
