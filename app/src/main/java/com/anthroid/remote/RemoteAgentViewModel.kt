package com.anthroid.remote

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.anthroid.askbox.AskboxClient
import com.anthroid.askbox.AskboxEvents
import com.anthroid.askbox.AskboxHistory
import com.anthroid.askbox.AskboxMessage
import com.anthroid.claude.Message
import com.anthroid.claude.MessageRole
import com.anthroid.gateway.GatewayForegroundService
import com.anthroid.gateway.GatewayManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers

/**
 * ViewModel for Remote Agent View.
 *
 * Manages state for two modes:
 * - OpenClaw: subscribes to gateway events filtered by sessionKey, sends via chat.inject
 * - SSH+tmux: periodic tmux capture-pane, sends via tmux send-keys
 */
class RemoteAgentViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        private const val TAG = "RemoteAgentVM"
        private const val TMUX_SYNC_INTERVAL_MS = 3000L
    }

    // Dedicated scope for teardown work that must outlive viewModelScope
    private val teardownScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO
    )
    private var disconnected = false

    // Shared state
    private val _connectionStatus = MutableStateFlow("connecting...")
    val connectionStatus: StateFlow<String> = _connectionStatus.asStateFlow()

    // OpenClaw mode: structured messages
    private val _messages = MutableStateFlow<List<Message>>(emptyList())
    val messages: StateFlow<List<Message>> = _messages.asStateFlow()

    // SSH+tmux mode: raw terminal content
    private val _terminalContent = MutableStateFlow("")
    val terminalContent: StateFlow<String> = _terminalContent.asStateFlow()

    // Sync status indicators (tmux mode)
    private val _isSyncing = MutableStateFlow(false)
    val isSyncing: StateFlow<Boolean> = _isSyncing.asStateFlow()
    private val _isSending = MutableStateFlow(false)
    val isSending: StateFlow<Boolean> = _isSending.asStateFlow()

    private var mode: RemoteSessionInfo.Source? = null
    private var targetSessionKey: String? = null
    private var tmuxHostname: String? = null
    private var tmuxSessionName: String? = null
    private var tmuxColumns: Int = 0
    private var tmuxSyncJob: Job? = null
    private var connectionWatchJob: Job? = null

    private val sshClient = SshTmuxClient()

    // Track injected messages to suppress the gateway echo.
    // chat.inject stores the message as assistant content and the gateway
    // immediately broadcasts it back as a final chat event. We skip the
    // first matching echo received within ECHO_SUPPRESS_MS of injection.
    private val pendingEchoes = mutableMapOf<String, Long>()
    private val ECHO_SUPPRESS_MS = 5_000L

    // Dedup: same message can arrive via both `agent.lifecycle.end` AND `chat.final`
    // events on the same connection. Track recently delivered (role, content) pairs
    // and discard within DEDUP_WINDOW_MS.
    private val recentDelivered = mutableMapOf<String, Long>()
    private val DEDUP_WINDOW_MS = 8_000L

    /** Evict stale entries from both maps to prevent unbounded growth. */
    private fun evictStaleMaps(now: Long) {
        pendingEchoes.entries.removeIf { now - it.value > ECHO_SUPPRESS_MS }
        recentDelivered.entries.removeIf { now - it.value > DEDUP_WINDOW_MS }
    }

    // ── OpenClaw Mode ──────────────────────────────────────────────

    fun connectToOpenClawSession(sessionKey: String) {
        mode = RemoteSessionInfo.Source.OPENCLAW
        targetSessionKey = sessionKey

        val service = GatewayForegroundService.instance
        if (service == null) {
            _connectionStatus.value = "error: gateway service unavailable"
            return
        }

        var historyLoaded = false

        // Watch for manager (re)creation — re-register callback on every new instance
        connectionWatchJob?.cancel()
        connectionWatchJob = viewModelScope.launch {
            service.gatewayManagerFlow.filterNotNull().collectLatest { manager ->
                Log.i(TAG, "Manager (re)attached for session $sessionKey")
                try {
                    // Collect remote session events from the SharedFlow
                    val eventJob = viewModelScope.launch {
                        manager.remoteSessionEventFlow.collect { evt ->
                            val eventSessionKey = evt.sessionKey
                            val role = evt.role
                            val content = evt.content
                            if (eventSessionKey == sessionKey) {
                                val now = System.currentTimeMillis()
                                evictStaleMaps(now)
                                val sentAt = pendingEchoes[content]
                                val isEcho = sentAt != null && (now - sentAt) < ECHO_SUPPRESS_MS
                                val dedupKey = "$role:$content"
                                val lastSeen = recentDelivered[dedupKey]
                                val isDuplicate = lastSeen != null && (now - lastSeen) < DEDUP_WINDOW_MS
                                when {
                                    isEcho -> {
                                        pendingEchoes.remove(content)
                                        Log.d(TAG, "Suppressed echo: '${content.take(30)}'")
                                    }
                                    isDuplicate -> {
                                        Log.d(TAG, "Suppressed duplicate: '${content.take(30)}'")
                                    }
                                    else -> {
                                        recentDelivered[dedupKey] = now
                                        when (role) {
                                            "streaming" -> appendStreamingDelta(content)
                                            "user" -> appendMessage(MessageRole.USER, content)
                                            else -> {
                                                // Final assistant message: replace any in-progress streaming message
                                                finalizeStreamingMessage(content)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Load history once on first connection
                    if (!historyLoaded && manager.isConnected.value) {
                        historyLoaded = true
                        loadHistory(manager, sessionKey)
                    }

                    // Watch connection state of this manager instance
                    try {
                        manager.isConnected.collectLatest { connected ->
                            _connectionStatus.value = if (connected) "connected" else "reconnecting..."
                            // Load history after first reconnect if not yet loaded
                            if (connected && !historyLoaded) {
                                historyLoaded = true
                                loadHistory(manager, sessionKey)
                            }
                        }
                    } finally {
                        eventJob.cancel()
                        Log.d(TAG, "Cancelled event collection for superseded manager")
                    }
                } catch (e: CancellationException) {
                    throw e  // propagate cancellation normally
                } catch (e: Exception) {
                    Log.w(TAG, "Error in manager reattach block: ${e.message}")
                }
            }
        }

        Log.i(TAG, "Watching manager flow for session: $sessionKey")
    }

    private fun loadHistory(manager: com.anthroid.gateway.GatewayManager, sessionKey: String) {
        viewModelScope.launch {
            try {
                val items = withContext(Dispatchers.IO) {
                    manager.loadSessionHistory(sessionKey, limit = 40)
                }
                if (items.isNotEmpty() && _messages.value.isEmpty()) {
                    val messages = items.map { (role, text, ts) ->
                        Message(
                            role = if (role == "user") MessageRole.USER else MessageRole.ASSISTANT,
                            content = text,
                            timestamp = if (ts > 0L) ts else System.currentTimeMillis(),
                        )
                    }
                    _messages.value = messages
                    Log.i(TAG, "Loaded ${messages.size} history messages for $sessionKey")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to load history: ${e.message}")
            }
        }
    }

    // ── SSH+tmux Mode ──────────────────────────────────────────────

    fun connectToTmuxSession(hostname: String, sessionName: String, columns: Int = 0) {
        mode = RemoteSessionInfo.Source.SSH_TMUX
        tmuxHostname = hostname
        tmuxSessionName = sessionName

        _connectionStatus.value = "connecting..."

        // Cancel any previous sync job before starting a new one
        tmuxSyncJob?.cancel()
        tmuxColumns = columns
        tmuxSyncJob = viewModelScope.launch {
            var firstSync = true
            while (isActive) {
                try {
                    _isSyncing.value = true
                    // Atomic resize-capture-restore: resize only lasts for the capture moment
                    val content = sshClient.capturePaneContent(hostname, sessionName, columns = tmuxColumns)
                    _isSyncing.value = false
                    _terminalContent.value = content
                    if (firstSync) {
                        _connectionStatus.value = "connected"
                        firstSync = false
                    }
                } catch (e: Exception) {
                    _isSyncing.value = false
                    Log.w(TAG, "tmux sync failed: ${e.message}")
                    _connectionStatus.value = "error: ${e.message?.take(50)}"
                }
                delay(TMUX_SYNC_INTERVAL_MS)
            }
        }

        Log.i(TAG, "Started tmux sync: $hostname:$sessionName")
    }

    // ── Message Sending ────────────────────────────────────────────

    fun sendMessage(text: String) {
        Log.i(TAG, "sendMessage: mode=$mode, text='${text.take(30)}'")
        when (mode) {
            RemoteSessionInfo.Source.OPENCLAW -> sendOpenClawMessage(text)
            RemoteSessionInfo.Source.SSH_TMUX -> sendTmuxMessage(text)
            RemoteSessionInfo.Source.ASKBOX -> sendAskboxMessage(text)
            null -> Log.w(TAG, "sendMessage: no mode set")
        }
    }

    // ── askbox Mode ────────────────────────────────────────────────

    private var askboxThreadId: String? = null
    private var askboxEventsJob: Job? = null
    /** Local bubble id -> server seq, for messages sent while this thread is open. */
    private val askboxSeqByLocalId = mutableMapOf<String, Long>()

    /**
     * Re-read the agent's cursor and flip our unread bubbles to read. Called
     * whenever the agent posts in this thread: a reply means it drained the
     * thread, so the phone's own messages before it are read even though the
     * thread is still on screen (the cursor is only otherwise fetched on open).
     */
    private suspend fun refreshAskboxReadState(threadId: String) {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(getApplication())
        val url = prefs.getString(GatewayForegroundService.PREF_ASKBOX_URL, null)?.trim()
        val token = prefs.getString(GatewayForegroundService.PREF_ASKBOX_DEVICE_TOKEN, null)?.trim()
        if (url.isNullOrEmpty() || token.isNullOrEmpty()) return
        val agentReadSeq = runCatching { AskboxClient.create(getApplication(), url, token).threadInfo(threadId) }
            .getOrNull()?.optLong("agentReadSeq", 0L) ?: return
        if (agentReadSeq <= 0) return
        val history = AskboxHistory(getApplication())
        try {
            history.markAgentRead(threadId, agentReadSeq)
            val readIds = history.messages(threadId).filter { it.readByAgent }.map { it.id }.toSet()
            _messages.value = _messages.value.map { message ->
                if (message.delivery != com.anthroid.askbox.DeliveryState.UNREAD) return@map message
                val seq = askboxSeqByLocalId[message.id]
                val read = (seq != null && seq <= agentReadSeq) || message.id in readIds
                if (read) message.copy(delivery = com.anthroid.askbox.DeliveryState.READ) else message
            }
        } finally {
            history.close()
        }
    }

    /**
     * Render one askbox thread from the phone's own history. The server is only a
     * transport, so the conversation is available offline and survives a restart
     * as long as the local copy does.
     */
    fun connectToAskboxThread(threadId: String) {
        mode = RemoteSessionInfo.Source.ASKBOX
        targetSessionKey = threadId
        askboxThreadId = threadId
        GatewayForegroundService.askboxFocusedThread = threadId

        viewModelScope.launch {
            // The stored copy can be stale: ask the server where the agent's read
            // cursor is, so opening the thread shows each message's real state.
            var agentReadSeq = 0L
            val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(getApplication())
            val url = prefs.getString(GatewayForegroundService.PREF_ASKBOX_URL, null)?.trim()
            val token = prefs.getString(GatewayForegroundService.PREF_ASKBOX_DEVICE_TOKEN, null)?.trim()
            if (!url.isNullOrEmpty() && !token.isNullOrEmpty()) {
                runCatching { AskboxClient.create(getApplication(), url, token).threadInfo(threadId) }
                    .getOrNull()
                    ?.let { agentReadSeq = it.optLong("agentReadSeq", 0L) }
            }
            val history = AskboxHistory(getApplication())
            try {
                history.markAgentRead(threadId, agentReadSeq)
                val messages = history.messages(threadId)
                messages.forEach { message ->
                    val role = if (message.role == AskboxMessage.ROLE_DEVICE) MessageRole.USER else MessageRole.ASSISTANT
                    // Only our own messages carry a receipt: sending -> unread -> read.
                    val delivery = if (message.role == AskboxMessage.ROLE_DEVICE) {
                        if (message.readByAgent || message.seq <= agentReadSeq) {
                            com.anthroid.askbox.DeliveryState.READ
                        } else {
                            com.anthroid.askbox.DeliveryState.UNREAD
                        }
                    } else null
                    appendMessage(
                        role,
                        message.body,
                        delivery,
                        id = message.id,
                        timestamp = message.createdAtMs.takeIf { it > 0 } ?: System.currentTimeMillis(),
                    )
                }
                messages.lastOrNull()?.let { history.markRead(threadId, it.seq) }
                _connectionStatus.value = if (messages.isEmpty()) "connected · no messages yet" else "connected"
                // Opening a conversation that holds a failed send clears the
                // connection-failed reminder in the status bar.
                if (_messages.value.any { it.delivery == com.anthroid.askbox.DeliveryState.FAILED }) {
                    GatewayForegroundService.instance?.clearAskboxConnectionFailure()
                }
                // Live: a reply that arrives while this thread is open is appended
                // straight away instead of waiting for the thread to be reopened.
                askboxEventsJob?.cancel()
                askboxEventsJob = viewModelScope.launch {
                    AskboxEvents.messages.collect { incoming ->
                        if (incoming.sessionId != threadId ||
                            incoming.role != AskboxMessage.ROLE_AGENT) return@collect
                        if (_messages.value.none { it.id == incoming.id }) {
                            appendMessage(
                                MessageRole.ASSISTANT,
                                incoming.body,
                                id = incoming.id,
                                timestamp = incoming.createdAtMs.takeIf { it > 0 } ?: System.currentTimeMillis(),
                            )
                        }
                        val store = AskboxHistory(getApplication())
                        try {
                            store.markRead(threadId, incoming.seq)
                        } finally {
                            store.close()
                        }
                        // A reply means the agent has drained the thread: our own
                        // bubbles above it are read now, not still unread.
                        refreshAskboxReadState(threadId)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "askbox history load failed: ${e.message}")
                _connectionStatus.value = "error: ${e.message}"
            } finally {
                history.close()
            }
        }
    }

    /**
     * Post a message into the thread. It is shown immediately — that is the
     * "sending" state — and only an acknowledged row is written to history, so a
     * message can never look received when the server never accepted it.
     */
    private val _askboxQuestion = MutableSharedFlow<AskboxMessage>(extraBufferCapacity = 4)
    /** A question bubble was tapped: the fragment opens the dialog. */
    val askboxQuestion: SharedFlow<AskboxMessage> = _askboxQuestion.asSharedFlow()

    /** Tap on an agent bubble: open it if it is a question still awaiting an answer. */
    fun onAssistantMessageClick(messageId: String) {
        val history = AskboxHistory(getApplication())
        val message = try { history.messageById(messageId) } finally { history.close() }
        if (message != null && message.isQuestion && message.awaitsAnswer()) {
            _askboxQuestion.tryEmit(message)
        }
    }

    /** Answer an askbox question; the server closes it and appends the reply. */
    fun submitAskboxAnswer(question: AskboxMessage, answersJson: String) {
        val parsed = com.anthroid.askbox.AskboxAnswer.fromDialog(question, answersJson) ?: return
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(getApplication())
        val url = prefs.getString(GatewayForegroundService.PREF_ASKBOX_URL, null)?.trim()
        val token = prefs.getString(GatewayForegroundService.PREF_ASKBOX_DEVICE_TOKEN, null)?.trim()
        if (url.isNullOrEmpty() || token.isNullOrEmpty()) return
        viewModelScope.launch {
            runCatching {
                AskboxClient.create(getApplication(), url, token)
                    .answer(question.id, parsed.first, parsed.second)
            }.onSuccess { Log.i(TAG, "Answered askbox question ${question.id}") }
                .onFailure { Log.w(TAG, "askbox answer failed: ${it.message}") }
        }
    }

    /** Tap on a failed bubble: resend the same message under the same id. */
    fun retryFailed(messageId: String) {
        val message = _messages.value.firstOrNull { it.id == messageId } ?: return
        if (message.delivery != com.anthroid.askbox.DeliveryState.FAILED) return
        sendAskboxMessage(message.content, existingId = messageId)
    }

    private fun sendAskboxMessage(text: String, existingId: String? = null) {
        val threadId = askboxThreadId ?: return
        val outgoing = if (existingId != null) {
            updateDelivery(existingId, com.anthroid.askbox.DeliveryState.SENDING)
            _messages.value.firstOrNull { it.id == existingId } ?: return
        } else {
            appendMessage(MessageRole.USER, text, com.anthroid.askbox.DeliveryState.SENDING)
        }
        _isSending.value = true
        viewModelScope.launch {
            try {
                val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(getApplication())
                val url = prefs.getString(GatewayForegroundService.PREF_ASKBOX_URL, null)?.trim()
                val token = prefs.getString(GatewayForegroundService.PREF_ASKBOX_DEVICE_TOKEN, null)?.trim()
                if (url.isNullOrEmpty() || token.isNullOrEmpty()) {
                    throw IllegalStateException("askbox is not configured")
                }
                val client = AskboxClient.create(getApplication(), url, token)
                val sent = client.send(threadId, text, java.util.UUID.randomUUID().toString())
                val history = AskboxHistory(getApplication())
                try {
                    history.insertAll(listOf(sent))
                    history.markRead(threadId, sent.seq)
                } finally {
                    history.close()
                }
                askboxSeqByLocalId[outgoing.id] = sent.seq
                updateDelivery(outgoing.id, com.anthroid.askbox.DeliveryState.UNREAD)
                Log.i(TAG, "askbox send accepted: seq=${sent.seq}")
            } catch (e: Exception) {
                Log.w(TAG, "askbox send failed: ${e.message}")
                updateDelivery(outgoing.id, com.anthroid.askbox.DeliveryState.FAILED)
                GatewayForegroundService.instance?.reportAskboxConnectionFailure(e.message ?: "send failed")
            } finally {
                _isSending.value = false
            }
        }
    }

    private fun sendOpenClawMessage(text: String) {
        val sessionKey = targetSessionKey ?: return

        // Add to local message list immediately
        appendMessage(MessageRole.USER, text)
        // Register echo suppression before the inject so the gateway's
        // immediate broadcast is caught even if it arrives before inject returns
        pendingEchoes[text] = System.currentTimeMillis()

        viewModelScope.launch {
            try {
                val manager = GatewayForegroundService.instance?.gatewayManager
                manager?.sendChatMessage(sessionKey, text)
                Log.d(TAG, "Sent user message to $sessionKey: ${text.take(50)}")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to inject message: ${e.message}")
                pendingEchoes.remove(text)
                appendMessage(MessageRole.SYSTEM, "Failed to send: ${e.message}")
            }
        }
    }

    private fun sendTmuxMessage(text: String) {
        val hostname = tmuxHostname
        val sessionName = tmuxSessionName
        if (hostname == null || sessionName == null) {
            Log.w(TAG, "sendTmuxMessage: hostname=$hostname sessionName=$sessionName — aborting")
            return
        }

        Log.i(TAG, "sendTmuxMessage: sending to $hostname:$sessionName")
        viewModelScope.launch {
            try {
                _isSending.value = true
                sshClient.sendKeys(hostname, sessionName, text)
                _isSending.value = false
                Log.d(TAG, "Sent keys to $hostname:$sessionName: ${text.take(50)}")
            } catch (e: Exception) {
                _isSending.value = false
                Log.w(TAG, "Failed to send keys: ${e.message}")
                _connectionStatus.value = "error: send failed"
            }
        }
    }

    // ── Helpers ─────────────────────────────────────────────────────

    private fun appendMessage(
        role: MessageRole,
        content: String,
        delivery: com.anthroid.askbox.DeliveryState? = null,
        id: String = java.util.UUID.randomUUID().toString(),
        timestamp: Long = System.currentTimeMillis(),
    ): Message {
        val message = Message(id = id, role = role, content = content, delivery = delivery, timestamp = timestamp)
        _messages.value = _messages.value + message
        return message
    }

    /** Flip a sent message's tick once the server acknowledges it (or does not). */
    private fun updateDelivery(messageId: String, state: com.anthroid.askbox.DeliveryState) {
        _messages.value = _messages.value.map {
            if (it.id == messageId) it.copy(delivery = state) else it
        }
    }

    /** Append a streaming delta to the last ASSISTANT message (or create one if none exists). */
    private fun appendStreamingDelta(delta: String) {
        val msgs = _messages.value
        val last = msgs.lastOrNull()
        if (last != null && last.role == MessageRole.ASSISTANT && last.isStreaming) {
            // Append delta to in-progress streaming message
            _messages.value = msgs.dropLast(1) + last.copy(content = last.content + delta)
        } else {
            // Create new streaming message
            _messages.value = msgs + Message(
                role = MessageRole.ASSISTANT,
                content = delta,
                isStreaming = true,
            )
        }
    }

    /** Replace in-progress streaming message with clean final content, or append if none. */
    private fun finalizeStreamingMessage(content: String) {
        val msgs = _messages.value
        val last = msgs.lastOrNull()
        if (last != null && last.role == MessageRole.ASSISTANT && last.isStreaming) {
            // Replace streaming placeholder with final clean message
            _messages.value = msgs.dropLast(1) + last.copy(content = content, isStreaming = false)
        } else {
            appendMessage(MessageRole.ASSISTANT, content)
        }
    }

    fun disconnect() {
        if (disconnected) return
        disconnected = true

        val syncJob = tmuxSyncJob
        val watchJob = connectionWatchJob
        tmuxSyncJob = null
        connectionWatchJob = null

        _connectionStatus.value = "disconnected"

        // No tmux cleanup needed — atomic resize-capture-restore ensures
        // the window is always restored within each sync cycle
        teardownScope.launch {
            syncJob?.cancelAndJoin()
            watchJob?.cancelAndJoin()
            Log.i(TAG, "Disconnected")
        }
    }

    override fun onCleared() {
        disconnect()
        // Don't cancel teardownScope here — let the resize command finish.
        // The scope uses SupervisorJob so it won't leak; the SSH command
        // has a 10s timeout and will complete on its own.
        super.onCleared()
    }
}
