package com.lighttv.launcher

/**
 * In-process, token-protected bridge between the TV terminal Activity and Safari remote.
 * It mirrors text only; commands still execute inside TerminalActivity with its existing
 * ROOT toggle and dangerous-command confirmation.
 */
object RadikTerminalBridge {
    @Volatile var inputText: String = ""
        private set
    @Volatile var outputText: String = ""
        private set
    @Volatile var active: Boolean = false
        private set
    @Volatile private var remoteInputListener: ((String, Boolean) -> Unit)? = null

    fun attach(listener: (String, Boolean) -> Unit) {
        remoteInputListener = listener
        active = true
    }

    fun detach() {
        active = false
        remoteInputListener = null
    }

    fun updateInputFromTv(value: String) {
        inputText = value.take(4096)
    }

    fun updateOutputFromTv(value: String) {
        outputText = value.takeLast(80000)
    }

    fun receiveRemoteInput(value: String, submit: Boolean): Boolean {
        inputText = value.take(4096)
        val listener = remoteInputListener
        if (listener != null) listener(inputText, submit)
        return listener != null && active
    }
}
