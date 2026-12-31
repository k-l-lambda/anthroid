package com.anthroid.askbox

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Process-wide fan-out of freshly polled messages, so an open conversation
 * shows an incoming reply without being reopened. The poller is the only
 * publisher; the conversation view listens for its own thread.
 */
object AskboxEvents {
    private val _messages = MutableSharedFlow<AskboxMessage>(extraBufferCapacity = 64)
    val messages: SharedFlow<AskboxMessage> = _messages.asSharedFlow()

    fun publish(items: List<AskboxMessage>) {
        items.forEach { _messages.tryEmit(it) }
    }
}
