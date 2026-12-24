package com.lighttv.launcher

/**
 * In-process, token-protected bridge between the TV terminal Activity and Safari remote.
 * It mirrors terminal input/output. Commands are executed by a separate foreground service;
 * ROOT selection and dangerous-command confirmation remain in TerminalActivity.
 */
object RadikTerminalBridge {
    @Volatile var inputText: String = ""
        private set
    @Volatile var outputText: String = ""
        private set
    @Volatile var outputRevision: Long = 0L
        private set
    @Volatile var outputSessionId: Long = 0L
        private set

    @Synchronized fun clearOutputSession() {
        outputSessionId += 1L
        outputText = ""
        outputRevision += 1L
        outputListener?.invoke("")
    }
    @Volatile var active: Boolean = false
        private set
    @Volatile private var remoteInputListener: ((String, Boolean) -> Unit)? = null
    @Volatile private var outputListener: ((String) -> Unit)? = null

    fun attach(listener: (String, Boolean) -> Unit) {
        remoteInputListener = listener
        active = true
    }

    fun detach() {
        active = false
        remoteInputListener = null
    }

    fun attachOutput(listener: (String) -> Unit) {
        outputListener = listener
    }

    fun detachOutput() {
        outputListener = null
    }

    fun updateInputFromTv(value: String) {
        inputText = value.take(4096)
    }

    fun updateOutputFromTv(value: String) {
        val next = value.takeLast(80000)
        if (next != outputText) {
            outputText = next
            outputRevision += 1L
            outputListener?.invoke(next)
        }
    }

    fun receiveRemoteInput(value: String, submit: Boolean): Boolean {
        inputText = value.take(4096)
        val listener = remoteInputListener
        if (listener != null) listener(inputText, submit)
        return listener != null && active
    }
}
