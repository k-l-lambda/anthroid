package com.anthroid.claude

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.anthroid.BuildConfig
import com.anthroid.R
import com.anthroid.accessibility.ScreenAutomationOverlay
import com.anthroid.app.TermuxService
import com.anthroid.gateway.GatewayForegroundService
import com.anthroid.gateway.GatewayNotificationHelper
import com.anthroid.main.MainPagerActivity
import com.anthroid.mcp.McpServer
import com.anthroid.remote.RemoteSessionInfo
import com.anthroid.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_SERVICE
import java.io.File
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Data class for pending ask_user_question tool call.
 */
data class PendingQuestion(
    val toolId: String,
    val toolName: String,
    val questionsJson: String
)

/**
 * ViewModel for Claude chat interface.
 * Manages chat state and communication with ClaudeCliClient or ClaudeApiClient.
 */
class ClaudeViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        private const val TAG = "ClaudeViewModel"
        private const val DIRECT_NOTIFICATION_ID = 49999
    }

    private val cliClient = ClaudeCliClient(application)
    private val apiClient = ClaudeApiClient(application)
    private val openclawClient = OpenClawLocalClient(application)
    private val androidTools = AndroidTools(application)
    private val conversationManager = ConversationManager(application)
    // Gateway is managed by GatewayForegroundService for background connectivity
    val gatewayManager get() = GatewayForegroundService.instance?.gatewayManager

    // Chat messages
    private val _messages = MutableStateFlow<List<Message>>(emptyList())
    val messages: StateFlow<List<Message>> = _messages.asStateFlow()

    // Current streaming content (for assistant's response)
    private val _currentResponse = MutableStateFlow("")
    val currentResponse: StateFlow<String> = _currentResponse.asStateFlow()

    // Processing state
    private val _isProcessing = MutableStateFlow(false)
    val isProcessing: StateFlow<Boolean> = _isProcessing.asStateFlow()

    // Error state
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    // Claude CLI installation state (true if CLI or API is available)
    private val _isClaudeInstalled = MutableStateFlow(false)
    val isClaudeInstalled: StateFlow<Boolean> = _isClaudeInstalled.asStateFlow()

    // Pending images for next message
    private val _pendingImages = MutableStateFlow<List<MessageImage>>(emptyList())
    val pendingImages: StateFlow<List<MessageImage>> = _pendingImages.asStateFlow()

    // Pending question for ask_user_question tool
    private val _pendingQuestion = MutableStateFlow<PendingQuestion?>(null)
    val pendingQuestion: StateFlow<PendingQuestion?> = _pendingQuestion.asStateFlow()

    // Current tool being executed (for overlay display)
    private val _currentTool = MutableStateFlow<String?>(null)
    val currentTool: StateFlow<String?> = _currentTool.asStateFlow()

    // Slash command events (consumed by Fragment)
    sealed class SlashCommandEvent {
        data class ListRemotes(val hostname: String?) : SlashCommandEvent()
        data class ConnectRemote(val session: RemoteSessionInfo) : SlashCommandEvent()
        /** `/askbox`: show the watches and their agents. */
        object AskboxWatches : SlashCommandEvent()
    }
    private val _slashCommandEvent = MutableSharedFlow<SlashCommandEvent>(extraBufferCapacity = 1)
    val slashCommandEvent: SharedFlow<SlashCommandEvent> = _slashCommandEvent.asSharedFlow()

    // Agent mode selection
    private enum class AgentMode { CLI, API, OPENCLAW }
    private var agentMode = AgentMode.API

    // Pending contexts to prepend to next message (used for OPENCLAW/CLI mode remote result injection).
    // Queue so multiple remote session closes don't overwrite each other.
    private val pendingContextQueue = ArrayDeque<String>()

    // Current session job
    private var sessionJob: Job? = null

    // Current streaming message ID
    private var streamingMessageId: String? = null

    // Throttle streaming updates to reduce UI lag
    private var lastStreamingUpdateTime = 0L
    private var pendingStreamingContent = ""
    private val STREAMING_UPDATE_INTERVAL_MS = 100L  // Min interval between UI updates
    private val STREAMING_CHAR_THRESHOLD = 80        // Force update after this many new chars

    // Thinking state tracking
    private var pendingThinkingContent = StringBuilder()
    private var thinkingStartTime = 0L

    // Track last user message for gateway session sync
    private var lastUserMessageContent = ""

    init {
        checkClaudeInstallation()

        // Set up MCP server callback to handle tool completion events
        McpServer.onToolComplete = onToolComplete@{ toolName, isError, result ->
            Log.d(TAG, "MCP onToolComplete: tool=$toolName, isError=$isError, resultLen=${result.length}")
            // Skip callbacks for unknown tools (e.g. "exec" which is handled by pi-embedded-runner,
            // not AndroidTools). The ToolResult event will handle these instead.
            if (result.startsWith("Unknown tool:")) return@onToolComplete
            viewModelScope.launch {
                if (isError) {
                    // Update the most recent tool message with this name to show error
                    _messages.value = _messages.value.map { msg ->
                        if (msg.role == MessageRole.TOOL &&
                            msg.toolName?.contains(toolName) == true &&
                            !msg.isError) {
                            Log.d(TAG, "Setting isError=true for tool message: ${msg.id}")
                            msg.copy(isStreaming = false, isError = true, toolOutput = result)
                        } else {
                            msg
                        }
                    }
                } else {
                    // Mark tool as complete (success) and store result
                    // Note: Check toolOutput is null instead of isStreaming, because TextDelta
                    // may have already set isStreaming=false before this callback fires
                    _messages.value = _messages.value.map { msg ->
                        if (msg.role == MessageRole.TOOL &&
                            msg.toolName?.contains(toolName) == true &&
                            msg.toolOutput == null) {
                            Log.d(TAG, "Storing toolOutput for ${msg.toolName}, resultLen=${result.length}")
                            msg.copy(isStreaming = false, toolOutput = result)
                        } else {
                            msg
                        }
                    }
                }
                // Clear current tool after MCP completion
                _currentTool.value = null
            }
        }

        // Auto wake lock: acquire when processing starts, release when processing ends
        viewModelScope.launch {
            _isProcessing.collect { isProcessing ->
                if (isProcessing) {
                    acquireWakeLock()
                } else {
                    releaseWakeLock()
                }
            }
        }
    }

    /**
     * Configure API client with credentials.
     * Uses BuildConfig values as defaults for baseUrl and model.
     */
    fun configureApi(apiKey: String, baseUrl: String = BuildConfig.CLAUDE_API_BASE_URL, model: String = BuildConfig.CLAUDE_API_MODEL) {
        apiClient.configure(apiKey, baseUrl, model)
        openclawClient.configure(apiKey, baseUrl, model)
        checkClaudeInstallation()
    }

    /**
     * Check if Claude CLI is installed or API is configured.
     * Respects user's claude_mode preference setting.
     */
    fun checkClaudeInstallation() {
        // Update agent files from APK assets if app version changed
        openclawClient.updateAgentIfNeeded()

        val cliAvailable = cliClient.isClaudeInstalled()
        val apiConfigured = apiClient.isConfigured()
        val openclawAvailable = openclawClient.isAgentInstalled()

        // Read user preference for claude mode
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(getApplication())
        val claudeMode = prefs.getString("claude_mode", "cli") ?: "cli"

        agentMode = when (claudeMode) {
            "api" -> AgentMode.API
            // When user explicitly selects openclaw, stay in OPENCLAW mode even if
            // agent is not yet installed — ensureDependencies() will auto-install
            // on first message. Falling back to API silently is misleading.
            "openclaw" -> AgentMode.OPENCLAW
            // Default to CLI
            else -> if (cliAvailable) AgentMode.CLI else AgentMode.API
        }

        _isClaudeInstalled.value = when (claudeMode) {
            "api" -> apiConfigured
            // OpenClaw can auto-install dependencies on first message, so treat
            // it as available even if node_modules is not yet present.
            "openclaw" -> true
            // Default (cli)
            else -> cliAvailable
        }

        Log.i(TAG, "Claude CLI: $cliAvailable, API: $apiConfigured, OpenClaw: $openclawAvailable, mode: $claudeMode, agentMode: $agentMode")

        // Auto-connect to gateway via ForegroundService if configured
        val gatewayHost = prefs.getString("gateway_host", null)?.trim()
        val gatewayPort = prefs.getString("gateway_port", "40445")?.trim()?.toIntOrNull() ?: 40445
        val gatewayToken = prefs.getString("gateway_token", null)?.trim()
        val gatewayEnabled = prefs.getBoolean("gateway_enabled", false)
        val gatewayUseTls = prefs.getBoolean("gateway_use_tls", true)
        if (gatewayEnabled && !gatewayHost.isNullOrBlank() && !GatewayForegroundService.isRunning()) {
            Log.i(TAG, "Starting gateway service: $gatewayHost:$gatewayPort (tls=$gatewayUseTls)")
            GatewayForegroundService.start(getApplication(), gatewayHost, gatewayPort, gatewayToken, gatewayUseTls)
        } else if (!GatewayForegroundService.isRunning() &&
            prefs.getBoolean(GatewayForegroundService.PREF_ASKBOX_ENABLED, false)) {
            // askbox alone (gateway disabled): start the poller service, otherwise
            // nothing drains the queue until the next adb broadcast.
            Log.i(TAG, "Starting askbox polling service")
            GatewayForegroundService.startAskbox(getApplication())
        }
    }

    /**
     * Add an image to pending images.
     */
    fun addPendingImage(uri: Uri) {
        val mimeType = ImageUtils.getMimeType(getApplication(), uri)
        val image = MessageImage(uri = uri, mimeType = mimeType)
        _pendingImages.value = _pendingImages.value + image
        Log.d(TAG, "Added pending image: $uri, total: ${_pendingImages.value.size}")
    }

    /**
     * Remove a pending image by ID.
     */
    fun removePendingImage(imageId: String) {
        _pendingImages.value = _pendingImages.value.filter { it.id != imageId }
        Log.d(TAG, "Removed pending image: $imageId, remaining: ${_pendingImages.value.size}")
    }

    /**
     * Clear all pending images.
     */
    fun clearPendingImages() {
        _pendingImages.value = emptyList()
    }

    /**
     * Send user's answers to pending question back to Claude.
     */
    fun sendQuestionAnswer(answersJson: String) {
        val pending = _pendingQuestion.value ?: return
        _pendingQuestion.value = null

        Log.i(TAG, "Sending question answers: $answersJson")

        // Format the result as expected by Claude
        // "User has answered your questions: "${q1}"="${a1}", "${q2}"="${a2}"..."
        val resultBuilder = StringBuilder("User has answered your questions: ")
        try {
            val answers = org.json.JSONObject(answersJson)
            val keys = answers.keys()
            var first = true
            while (keys.hasNext()) {
                val key = keys.next()
                val value = answers.getString(key)
                if (!first) resultBuilder.append(", ")
                resultBuilder.append("\"$key\"=\"$value\"")
                first = false
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to format answers", e)
            resultBuilder.append(answersJson)
        }

        val result = resultBuilder.toString()

        // Update tool message to show completed
        _messages.value = _messages.value.map { msg ->
            if (msg.role == MessageRole.TOOL && msg.toolName == pending.toolName && msg.isStreaming) {
                msg.copy(isStreaming = false, content = "📝 Questions answered")
            } else {
                msg
            }
        }

        // Clear current tool
        _currentTool.value = null

        // Send result to Claude
        viewModelScope.launch {
            when (agentMode) {
                AgentMode.CLI -> cliClient.sendToolResponse(pending.toolId, result)
                AgentMode.API -> apiClient.sendToolResult(pending.toolId, pending.toolName, result)
                    .collect { responseEvent -> handleEvent(responseEvent) }
                AgentMode.OPENCLAW -> Log.w(TAG, "sendToolResponse not supported in OpenClaw mode")
            }
        }
    }

    /**
     * Cancel pending question (user dismissed dialog).
     */
    fun cancelQuestion() {
        val pending = _pendingQuestion.value ?: return
        _pendingQuestion.value = null

        Log.i(TAG, "Question cancelled by user")

        // Update tool message to show cancelled
        _messages.value = _messages.value.map { msg ->
            if (msg.role == MessageRole.TOOL && msg.toolName == pending.toolName && msg.isStreaming) {
                msg.copy(isStreaming = false, content = "❌ Question cancelled", isError = true)
            } else {
                msg
            }
        }

        // Clear current tool
        _currentTool.value = null

        // Send cancellation result to Claude
        viewModelScope.launch {
            val result = "User cancelled the question dialog without answering."
            when (agentMode) {
                AgentMode.CLI -> cliClient.sendToolResponse(pending.toolId, result)
                AgentMode.API -> apiClient.sendToolResult(pending.toolId, pending.toolName, result)
                    .collect { responseEvent -> handleEvent(responseEvent) }
                AgentMode.OPENCLAW -> Log.w(TAG, "sendToolResponse not supported in OpenClaw mode")
            }
        }
    }

    /**
     * Send a message to Claude.
     * @param isFromVoice If true, the message was transcribed from voice input via ASR
     */
    fun sendMessage(content: String, isFromVoice: Boolean = false) {
        val images = _pendingImages.value.toList()
        if (content.isBlank() && images.isEmpty()) return

        // Handle slash commands
        val trimmed = content.trim()
        if (trimmed.startsWith("/")) {
            if (handleSlashCommand(trimmed)) return
        }

        Log.i(TAG, "Sending message: ${content.take(50)}... with ${images.size} images (agentMode=$agentMode, isFromVoice=$isFromVoice)")
        lastUserMessageContent = content

        // Add user message with images
        val userMessage = Message(
            role = MessageRole.USER,
            content = content,
            images = images
        )

        // Clear pending images
        _pendingImages.value = emptyList()

        // Add streaming assistant message placeholder
        val assistantMessage = Message(
            role = MessageRole.ASSISTANT,
            content = "",
            isStreaming = true
        )
        streamingMessageId = assistantMessage.id

        _messages.value = _messages.value + userMessage + assistantMessage

        // Start processing
        _isProcessing.value = true
        _currentResponse.value = ""
        _error.value = null

        sessionJob?.cancel()
        sessionJob = viewModelScope.launch {
            try {
                // Prepend any pending remote-agent context(s) for CLI/OPENCLAW modes
                val effectiveContent = if (pendingContextQueue.isNotEmpty() && agentMode != AgentMode.API) {
                    val ctx = pendingContextQueue.joinToString("\n\n")
                    pendingContextQueue.clear()
                    "$ctx\n\n$content"
                } else {
                    content
                }
                // Memory sync: pull memory/ files from gateway before OPENCLAW run
                if (agentMode == AgentMode.OPENCLAW) {
                    Log.i(TAG, "Memory sync: pulling files before OPENCLAW run")
                    pullMemoryFiles()
                    snapshotMemoryFiles()
                    Log.i(TAG, "Memory sync: pull complete, snapshot taken")
                }

                val hasImages = images.isNotEmpty()

                if (hasImages) {
                    // Images can use CLI with stream-json input, OpenClaw, or API mode
                    val imageDataList = images.mapNotNull { image ->
                        val base64 = ImageUtils.processImageForApi(getApplication(), image.uri)
                        if (base64 != null) {
                            // processImageForApi always compresses to JPEG, regardless of input format
                            Pair(base64, "image/jpeg")
                        } else null
                    }

                    when (agentMode) {
                        AgentMode.OPENCLAW -> {
                            // Ensure agent dependencies are installed before first use
                            if (!openclawClient.isAgentInstalled()) {
                                Log.i(TAG, "OpenClaw agent dependencies not ready, installing...")
                                val installed = openclawClient.ensureDependencies()
                                if (!installed) {
                                    _error.value = "Failed to install OpenClaw agent dependencies"
                                    _isProcessing.value = false
                                    _messages.value = _messages.value.filter { it.id != streamingMessageId }
                                    return@launch
                                }
                            }
                            Log.d(TAG, "OpenClaw mode: sending ${imageDataList.size} images")
                            val cliImages = imageDataList.map { (base64, mimeType) ->
                                ClaudeCliClient.ImageData(base64, mimeType)
                            }
                            openclawClient.chat(effectiveContent, cliImages)
                                .collect { event -> handleEvent(event) }
                        }
                        AgentMode.CLI -> {
                            if (cliClient.isClaudeInstalled()) {
                                Log.d(TAG, "CLI mode: sending ${imageDataList.size} images via stream-json")
                                val cliImages = imageDataList.map { (base64, mimeType) ->
                                    ClaudeCliClient.ImageData(base64, mimeType)
                                }
                                cliClient.chatWithImages(effectiveContent, cliImages)
                                    .collect { event -> handleEvent(event) }
                            } else {
                                _error.value = "Claude CLI not available"
                                _isProcessing.value = false
                                _messages.value = _messages.value.filter { it.id != streamingMessageId }
                                return@launch
                            }
                        }
                        AgentMode.API -> {
                            if (apiClient.isConfigured()) {
                                Log.d(TAG, "API mode: sending ${imageDataList.size} images")
                                val apiImages = imageDataList.map { (base64, mimeType) ->
                                    ClaudeApiClient.ImageContent(base64, mimeType)
                                }
                                apiClient.chat(effectiveContent, apiImages)
                                    .collect { event -> handleEvent(event) }
                            } else {
                                _error.value = "API key not configured"
                                _isProcessing.value = false
                                _messages.value = _messages.value.filter { it.id != streamingMessageId }
                                return@launch
                            }
                        }
                    }
                } else {
                    // Text-only messages
                    when (agentMode) {
                        AgentMode.OPENCLAW -> {
                            // Ensure agent dependencies are installed before first use
                            if (!openclawClient.isAgentInstalled()) {
                                Log.i(TAG, "OpenClaw agent dependencies not ready, installing...")
                                val installed = openclawClient.ensureDependencies()
                                if (!installed) {
                                    _error.value = "Failed to install OpenClaw agent dependencies"
                                    _isProcessing.value = false
                                    _messages.value = _messages.value.filter { it.id != streamingMessageId }
                                    return@launch
                                }
                            }
                            openclawClient.chat(effectiveContent)
                                .collect { event -> handleEvent(event) }
                        }
                        AgentMode.CLI -> {
                            cliClient.chatStreaming(effectiveContent, emptyList())
                                .collect { event -> handleEvent(event) }
                        }
                        AgentMode.API -> {
                            apiClient.chat(effectiveContent, emptyList())
                                .collect { event -> handleEvent(event) }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Session error", e)
                _error.value = e.message
                _isProcessing.value = false
            }
        }
    }

    /**
     * Handle events from Claude CLI.
     */
    private fun handleEvent(event: ClaudeEvent) {
        when (event) {
            is ClaudeEvent.MessageStart -> {
                Log.d(TAG, "Message started: ${event.messageId}")
            }

            is ClaudeEvent.ThinkingStart -> {
                Log.d(TAG, "Thinking started")
                thinkingStartTime = System.currentTimeMillis()
                pendingThinkingContent.clear()
                // Update streaming message to show thinking state
                val msgId = streamingMessageId
                if (msgId != null) {
                    _messages.value = _messages.value.map { msg ->
                        if (msg.id == msgId) msg.copy(isThinking = true) else msg
                    }
                }
            }

            is ClaudeEvent.ThinkingDelta -> {
                pendingThinkingContent.append(event.content)
                // Update thinking elapsed time periodically (every 500ms)
                val msgId = streamingMessageId
                val now = System.currentTimeMillis()
                if (msgId != null && now - lastStreamingUpdateTime >= 500) {
                    lastStreamingUpdateTime = now
                    val elapsed = (now - thinkingStartTime) / 1000
                    _messages.value = _messages.value.map { msg ->
                        if (msg.id == msgId) msg.copy(
                            isThinking = true,
                            content = "${elapsed}s"
                        ) else msg
                    }
                }
            }

            is ClaudeEvent.ThinkingEnd -> {
                Log.d(TAG, "Thinking ended, ${pendingThinkingContent.length} chars")
                val msgId = streamingMessageId
                if (msgId != null) {
                    val thinkingText = pendingThinkingContent.toString()
                    _messages.value = _messages.value.map { msg ->
                        if (msg.id == msgId) msg.copy(
                            isThinking = false,
                            thinkingContent = if (thinkingText.isNotEmpty()) thinkingText else null,
                            content = ""
                        ) else msg
                    }
                }
                pendingThinkingContent.clear()
                _currentResponse.value = ""
                pendingStreamingContent = ""
                lastStreamingUpdateTime = 0L
            }

            is ClaudeEvent.Text -> {
                _currentResponse.value = event.content
                updateStreamingMessage(event.content)
            }

            is ClaudeEvent.TextDelta -> {
                // Mark any streaming tool messages as complete (only once)
                // If agent is outputting text, previous tools should have completed
                // Note: Don't set isError=true here - MCP server's onToolComplete will set the correct status
                val hasStreamingTool = _messages.value.any { it.role == MessageRole.TOOL && it.isStreaming }
                if (hasStreamingTool) {
                    _messages.value = _messages.value.map { msg ->
                        if (msg.role == MessageRole.TOOL && msg.isStreaming) {
                            Log.d(TAG, "Marking tool as complete (text started): ${msg.toolName}")
                            msg.copy(isStreaming = false)
                        } else {
                            msg
                        }
                    }
                }

                // If streamingMessageId is null (e.g., after tool use), create new streaming message
                if (streamingMessageId == null) {
                    Log.d(TAG, "Creating new streaming message for post-tool response")
                    val assistantMessage = Message(
                        role = MessageRole.ASSISTANT,
                        content = "",
                        isStreaming = true
                    )
                    streamingMessageId = assistantMessage.id
                    _messages.value = _messages.value + assistantMessage
                    _currentResponse.value = ""
                    pendingStreamingContent = ""
                    lastStreamingUpdateTime = 0L
                }

                // Accumulate content
                _currentResponse.value += event.content
                pendingStreamingContent += event.content

                // Throttle UI updates to reduce lag
                val now = System.currentTimeMillis()
                val timeSinceLastUpdate = now - lastStreamingUpdateTime
                val shouldUpdate = timeSinceLastUpdate >= STREAMING_UPDATE_INTERVAL_MS ||
                                   pendingStreamingContent.length >= STREAMING_CHAR_THRESHOLD ||
                                   lastStreamingUpdateTime == 0L

                if (shouldUpdate) {
                    updateStreamingMessage(_currentResponse.value)
                    lastStreamingUpdateTime = now
                    pendingStreamingContent = ""
                }
            }

            is ClaudeEvent.ToolUse -> {
                Log.i(TAG, "Tool use: ${event.name}")
                handleToolUse(event)
            }

            is ClaudeEvent.ToolResult -> {
                // Tool result from non-MCP tools (WebFetch, Bash, etc.)
                // Update the tool message with matching toolUseId
                Log.d(TAG, "ToolResult: id=${event.toolUseId}, isError=${event.isError}, len=${event.content.length}")
                var matched = false
                _messages.value = _messages.value.map { msg ->
                    if (msg.role == MessageRole.TOOL &&
                        msg.toolOutput == null &&
                        msg.toolUseId == event.toolUseId) {
                        Log.d(TAG, "Updating tool message ${msg.toolName} with result (matched by toolUseId)")
                        matched = true
                        msg.copy(
                            isStreaming = false,
                            isError = event.isError,
                            toolOutput = event.content,
                            // Use inputHint to fill in the actual input (e.g. the command run)
                            toolInput = if (!event.inputHint.isNullOrEmpty() && (msg.toolInput.isNullOrEmpty() || msg.toolInput == "{}")) event.inputHint else msg.toolInput
                        )
                    } else {
                        msg
                    }
                }
                // Fallback: find most recent non-MCP tool without output
                if (!matched) {
                    _messages.value = _messages.value.mapIndexed { index, msg ->
                        if (!matched &&
                            msg.role == MessageRole.TOOL &&
                            msg.toolOutput == null &&
                            !msg.toolName.orEmpty().startsWith("mcp__")) {
                            Log.d(TAG, "Updating non-MCP tool ${msg.toolName} with result (fallback)")
                            matched = true
                            msg.copy(
                                isStreaming = false,
                                isError = event.isError,
                                toolOutput = event.content,
                                toolInput = if (!event.inputHint.isNullOrEmpty() && (msg.toolInput.isNullOrEmpty() || msg.toolInput == "{}")) event.inputHint else msg.toolInput
                            )
                        } else {
                            msg
                        }
                    }
                }
            }

            is ClaudeEvent.MessageEnd -> {
                // Flush any pending streaming content before finalizing
                if (pendingStreamingContent.isNotEmpty()) {
                    updateStreamingMessage(_currentResponse.value)
                    pendingStreamingContent = ""
                }

                // Check if current streaming message has content
                val msgId = streamingMessageId
                val currentMsg = if (msgId != null) _messages.value.find { it.id == msgId } else null
                if (currentMsg != null && currentMsg.content.isEmpty()) {
                    // Remove empty streaming message (happens during tool use)
                    Log.d(TAG, "MessageEnd: removing empty streaming message")
                    removeStreamingMessage()
                } else {
                    // Finalize the streaming message with content
                    // NOTE: Don't set isProcessing=false here - the session might continue
                    // with more tool calls or messages. Only SessionEnded should stop processing.
                    Log.d(TAG, "MessageEnd: finalizing message with content")
                    finalizeStreamingMessage()
                }
            }

            is ClaudeEvent.Error -> {
                Log.e(TAG, "Claude error: ${event.message}")
                _error.value = event.message
                // Show error in chat UI instead of removing message
                showErrorMessage(event.message)
            }

            is ClaudeEvent.SessionEnded -> {
                Log.i(TAG, "Session ended with code: ${event.exitCode}")
                _isProcessing.value = false

                // Collect assistant response content
                val assistantContent = _currentResponse.value.ifEmpty {
                    _messages.value.lastOrNull { it.role == MessageRole.ASSISTANT && !it.isStreaming }?.content ?: ""
                }

                // Notify user if app is backgrounded
                if (!ScreenAutomationOverlay.isAppInForeground && assistantContent.isNotEmpty()) {
                    showDirectResponseNotification(assistantContent)
                }

                // Do NOT sync local conversations to the gateway.
                // CLI/API/OPENCLAW modes all run locally; syncing to gateway would
                // inject local messages into the shared openclaw channel (wrong).
                // Remote interactions go through RemoteAgentViewModel.sendChatMessage().

                // Memory sync: push changed memory/ files to gateway
                if (agentMode == AgentMode.OPENCLAW) {
                    viewModelScope.launch { pushChangedMemoryFiles() }
                }
            }
        }
    }

    /**
     * Update the streaming message content.
     */
    private fun updateStreamingMessage(content: String) {
        val msgId = streamingMessageId
        if (msgId == null) {
            Log.w(TAG, "updateStreamingMessage: streamingMessageId is null!")
            return
        }
        Log.d(TAG, "updateStreamingMessage: msgId=${msgId.take(8)}, contentLen=${content.length}")
        val oldList = _messages.value
        val newList = oldList.map { msg ->
            if (msg.id == msgId) {
                Log.d(TAG, "updateStreamingMessage: found msg, updating")
                msg.copy(content = content)
            } else {
                msg
            }
        }
        _messages.value = newList
        Log.d(TAG, "updateStreamingMessage: done, listSize=${newList.size}")
    }

    /**
     * Finalize the streaming message (mark as not streaming).
     */
    private fun finalizeStreamingMessage() {
        val msgId = streamingMessageId ?: return
        _messages.value = _messages.value.map { msg ->
            if (msg.id == msgId) {
                msg.copy(isStreaming = false)
            } else {
                msg
            }
        }
        streamingMessageId = null
        _currentResponse.value = ""
    }

    /**
     * Remove the streaming message (on error).
     */
    private fun removeStreamingMessage() {
        val msgId = streamingMessageId ?: return
        _messages.value = _messages.value.filter { it.id != msgId }
        streamingMessageId = null
        _currentResponse.value = ""
    }

    /**
     * Show error message in chat UI.
     */
    private fun showErrorMessage(errorMessage: String) {
        val msgId = streamingMessageId
        if (msgId != null) {
            // Update existing streaming message to show error
            val oldList = _messages.value
            val newList = oldList.map { msg ->
                if (msg.id == msgId) {
                    msg.copy(content = "Error: $errorMessage", isStreaming = false, isError = true)
                } else {
                    msg
                }
            }
            _messages.value = newList
            streamingMessageId = null
            _currentResponse.value = ""
        } else {
            // Add new error message
            val errorMsg = Message(
                role = MessageRole.ASSISTANT,
                content = "Error: $errorMessage",
                isError = true
            )
            _messages.value = _messages.value + errorMsg
        }
        _isProcessing.value = false
    }

    /**
     * Handle tool use requests from Claude.
     */
    private fun handleToolUse(event: ClaudeEvent.ToolUse) {
        // Add tool message to chat UI
        val toolInputText = try {
            val json = org.json.JSONObject(event.input)
            when (event.name.lowercase()) {
                "bash", "run_termux" -> json.optString("command", event.input)
                "read" -> json.optString("file_path", event.input)
                "write" -> json.optString("file_path", event.input)
                "open_url" -> json.optString("url", event.input)
                "launch_app", "get_app_info" -> json.optString("package", event.input)
                "show_notification" -> json.optString("title", "") + ": " + json.optString("message", event.input)
                "geocode" -> json.optString("address", event.input)
                "reverse_geocode" -> "${json.optDouble("latitude")}, ${json.optDouble("longitude")}"
                "get_location" -> json.optString("provider", "network")
                "query_calendar" -> "next ${json.optInt("days_ahead", 7)} days"
                "add_calendar_event" -> json.optString("title", event.input)
                "query_media" -> json.optString("type", "images")
                "read_terminal" -> "session: " + json.optString("session_id", "current")
                "read_clipboard" -> "read clipboard"
                "write_clipboard" -> json.optString("text", event.input).take(50) + "..."
                else -> event.input
            }
        } catch (e: Exception) {
            event.input
        }

        val toolMessage = Message(
            role = MessageRole.TOOL,
            content = toolInputText,
            toolName = event.name,
            toolInput = toolInputText,
            toolUseId = event.id,  // Store Claude's tool_use ID for matching tool_result
            isStreaming = true
        )
        // Insert tool BEFORE the streaming assistant placeholder so tools appear
        // before the text response in chronological order
        val streamMsgId = streamingMessageId
        if (streamMsgId != null) {
            val msgs = _messages.value.toMutableList()
            val streamIdx = msgs.indexOfFirst { it.id == streamMsgId }
            if (streamIdx >= 0) {
                msgs.add(streamIdx, toolMessage)
                _messages.value = msgs
            } else {
                _messages.value = _messages.value + toolMessage
            }
        } else {
            _messages.value = _messages.value + toolMessage
        }

        // Set current tool for overlay display
        _currentTool.value = event.name

        // Handle ask_user_question tool - requires UI interaction
        if (event.name == "ask_user_question") {
            Log.i(TAG, "ask_user_question tool called - triggering UI")
            try {
                val inputJson = org.json.JSONObject(event.input)
                val questionsArray = inputJson.getJSONArray("questions")
                _pendingQuestion.value = PendingQuestion(
                    toolId = event.id,
                    toolName = event.name,
                    questionsJson = questionsArray.toString()
                )
            } catch (e: Exception) {
                Log.e(TAG, "Failed to parse ask_user_question input", e)
                // Send error result
                viewModelScope.launch {
                    val errorResult = "Error parsing questions: ${e.message}"
                    when (agentMode) {
                        AgentMode.CLI -> cliClient.sendToolResponse(event.id, errorResult)
                        AgentMode.API -> apiClient.sendToolResult(event.id, event.name, errorResult)
                            .collect { responseEvent -> handleEvent(responseEvent) }
                        AgentMode.OPENCLAW -> Log.w(TAG, "sendToolResponse not supported in OpenClaw mode")
                    }
                }
            }
            return
        }

        // MCP tools (mcp__*) are handled by the MCP server via HTTP callback
        // Don't execute them locally - just show streaming state until callback updates it
        if (event.name.startsWith("mcp__")) {
            Log.d(TAG, "MCP tool ${event.name} - waiting for server callback")
            return
        }

        // In CLI/OpenClaw mode, ALL tools are handled externally - don't execute locally!
        // CLI uses mcp-http-bridge.js, OpenClaw uses android-tools-bridge.mjs.
        // Executing here would cause DUPLICATE execution.
        if (agentMode != AgentMode.API) {
            Log.d(TAG, "${agentMode.name} mode: tool '${event.name}' handled externally, skipping local execution")
            return
        }

        viewModelScope.launch {
            // Check if we can execute this tool locally (API mode only)
            val toolName = event.name.lowercase()
            val isLocalTool = toolName in listOf("run_termux", "bash", "read", "write", "read_terminal", "read_clipboard", "write_clipboard") ||
                              androidTools.isAndroidTool(event.name)

            // For unknown tools in API mode, just keep streaming and return
            if (!isLocalTool) {
                Log.d(TAG, "Unknown tool ${event.name} - keeping streaming state")
                return@launch
            }

            val result = when (toolName) {
                "run_termux" -> executeRunTermuxTool(event.input)
                "bash" -> executeBashTool(event.input)
                "read" -> executeReadTool(event.input)
                "write" -> executeWriteTool(event.input)
                "read_terminal" -> executeReadTerminalTool(event.input)
                "read_clipboard" -> executeReadClipboardTool()
                "write_clipboard" -> executeWriteClipboardTool(event.input)
                else -> androidTools.executeTool(event.name, event.input)
            }

            // Update tool message to show completed with result
            _messages.value = _messages.value.map { msg ->
                if (msg.id == toolMessage.id) msg.copy(
                    isStreaming = false,
                    content = "${toolInputText}\n\n📤 Result:\n${result.take(500)}${if (result.length > 500) "..." else ""}",
                    toolOutput = result
                )
                else msg
            }

            // Clear current tool after completion
            _currentTool.value = null

            // Send tool result back to Claude
            when (agentMode) {
                AgentMode.CLI -> cliClient.sendToolResponse(event.id, result)
                AgentMode.API -> apiClient.sendToolResult(event.id, event.name, result)
                    .collect { responseEvent -> handleEvent(responseEvent) }
                AgentMode.OPENCLAW -> {} // Tools handled internally by agent
            }
        }
    }

    /**
     * Execute bash command tool.
     * Uses Termux shell with proper environment.
     */
    private suspend fun executeBashTool(input: String): String {
        return try {
            val command = org.json.JSONObject(input).optString("command", "")
            Log.i(TAG, "Executing bash: $command")

            // Intercept TOOL_CALL broadcasts and execute directly (broadcasts from subprocess dont work)
            if (command.contains("com.anthroid.TOOL_CALL") && command.contains("--es tool")) {
                Log.i(TAG, "Intercepting TOOL_CALL command for direct execution")
                val toolRegex = Regex("""--es tool ["'"]([^"'"]+)["'"]""")
                val inputRegex = Regex("""--es input '(\{.*?\})'""")
                val toolMatch = toolRegex.find(command)
                val inputMatch = inputRegex.find(command)
                val toolName = toolMatch?.groupValues?.getOrNull(1) ?: ""
                val toolInput = inputMatch?.groupValues?.getOrNull(1) ?: "{}"
                Log.i(TAG, "Parsed tool=$toolName, input=$toolInput")
                if (toolName.isNotEmpty()) {
                    val androidTools = AndroidTools(getApplication())
                    val result = androidTools.executeTool(toolName, toolInput)
                    Log.i(TAG, "Direct tool execution result: $result")
                    return result
                }
            }

            // Try Termux terminal bridge first
            if (TerminalCommandBridge.isAvailable()) {
                Log.i(TAG, "Using Termux terminal for bash command")
                val result = TerminalCommandBridge.executeCommand(
                    command = command,
                    timeout = 60000
                )
                // If bridge succeeded, return result
                if (result.success) {
                    return result.toToolResult()
                }
                Log.w(TAG, "Terminal bridge failed: ${result.output}, falling back to direct execution")
            }

            // Fallback to direct execution with Termux shell
            Log.i(TAG, "Using direct execution for bash command")
            val termuxBin = "/data/data/com.anthroid/files/usr/bin"
            val termuxHome = "/data/data/com.anthroid/files/home"
            val termuxLib = "/data/data/com.anthroid/files/usr/lib"
            val termuxPrefix = "/data/data/com.anthroid/files/usr"

            // If command uses /system/bin, don't set LD_LIBRARY_PATH to avoid library conflicts
            val usesSystemBin = command.contains("/system/bin")
            val wrappedCommand = if (usesSystemBin) {
                // For system commands: include /system/bin in PATH, unset LD_LIBRARY_PATH
                "export HOME='$termuxHome' PREFIX='$termuxPrefix' PATH='/system/bin:$termuxBin' LANG='en_US.UTF-8' TERM='xterm-256color' && unset LD_LIBRARY_PATH && $command"
            } else {
                // For termux commands: use termux environment with system bin fallback
                "export HOME='$termuxHome' PREFIX='$termuxPrefix' PATH='$termuxBin:/system/bin' LD_LIBRARY_PATH='$termuxLib' LANG='en_US.UTF-8' TERM='xterm-256color' && $command"
            }

            val process = Runtime.getRuntime().exec(
                arrayOf("$termuxBin/bash", "-c", wrappedCommand),
                null,
                java.io.File(termuxHome)
            )

            val output = process.inputStream.bufferedReader().readText()
            val errorOutput = process.errorStream.bufferedReader().readText()
            val exitCode = process.waitFor()

            Log.i(TAG, "Bash execution completed: exitCode=$exitCode, outputLen=${output.length}, errorLen=${errorOutput.length}")
            if (output.isNotEmpty()) Log.d(TAG, "Output: ${output.take(200)}")
            if (errorOutput.isNotEmpty()) Log.w(TAG, "Error: ${errorOutput.take(200)}")

            if (exitCode == 0) {
                output.ifEmpty { "(no output)" }
            } else {
                "Exit code: $exitCode\n$output$errorOutput"
            }
        } catch (e: Exception) {
            Log.e(TAG, "Bash execution failed", e)
            "Error: ${e.message}"
        }
    }

    /**
     * Execute file read tool.
     */
    private fun executeReadTool(input: String): String {
        return try {
            val path = org.json.JSONObject(input).optString("path", "")
            val file = java.io.File(path)
            if (file.exists() && file.canRead()) {
                file.readText()
            } else {
                "Error: Cannot read file $path"
            }
        } catch (e: Exception) {
            "Error: ${e.message}"
        }
    }

    /**
     * Execute file write tool.
     */
    private fun executeWriteTool(input: String): String {
        return try {
            val json = org.json.JSONObject(input)
            val path = json.optString("path", "")
            val content = json.optString("content", "")
            val file = java.io.File(path)
            file.parentFile?.mkdirs()
            file.writeText(content)
            "File written successfully: $path"
        } catch (e: Exception) {
            "Error: ${e.message}"
        }
    }
    /**
     * Read terminal session text.
     */
    private suspend fun executeReadTerminalTool(input: String): String {
        return try {
            val json = org.json.JSONObject(input)
            val sessionId = if (json.has("session_id")) json.optString("session_id") else null
            val maxLines = json.optInt("max_lines", 0)

            if (!TerminalCommandBridge.isAvailable()) {
                return "Error: Termux terminal not available. Please open Termux first."
            }

            Log.i(TAG, "read_terminal: session=${sessionId ?: "current"}, maxLines=$maxLines")

            val result = TerminalCommandBridge.readTerminalSession(
                sessionId = sessionId,
                maxLines = maxLines
            )
            result.toToolResult()
        } catch (e: Exception) {
            Log.e(TAG, "read_terminal failed", e)
            "Error: ${e.message}"
        }
    }

    /**
     * Execute command in Termux terminal.
     * Shows command in terminal and captures output.
     */
    private suspend fun executeRunTermuxTool(input: String): String {
        return try {
            val json = org.json.JSONObject(input)
            val command = json.optString("command", "")
            val sessionId = if (json.has("session_id")) json.optString("session_id") else null
            val timeout = json.optLong("timeout", 30000)

            if (command.isEmpty()) {
                return "Error: command is required"
            }

            if (!TerminalCommandBridge.isAvailable()) {
                return "Error: Terminal not available. Please open Termux terminal first."
            }

            Log.i(TAG, "run_termux: $command (session: ${sessionId ?: "current"})")

            val result = TerminalCommandBridge.executeCommand(
                command = command,
                sessionId = sessionId,
                timeout = timeout
            )

            result.toToolResult()
        } catch (e: Exception) {
            Log.e(TAG, "run_termux failed", e)
            "Error: ${e.message}"
        }
    }


    /**
     * Read text from clipboard.
     */
    private fun executeReadClipboardTool(): String {
        return try {
            val clipboard = getApplication<Application>().getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            val clip = clipboard.primaryClip
            if (clip != null && clip.itemCount > 0) {
                val text = clip.getItemAt(0).text?.toString()
                if (text.isNullOrEmpty()) {
                    "Clipboard is empty"
                } else {
                    text
                }
            } else {
                "Clipboard is empty"
            }
        } catch (e: Exception) {
            Log.e(TAG, "read_clipboard failed", e)
            "Error: ${e.message}"
        }
    }

    /**
     * Write text to clipboard.
     */
    private fun executeWriteClipboardTool(input: String): String {
        return try {
            val json = org.json.JSONObject(input)
            val text = json.optString("text", "")
            if (text.isEmpty()) {
                return "Error: text is required"
            }

            val clipboard = getApplication<Application>().getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            val clip = android.content.ClipData.newPlainText("Claude", text)
            clipboard.setPrimaryClip(clip)
            "Text copied to clipboard (${text.length} characters)"
        } catch (e: Exception) {
            Log.e(TAG, "write_clipboard failed", e)
            "Error: ${e.message}"
        }
    }

    /**
     * Cancel the current request.
     */
    fun cancelRequest() {
        Log.i(TAG, "Cancelling request")
        sessionJob?.cancel()
        when (agentMode) {
            AgentMode.CLI -> cliClient.cancelCurrentRequest()
            AgentMode.OPENCLAW -> openclawClient.cancelCurrentRequest()
            AgentMode.API -> {} // API cancellation handled by sessionJob?.cancel()
        }

        // Mark the streaming message as interrupted
        val msgId = streamingMessageId
        if (msgId != null) {
            _messages.value = _messages.value.map { msg ->
                if (msg.id == msgId) {
                    msg.copy(isStreaming = false, isInterrupted = true)
                } else {
                    msg
                }
            }
            streamingMessageId = null
            _currentResponse.value = ""
        }

        _isProcessing.value = false
    }

    /**
     * Clear error state.
     */
    fun clearError() {
        _error.value = null
    }


    /**
     * Resume a conversation from history.
     * Loads messages from JSONL file and sets CLI session ID.
     */
    fun resumeConversation(sessionId: String) {
        Log.i(TAG, "Resuming conversation: $sessionId")
        viewModelScope.launch {
            // Clear current messages
            _messages.value = emptyList()
            _currentResponse.value = ""
            
            // Load messages from conversation file
            val historyMessages = conversationManager.loadConversation(sessionId)
            Log.i(TAG, "Loaded ${historyMessages.size} messages from history")
            
            // Convert to UI messages
            val uiMessages = historyMessages.mapNotNull { msg ->
                when (msg.type) {
                    "user" -> Message(
                        role = MessageRole.USER,
                        content = msg.content,
                        timestamp = msg.timestamp
                    )
                    "assistant" -> if (msg.toolName != null) {
                        // Use isError from ConversationManager (parsed from tool_result)
                        val isToolError = msg.isError ||
                                          msg.content.contains("\"success\": false") ||
                                          msg.content.contains("\"success\":false") ||
                                          msg.content.startsWith("Error:")
                        Message(
                            role = MessageRole.TOOL,
                            content = msg.content,
                            timestamp = msg.timestamp,
                            toolName = msg.toolName,
                            toolInput = msg.toolInput,
                            toolOutput = msg.toolOutput,
                            isError = isToolError
                        )
                    } else if (msg.content.isNotEmpty()) {
                        Message(
                            role = MessageRole.ASSISTANT,
                            content = msg.content,
                            timestamp = msg.timestamp
                        )
                    } else null
                    else -> null
                }
            }
            
            _messages.value = uiMessages
            
            // Set session ID for CLI to resume
            cliClient.setConversationId(sessionId)
            
            Log.i(TAG, "Conversation resumed with ${uiMessages.size} UI messages")
        }
    }

    /**
     * Start a new conversation (clear current and reset session).
     */
    fun startNewConversation() {
        Log.i(TAG, "Starting new conversation")
        _messages.value = emptyList()
        _currentResponse.value = ""
        apiClient.clearHistory()
        cliClient.clearConversation()
    }

    /**
     * Inject a remote agent session result as a TOOL message into the local conversation.
     * Called when the Remote Agent View is closed. If no local conversation exists,
     * this becomes the first message (implicitly starting a new conversation).
     */
    fun injectRemoteResult(agentName: String, userMessages: String, agentMessages: String) {
        val toolMsg = Message(
            role = MessageRole.TOOL,
            toolName = agentName,
            toolInput = userMessages.ifEmpty { null },
            toolOutput = agentMessages.ifEmpty { null },
            content = userMessages
        )
        _messages.value = _messages.value + toolMsg
        // Inject into conversation history so the local agent can see the result
        if (agentMode == AgentMode.API) {
            viewModelScope.launch {
                apiClient.injectToolContext(agentName, userMessages, agentMessages)
                Log.i(TAG, "Injected remote result into API history: $agentName")
            }
        } else {
            // For CLI/OPENCLAW: prepend context to the next user message
            pendingContextQueue.addLast("<remote_agent_result>\nEntry: $userMessages\n$agentMessages\n</remote_agent_result>")
            Log.i(TAG, "Queued pending context for next message: $agentName (queue size=${pendingContextQueue.size})")
        }
    }

    /**
     * Clear all messages.
     */
    fun clearMessages() {
        _messages.value = emptyList()
        _currentResponse.value = ""
        apiClient.clearHistory()
        cliClient.clearConversation()
        openclawClient.resetSession()
    }

    /**
     * Handle slash commands. Returns true if command was recognized and handled.
     */
    private fun handleSlashCommand(command: String): Boolean {
        val parts = command.split("\\s+".toRegex(), 2)
        return when (parts[0].lowercase()) {
            "/compact" -> {
                compactConversation()
                true
            }
            "/list-remote", "/list-remotes" -> {
                val hostname = parts.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
                _slashCommandEvent.tryEmit(SlashCommandEvent.ListRemotes(hostname))
                true
            }
            "/sync-profile" -> {
                viewModelScope.launch { syncProfileFromGateway() }
                true
            }
            "/set-gateway" -> {
                val args = parts.getOrNull(1)?.trim() ?: ""
                handleSetGateway(args)
                true
            }
            "/askbox", "/watches" -> {
                _slashCommandEvent.tryEmit(SlashCommandEvent.AskboxWatches)
                true
            }
            "/set-askbox-token" -> {
                val args = parts.getOrNull(1)?.trim() ?: ""
                handleSetAskboxToken(args)
                true
            }
            else -> false
        }
    }

    /**
     * Handle /set-gateway host:port [token]
     * Sets gateway connection params and restarts the service.
     */
    private fun handleSetGateway(args: String) {
        if (args.isEmpty()) {
            appendMessage(MessageRole.SYSTEM,"/set-gateway <host:port> [token]\nExample: /set-gateway 10.0.0.1:40445 my-token")
            return
        }
        val argParts = args.split("\\s+".toRegex())
        val hostPort = argParts[0]
        val token = argParts.getOrNull(1)

        val colonIdx = hostPort.lastIndexOf(':')
        val host: String
        val port: String
        if (colonIdx > 0) {
            host = hostPort.substring(0, colonIdx)
            port = hostPort.substring(colonIdx + 1)
        } else {
            host = hostPort
            port = "40445"
        }

        // Validate port
        val portInt = port.toIntOrNull()
        if (portInt == null || portInt < 1 || portInt > 65535) {
            appendMessage(MessageRole.SYSTEM,"Invalid port: $port")
            return
        }

        // Save to default SharedPreferences (not the memory_sync prefs)
        val defaultPrefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(getApplication())
        // Manual gateway configuration is secure by default. Persist this explicitly so a
        // previously stored cleartext override cannot leak into a new /set-gateway command.
        val editor = defaultPrefs.edit()
            .putBoolean("gateway_enabled", true)
            .putString("gateway_host", host)
            .putString("gateway_port", port)
            .putBoolean("gateway_use_tls", true)
        if (token != null) editor.putString("gateway_token", token)
        editor.apply()

        // Restart gateway service with the explicit TLS setting.
        val useTls = true
        val context = getApplication<Application>()
        com.anthroid.gateway.GatewayForegroundService.stop(context)
        com.anthroid.gateway.GatewayForegroundService.start(context, host, portInt, token, useTls = useTls)

        val masked = if (token != null && token.length > 8) "${token.take(4)}****${token.takeLast(4)}" else token ?: "(auto-auth)"
        appendMessage(MessageRole.SYSTEM,"Gateway set: $host:$port, token=$masked — connecting...")
    }

    /**
     * Handle /set-askbox-token <token> [url]
     * Saves the askbox device token (and optional server URL), enables askbox
     * and restarts polling.
     */
    private fun handleSetAskboxToken(args: String) {
        if (args.isEmpty()) {
            appendMessage(MessageRole.SYSTEM, "/set-askbox-token <token> [url]\nExample: /set-askbox-token <device-token> https://host/askbox")
            return
        }
        val argParts = args.split("\\s+".toRegex())
        val token = argParts[0]
        val url = argParts.getOrNull(1)?.takeIf { it.startsWith("http") }

        val defaultPrefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(getApplication())
        val editor = defaultPrefs.edit()
            .putBoolean(GatewayForegroundService.PREF_ASKBOX_ENABLED, true)
            .putString(GatewayForegroundService.PREF_ASKBOX_DEVICE_TOKEN, token)
        if (!url.isNullOrBlank()) editor.putString(GatewayForegroundService.PREF_ASKBOX_URL, url)
        editor.apply()

        val context = getApplication<Application>()
        GatewayForegroundService.stopAskbox(context)
        GatewayForegroundService.startAskbox(context)

        val masked = if (token.length > 8) "${token.take(4)}****${token.takeLast(4)}" else "****"
        val effectiveUrl = defaultPrefs.getString(GatewayForegroundService.PREF_ASKBOX_URL, null) ?: "(no url set)"
        appendMessage(MessageRole.SYSTEM, "Askbox token set: $masked, url=$effectiveUrl — polling...")
    }

    /**
     * Compact conversation history by summarizing it.
     * Only works in API mode.
     */
    fun compactConversation() {
        if (agentMode != AgentMode.API) {
            Log.w(TAG, "Compact not supported in ${agentMode.name} mode")
            _error.value = "Compact only supported in API mode."
            return
        }

        val historySize = apiClient.getHistorySize()
        if (historySize == 0) {
            Log.w(TAG, "No conversation history to compact")
            _error.value = "No conversation history to compact"
            return
        }

        Log.i(TAG, "Starting conversation compact (history size: $historySize)")

        // Add system message showing compact in progress
        val compactMessage = Message(
            role = MessageRole.SYSTEM,
            content = "📦 Compacting conversation ($historySize messages)...",
            isStreaming = true
        )
        streamingMessageId = compactMessage.id
        _messages.value = _messages.value + compactMessage

        _isProcessing.value = true
        _currentResponse.value = ""

        sessionJob?.cancel()
        sessionJob = viewModelScope.launch {
            try {
                apiClient.compactConversation()
                    .collect { event ->
                        when (event) {
                            is ClaudeEvent.TextDelta -> {
                                _currentResponse.value += event.content
                                updateStreamingMessage("📦 Compacting...\n\n${_currentResponse.value}")
                            }
                            is ClaudeEvent.MessageEnd -> {
                                // Update message to show completion
                                val msgId = streamingMessageId
                                if (msgId != null) {
                                    _messages.value = _messages.value.map { msg ->
                                        if (msg.id == msgId) {
                                            msg.copy(
                                                content = "📦 Conversation compacted!\n\n**Summary:**\n${_currentResponse.value}",
                                                isStreaming = false
                                            )
                                        } else msg
                                    }
                                }
                                streamingMessageId = null
                                _currentResponse.value = ""
                            }
                            is ClaudeEvent.SessionEnded -> {
                                _isProcessing.value = false
                                // Clear UI messages since history is compacted
                                // Keep only the compact summary message
                                val compactMsg = _messages.value.lastOrNull { it.role == MessageRole.SYSTEM }
                                _messages.value = if (compactMsg != null) listOf(compactMsg) else emptyList()
                            }
                            is ClaudeEvent.Error -> {
                                Log.e(TAG, "Compact error: ${event.message}")
                                showErrorMessage("Compact failed: ${event.message}")
                            }
                            else -> {}
                        }
                    }
            } catch (e: Exception) {
                Log.e(TAG, "Compact failed", e)
                showErrorMessage("Compact failed: ${e.message}")
            }
        }
    }

    /**
     * Acquire CPU wake lock to keep processing while screen is off.
     */
    private fun acquireWakeLock() {
        try {
            val intent = Intent(getApplication(), TermuxService::class.java)
                .setAction(TERMUX_SERVICE.ACTION_WAKE_LOCK)
            getApplication<Application>().startService(intent)
            Log.d(TAG, "Wake lock acquired")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to acquire wake lock: ${e.message}")
        }
    }

    /**
     * Release CPU wake lock when processing completes.
     */
    private fun releaseWakeLock() {
        try {
            val intent = Intent(getApplication(), TermuxService::class.java)
                .setAction(TERMUX_SERVICE.ACTION_WAKE_UNLOCK)
            getApplication<Application>().startService(intent)
            Log.d(TAG, "Wake lock released")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to release wake lock: ${e.message}")
        }
    }

    /**
     * Show a notification for direct Claude API response when app is backgrounded.
     */
    private fun showDirectResponseNotification(text: String) {
        val context = getApplication<Application>()

        // Ensure notification channel exists (idempotent)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                GatewayNotificationHelper.CHANNEL_ID,
                "Messages",
                NotificationManager.IMPORTANCE_HIGH
            )
            context.getSystemService(NotificationManager::class.java)
                .createNotificationChannel(channel)
        }

        val intent = Intent(context, MainPagerActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context, DIRECT_NOTIFICATION_ID, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val preview = text.take(500)
        val notification = NotificationCompat.Builder(context, GatewayNotificationHelper.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_service_notification)
            .setContentTitle("Claude")
            .setContentText(preview)
            .setStyle(NotificationCompat.BigTextStyle().bigText(preview))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        try {
            NotificationManagerCompat.from(context).notify(DIRECT_NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            Log.w(TAG, "Notification permission not granted: ${e.message}")
        }
    }

    // ── Profile sync (manual /sync-profile command) ──────────────────────

    /**
     * Sync all 5 workspace profile files from gateway to local workspace.
     * Triggered by /sync-profile slash command.
     */
    private suspend fun syncProfileFromGateway() {
        val manager = gatewayManager
        if (manager == null) {
            appendMessage(MessageRole.SYSTEM, "Gateway not connected. Cannot sync profile.")
            return
        }
        try {
            val profile = manager.getAgentProfile() ?: run {
                appendMessage(MessageRole.SYSTEM, "Failed to fetch profile from gateway.")
                return
            }
            val workspaceDir = File(openclawClient.workspacePath)
            workspaceDir.mkdirs()

            var synced = 0
            val writeIfPresent = { name: String, content: String? ->
                if (content != null && content.isNotBlank()) {
                    File(workspaceDir, name).writeText(content)
                    synced++
                }
            }

            writeIfPresent("AGENTS.md", profile.agentsContent)
            writeIfPresent("MEMORY.md", profile.memoryContent)
            writeIfPresent("USER.md", profile.userContent)
            writeIfPresent("IDENTITY.md", profile.identityContent)
            writeIfPresent("SOUL.md", profile.soulContent)

            val msg = "Profile synced from gateway agent '${profile.name ?: profile.agentId}': $synced files updated."
            Log.i(TAG, msg)
            appendMessage(MessageRole.SYSTEM, msg)
        } catch (e: Exception) {
            Log.w(TAG, "syncProfileFromGateway failed: ${e.message}")
            appendMessage(MessageRole.SYSTEM, "Profile sync failed: ${e.message}")
        }
    }

    private fun appendMessage(role: MessageRole, text: String) {
        val msg = Message(role = role, content = text)
        _messages.value = _messages.value + msg
    }

    // ── Incremental memory/ sync ────────────────────────────────────────

    private val prefs get() = getApplication<android.app.Application>()
        .getSharedPreferences("memory_sync", android.content.Context.MODE_PRIVATE)

    private val memorySyncMutex = Mutex()
    private var memoryFilesHashBefore: Map<String, String> = emptyMap()
    private var lastPushSucceeded: Boolean = true

    /** Pull memory/ files from gateway since lastSyncTime. */
    private suspend fun pullMemoryFiles() = memorySyncMutex.withLock {
        val manager = gatewayManager
        if (manager == null) {
            Log.w(TAG, "pullMemoryFiles: gateway not connected, skipping")
            return@withLock
        }
        val lastSync = prefs.getLong("lastMemorySyncTime", 0)
        try {
            // Skip pull if previous push failed (local has unpushed changes)
            if (!lastPushSucceeded) {
                Log.w(TAG, "Skipping pull: previous push failed, local may have unpushed changes")
                return@withLock
            }

            val result = manager.getMemoryPatch(if (lastSync > 0) lastSync else null)
            if (result == null) {
                Log.w(TAG, "pullMemoryFiles: getMemoryPatch returned null")
                return@withLock
            }
            Log.i(TAG, "pullMemoryFiles: mode=${result.mode}, files=${result.files?.size ?: "null"}, lastSync=$lastSync")
            val memoryDir = File(openclawClient.workspacePath, "memory")
            memoryDir.mkdirs()

            if (result.mode == "full" && result.files != null) {
                var count = 0
                for ((name, content) in result.files) {
                    // Path traversal guard: reject names with path separators or ".."
                    if (!name.endsWith(".md") || content.isBlank()) continue
                    if (name.contains('/') || name.contains('\\') || name.contains("..")) continue
                    File(memoryDir, name).writeText(content)
                    count++
                }
                // Delete local files not present in remote (mirror sync)
                val remoteNames = result.files.keys.filter { it.endsWith(".md") }.toSet()
                memoryDir.listFiles()?.filter { it.name.endsWith(".md") && it.name !in remoteNames }
                    ?.forEach { orphan ->
                        orphan.delete()
                        Log.i(TAG, "Deleted local orphan memory file: ${orphan.name}")
                    }
                if (count > 0) Log.i(TAG, "Pulled $count memory files from gateway (full sync)")
                prefs.edit().putLong("lastMemorySyncTime", result.latestTimestamp).apply()
            } else if (result.mode == "patch") {
                // Patch mode not supported on Android (no git binary) — do NOT advance timestamp
                // so next sync will re-request and hopefully get full mode
                Log.w(TAG, "Received patch mode from gateway but Android doesn't support it; skipping")
            }
        } catch (e: Exception) {
            Log.w(TAG, "pullMemoryFiles failed: ${e.message}")
        }
    }

    /** Snapshot memory/ file SHA-256 hashes before agent run. */
    private fun snapshotMemoryFiles() {
        val memoryDir = File(openclawClient.workspacePath, "memory")
        memoryFilesHashBefore = if (memoryDir.exists()) {
            memoryDir.listFiles()?.filter { it.name.endsWith(".md") }
                ?.associate { it.name to sha256(it.readText()) } ?: emptyMap()
        } else emptyMap()
    }

    private fun sha256(text: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        return digest.digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    /** Push changed memory/ files to gateway after agent run. */
    private suspend fun pushChangedMemoryFiles() = memorySyncMutex.withLock {
        val manager = gatewayManager ?: return@withLock
        val memoryDir = File(openclawClient.workspacePath, "memory")
        if (!memoryDir.exists()) return@withLock

        // Capture snapshot reference locally to avoid race with next run
        val snapshot = memoryFilesHashBefore
        val currentFiles = memoryDir.listFiles()?.filter { it.name.endsWith(".md") } ?: return@withLock
        val changedFiles = mutableMapOf<String, String>()

        for (file in currentFiles) {
            val content = file.readText()
            val currentHash = sha256(content)
            val beforeHash = snapshot[file.name]
            if (beforeHash == null || currentHash != beforeHash) {
                changedFiles[file.name] = content
            }
        }

        if (changedFiles.isEmpty()) {
            lastPushSucceeded = true
            return@withLock
        }

        try {
            val result = manager.applyMemoryPatch(changedFiles)
            if (result != null) {
                // Use server-returned timestamp instead of local clock
                prefs.edit().putLong("lastMemorySyncTime", result).apply()
                Log.i(TAG, "Pushed ${changedFiles.size} changed memory files to gateway")
                lastPushSucceeded = true
            } else {
                Log.w(TAG, "Gateway rejected memory patch — may need manual conflict resolution")
                lastPushSucceeded = false
            }
        } catch (e: Exception) {
            Log.w(TAG, "pushChangedMemoryFiles failed: ${e.message}")
            lastPushSucceeded = false
        }
    }

    override fun onCleared() {
        super.onCleared()
        releaseWakeLock()
        cliClient.close()
        openclawClient.close()
    }
}

/**
 * Represents a chat message.
 */
data class Message(
    val id: String = java.util.UUID.randomUUID().toString(),
    val role: MessageRole,
    val content: String,
    val timestamp: Long = System.currentTimeMillis(),
    /**
     * Delivery state for a message this app sent over askbox: SENDING until the
     * server acknowledges it, then RECEIVED; FAILED when it never landed.
     * Null for messages that were not sent on this device.
     */
    val delivery: com.anthroid.askbox.DeliveryState? = null,
    val isStreaming: Boolean = false,
    val isError: Boolean = false,
    val isInterrupted: Boolean = false,
    val isThinking: Boolean = false,
    val thinkingContent: String? = null,
    val toolName: String? = null,
    val toolInput: String? = null,
    val toolOutput: String? = null,
    val toolUseId: String? = null,  // Claude's tool_use ID for matching tool_result
    val images: List<MessageImage> = emptyList()
)

/**
 * Represents an image attached to a message.
 */
data class MessageImage(
    val id: String = java.util.UUID.randomUUID().toString(),
    val uri: Uri,
    val mimeType: String = "image/jpeg"
)

/**
 * Message role in the conversation.
 */
enum class MessageRole {
    USER,
    ASSISTANT,
    SYSTEM,
    TOOL
}
