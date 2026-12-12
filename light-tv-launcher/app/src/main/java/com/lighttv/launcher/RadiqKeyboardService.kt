package com.lighttv.launcher

import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.view.View
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Invisible Radiq input method.
 * Android keeps this IME bound to the focused editor, but its input view is never shown.
 * Text entered on the paired iPhone is committed through the active InputConnection.
 */
class RadiqKeyboardService : InputMethodService() {
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onCreate() {
        super.onCreate()
        activeService = this
    }

    override fun onEvaluateInputViewShown(): Boolean {
        super.onEvaluateInputViewShown()
        return false
    }

    override fun onCreateInputView(): View =
        View(this).apply {
            visibility = View.GONE
            layoutParams = android.view.ViewGroup.LayoutParams(0, 0)
        }

    override fun onCreateCandidatesView(): View? = null

    override fun onDestroy() {
        if (activeService === this) activeService = null
        super.onDestroy()
    }

    companion object {
        @Volatile private var activeService: RadiqKeyboardService? = null

        /** Replace the current composing text while the iPhone remote field is edited. */
        fun updateRemoteText(text: String): Boolean {
            if (text.length > 512) return false
            val service = activeService ?: return false
            val delivered = AtomicBoolean(false)
            val completed = CountDownLatch(1)
            if (!service.mainHandler.post {
                try {
                    val connection = service.currentInputConnection
                    delivered.set(connection?.setComposingText(text, 1) == true)
                } catch (_: Exception) {
                    delivered.set(false)
                } finally {
                    completed.countDown()
                }
            }) return false
            return try {
                completed.await(2, TimeUnit.SECONDS) && delivered.get()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
        }

        /** Commit the composing text entered from the iPhone. */
        fun finishRemoteText(): Boolean {
            val service = activeService ?: return false
            val delivered = AtomicBoolean(false)
            val completed = CountDownLatch(1)
            if (!service.mainHandler.post {
                try {
                    delivered.set(service.currentInputConnection?.finishComposingText() == true)
                } catch (_: Exception) {
                    delivered.set(false)
                } finally {
                    completed.countDown()
                }
            }) return false
            return try {
                completed.await(2, TimeUnit.SECONDS) && delivered.get()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
        }

        /** Deliver iPhone text to the currently focused Android editor on the main thread. */
        fun submitRemoteText(text: String): Boolean {
            if (text.isEmpty() || text.length > 512) return false
            val service = activeService ?: return false
            val delivered = AtomicBoolean(false)
            val completed = CountDownLatch(1)

            if (!service.mainHandler.post {
                try {
                    val connection = service.currentInputConnection
                    delivered.set(connection?.commitText(text, 1) == true)
                } catch (_: Exception) {
                    delivered.set(false)
                } finally {
                    completed.countDown()
                }
            }) return false

            return try {
                completed.await(2, TimeUnit.SECONDS) && delivered.get()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
        }
    }
}
