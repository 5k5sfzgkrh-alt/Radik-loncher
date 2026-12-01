package com.lighttv.launcher

import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.EditorInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Invisible Radik input method with direct editor text and clear operations.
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

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        activeService = this
    }

    override fun onFinishInput() {
        if (activeService === this) activeService = null
        super.onFinishInput()
    }

    override fun onDestroy() {
        if (activeService === this) activeService = null
        super.onDestroy()
    }

    companion object {
        @Volatile private var activeService: RadiqKeyboardService? = null


        /** Clear the currently focused editor through its real InputConnection. */
        fun clearRemoteText(): Boolean {
            val service = activeService ?: return false
            val cleared = AtomicBoolean(false)
            val completed = CountDownLatch(1)
            if (!service.mainHandler.post {
                try {
                    val connection = service.currentInputConnection
                    if (connection != null) {
                        // Select-all is an editor action, not a synthetic Ctrl+A key chord.
                        val selected = connection.performContextMenuAction(android.R.id.selectAll)
                        val committed = if (selected) {
                            connection.commitText("", 1)
                        } else {
                            connection.deleteSurroundingText(10000, 10000)
                        }
                        cleared.set(committed)
                    }
                } catch (_: Exception) {
                    cleared.set(false)
                } finally {
                    completed.countDown()
                }
            }) return false
            return try {
                completed.await(2, TimeUnit.SECONDS) && cleared.get()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
        }

        /** Replace the complete focused editor value and restore the iPhone caret/selection. */
        fun replaceRemoteText(text: String, selectionStart: Int, selectionEnd: Int): Boolean {
            if (text.length > 512) return false
            val service = activeService ?: return false
            val applied = AtomicBoolean(false)
            val completed = CountDownLatch(1)
            if (!service.mainHandler.post {
                try {
                    val connection = service.currentInputConnection
                    if (connection != null) {
                        val extracted = connection.getExtractedText(ExtractedTextRequest(), 0)
                        val selected = if (extracted?.text != null) {
                            connection.setSelection(0, extracted.text.length)
                        } else {
                            connection.performContextMenuAction(android.R.id.selectAll)
                        }
                        if (selected && connection.commitText(text, 1)) {
                            val start = selectionStart.coerceIn(0, text.length)
                            val end = selectionEnd.coerceIn(start, text.length)
                            applied.set(connection.setSelection(start, end))
                        }
                    }
                } catch (_: Exception) {
                    applied.set(false)
                } finally {
                    completed.countDown()
                }
            }) return false
            return try {
                completed.await(2, TimeUnit.SECONDS) && applied.get()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
        }

        /** Deliver iPhone text to the currently focused Android editor on the main thread. */
        fun submitRemoteText(text: String): Boolean {
            if (text.isEmpty() || text.length > 80) return false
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
