package com.anthroid.main

import android.Manifest
import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.graphics.Color
import android.graphics.PorterDuff
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import android.view.ViewGroup
import android.text.Editable
import android.text.TextWatcher
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ProgressBar
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.anthroid.BuildConfig
import com.anthroid.app.TermuxActivity
import com.anthroid.accessibility.ScreenAutomationOverlay
import com.anthroid.R
import com.anthroid.claude.ClaudeViewModel
import com.anthroid.claude.Message
import com.anthroid.claude.MessageRole
import com.anthroid.claude.MessageImage
import com.anthroid.claude.SherpaOnnxManager
import com.anthroid.claude.ui.MessageAdapter
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import com.anthroid.claude.DebugReceiver
import com.anthroid.claude.ConversationManager
import com.anthroid.claude.ui.ConversationAdapter
import com.anthroid.claude.ui.QuickSendAdapter
import com.anthroid.claude.AskUserQuestionActivity
import com.anthroid.claude.QuickSendManager
import com.anthroid.gateway.GatewayForegroundService
import com.anthroid.mcp.McpServer
import com.anthroid.remote.RemoteAgentFragment
import com.anthroid.remote.RemoteSessionInfo
import com.anthroid.remote.SshTmuxClient

/**
 * Fragment for Claude AI chat interface.
 * Default screen when app opens.
 */
class ClaudeFragment : Fragment() {

    companion object {
        private const val TAG = "ClaudeFragment"
        private const val REMOTE_AGENT_TAG = "remote_agent"
        fun newInstance(): ClaudeFragment = ClaudeFragment()
    }

    private lateinit var viewModel: ClaudeViewModel

    private lateinit var recyclerView: RecyclerView
    private lateinit var inputField: EditText
    private lateinit var sendButton: ImageButton
    private lateinit var micButton: ImageButton
    private lateinit var micLoading: ProgressBar
    private lateinit var micContainer: View
    private lateinit var inputWrapper: FrameLayout
    private lateinit var statusText: TextView

    // Voice input
    private var sherpaOnnxManager: SherpaOnnxManager? = null
    private var isVoiceInputInitialized = false
    private var isVoiceInitializing = false
    private var isLastInputFromVoice = false
    private var originalInputBackground: android.graphics.drawable.Drawable? = null

    // Stop button state
    private var isStopMode = false

    // Track recent tool calls for overlay timing
    private var lastToolCallTime: Long = 0

    // Handler for auto-hide overlay
    private val overlayHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var overlayHideRunnable: Runnable? = null

    // Track whether processing has ever started (to avoid showing "Completed" at startup)
    private var hasEverStartedProcessing = false

    // History panel views
    private lateinit var historyPanelContainer: FrameLayout
    private lateinit var historyDimOverlay: View
    private lateinit var historyPanel: LinearLayout
    private lateinit var historyList: RecyclerView
    private lateinit var historyStats: TextView
    private lateinit var historyEmptyText: TextView
    private lateinit var btnNewChat: ImageButton
    private lateinit var btnDeleteSelected: ImageButton

    // Pending images views
    private lateinit var pendingImagesScroll: HorizontalScrollView
    private lateinit var pendingImagesContainer: LinearLayout

    private lateinit var messageAdapter: MessageAdapter
    private lateinit var conversationAdapter: ConversationAdapter
    private lateinit var conversationManager: ConversationManager

    // Quick send candidates
    private lateinit var quickSendManager: QuickSendManager
    private lateinit var quickSendRecyclerView: RecyclerView
    private lateinit var quickSendAdapter: QuickSendAdapter
    private var isKeyboardVisible = false

    // Permission launcher for audio recording
    private val requestAudioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) {
            initializeVoiceInput()
        } else {
            Toast.makeText(requireContext(), "Microphone permission required for voice input", Toast.LENGTH_SHORT).show()
        }
    }

    // Launcher for AskUserQuestion activity
    private val askUserQuestionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val isMcpMode = result.data?.getBooleanExtra("IS_MCP_MODE", false) ?: false
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            val answersJson = result.data?.getStringExtra(AskUserQuestionActivity.EXTRA_ANSWERS_JSON)
            if (answersJson != null) {
                Log.i(TAG, "User answered questions: $answersJson (MCP mode: $isMcpMode)")
                if (isMcpMode || McpServer.pendingQuestion != null) {
                    // MCP mode - answer through McpServer
                    McpServer.answerQuestion(answersJson)
                } else {
                    // API mode - answer through ViewModel
                    viewModel.sendQuestionAnswer(answersJson)
                }
            }
        } else {
            Log.i(TAG, "User cancelled question dialog (MCP mode: $isMcpMode)")
            if (isMcpMode || McpServer.pendingQuestion != null) {
                McpServer.cancelQuestion()
            } else {
                viewModel.cancelQuestion()
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.fragment_claude, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)


        // Initialize ViewModel - scoped to Activity to survive fragment recreation
        viewModel = ViewModelProvider(requireActivity())[ClaudeViewModel::class.java]
        conversationManager = ConversationManager(requireContext())
        quickSendManager = QuickSendManager.getInstance(requireContext())

        // Configure API from shared preferences
        configureApiFromPrefs()

        setupViews(view)
        setupHistoryPanel(view)
        setupRecyclerView()
        setupVoiceInput()
        setupQuickSend(view)
        observeViewModel()
        setupMcpQuestionCallback()
    }

    private fun configureApiFromPrefs() {
        // Credentials are sourced exclusively from the claude wrapper file (set by set_wrapper).
        // SharedPreferences is no longer used to store api_key / base_url / model.
        var apiKey = ""
        var baseUrl = BuildConfig.CLAUDE_API_BASE_URL
        var model = BuildConfig.CLAUDE_API_MODEL

        val wrapperFile = java.io.File("${requireContext().filesDir}/usr/bin/claude")
        if (wrapperFile.exists()) {
            wrapperFile.readLines().forEach { line ->
                val clean = line.trim().removePrefix("export ")
                when {
                    clean.startsWith("ANTHROPIC_AUTH_TOKEN=") ->
                        apiKey = clean.substringAfter("=").trim('"')
                    clean.startsWith("ANTHROPIC_BASE_URL=") ->
                        baseUrl = clean.substringAfter("=").trim('"')
                    clean.startsWith("ANTHROPIC_MODEL=") && !clean.startsWith("ANTHROPIC_MODEL=\"$") ->
                        model = clean.substringAfter("=").trim('"')
                }
            }
            if (apiKey.isNotBlank()) {
                Log.i(TAG, "API credentials loaded from claude wrapper")
            }
        }

        if (apiKey.isNotBlank()) {
            viewModel.configureApi(apiKey, baseUrl, model)
        }
    }

    private fun setupViews(view: View) {
        recyclerView = view.findViewById(R.id.messages_recycler_view)
        inputField = view.findViewById(R.id.input_field)
        sendButton = view.findViewById(R.id.send_button)
        micButton = view.findViewById(R.id.mic_button)
        micLoading = view.findViewById(R.id.mic_loading)
        micContainer = view.findViewById(R.id.mic_container)
        inputWrapper = view.findViewById(R.id.input_wrapper)
        statusText = view.findViewById(R.id.status_text)
        pendingImagesScroll = view.findViewById(R.id.pending_images_scroll)
        pendingImagesContainer = view.findViewById(R.id.pending_images_container)

        sendButton.setOnClickListener {
            if (isStopMode) {
                viewModel.cancelRequest()
            } else {
                sendMessage()
            }
        }

        // Watch for input text changes to toggle stop/send button
        inputField.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                updateSendButtonState()
            }
        })

        inputField.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendMessage()
                true
            } else {
                false
            }
        }

        // Initialize button state (show send icon by default)
        sendButton.setImageResource(android.R.drawable.ic_menu_send)
    }

    private fun setupHistoryPanel(view: View) {
        historyPanelContainer = view.findViewById(R.id.history_panel_container)
        historyDimOverlay = view.findViewById(R.id.history_dim_overlay)
        historyPanel = view.findViewById(R.id.history_panel)
        historyList = view.findViewById(R.id.history_list)
        historyStats = view.findViewById(R.id.history_stats)
        historyEmptyText = view.findViewById(R.id.history_empty_text)
        btnNewChat = view.findViewById(R.id.btn_new_chat)
        btnDeleteSelected = view.findViewById(R.id.btn_delete_selected)

        // Set panel width to 70% of screen
        view.post {
            val screenWidth = view.width
            val panelWidth = (screenWidth * 0.7).toInt()
            historyPanel.layoutParams = FrameLayout.LayoutParams(
                panelWidth,
                FrameLayout.LayoutParams.MATCH_PARENT
            ).apply {
                gravity = android.view.Gravity.END
            }
        }

        // Click dim area to close
        historyDimOverlay.setOnClickListener {
            hideHistoryPanel()
        }

        // Setup conversation adapter
        conversationAdapter = ConversationAdapter(
            onConversationClick = { conversation ->
                Log.i(TAG, "Selected conversation: ${conversation.sessionId}")
                viewModel.resumeConversation(conversation.sessionId)
                hideHistoryPanel()
                Toast.makeText(requireContext(), "Resumed: ${conversation.title.take(30)}", Toast.LENGTH_SHORT).show()
            },
            onDeleteClick = { _ ->
                // Delete disabled (use edit mode instead)
            },
            onTitleEdit = { conversation ->
                showEditTitleDialog(conversation)
            },
            onSelectionChanged = { selectedIds ->
                updateEditModeUI(selectedIds.size)
            }
        )

        historyList.layoutManager = LinearLayoutManager(requireContext())
        historyList.adapter = conversationAdapter

        // New chat button
        btnNewChat.setOnClickListener {
            viewModel.startNewConversation()
            hideHistoryPanel()
            Toast.makeText(requireContext(), "Started new conversation", Toast.LENGTH_SHORT).show()
        }

        // Delete selected button (visible in edit mode)
        btnDeleteSelected.setOnClickListener {
            showDeleteConfirmDialog()
        }
    }

    private fun setupRecyclerView() {
        messageAdapter = MessageAdapter(
            onImageClick = { messageImage ->
                showImagePreviewDialog(messageImage)
            },
            onToolClick = { message ->
                showToolDetailDialog(message)
            }
        )
        recyclerView.apply {
            layoutManager = LinearLayoutManager(requireContext()).apply {
                stackFromEnd = true
            }
            adapter = messageAdapter
        }
    }

    /**
     * Show a full-screen image preview dialog.
     */
    private fun showImagePreviewDialog(messageImage: MessageImage) {
        val dialog = Dialog(requireContext(), android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog.setContentView(R.layout.dialog_image_preview)

        val previewImage = dialog.findViewById<ImageView>(R.id.preview_image)
        val closeButton = dialog.findViewById<ImageButton>(R.id.close_button)

        try {
            previewImage.setImageURI(messageImage.uri)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load image for preview: ${messageImage.uri}", e)
            Toast.makeText(requireContext(), "Failed to load image", Toast.LENGTH_SHORT).show()
            return
        }

        closeButton.setOnClickListener {
            dialog.dismiss()
        }

        // Dismiss on background click
        previewImage.setOnClickListener {
            dialog.dismiss()
        }

        dialog.show()
    }

    /**
     * Show tool input/output detail dialog.
     */
    private fun showToolDetailDialog(message: Message) {
        Log.d(TAG, "showToolDetailDialog: tool=${message.toolName}, hasOutput=${message.toolOutput != null}")
        val dialogView = layoutInflater.inflate(R.layout.dialog_tool_detail, null)

        val toolInputContent = dialogView.findViewById<TextView>(R.id.tool_input_content)
        val toolOutputContent = dialogView.findViewById<TextView>(R.id.tool_output_content)
        val outputLabel = dialogView.findViewById<TextView>(R.id.output_label)

        // Format tool input as pretty JSON if possible
        val inputText = message.toolInput ?: message.content
        toolInputContent.text = try {
            org.json.JSONObject(inputText).toString(2)
        } catch (e: Exception) {
            inputText
        }

        // Show tool output if available
        val outputText = message.toolOutput
        if (outputText != null && outputText.isNotEmpty()) {
            toolOutputContent.text = outputText
            toolOutputContent.visibility = View.VISIBLE
            outputLabel.visibility = View.VISIBLE
        } else if (message.isStreaming) {
            toolOutputContent.text = "Running..."
            toolOutputContent.visibility = View.VISIBLE
            outputLabel.visibility = View.VISIBLE
        } else {
            toolOutputContent.visibility = View.GONE
            outputLabel.visibility = View.GONE
        }

        // Strip MCP prefix for dialog title
        val displayName = (message.toolName ?: "Tool")
            .removePrefix("mcp__anthroid__")
            .removePrefix("mcp__")

        AlertDialog.Builder(requireContext())
            .setTitle(displayName)
            .setView(dialogView)
            .setPositiveButton("Close", null)
            .show()
    }

    /**
     * Setup voice input with sherpa-onnx.
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun setupVoiceInput() {
        // Check ASR model preference
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(requireContext())
        val asrModel = prefs.getString("asr_model", "none") ?: "none"
        
        if (asrModel == "none") {
            micButton.visibility = View.GONE
            return
        }
        
        // Check if model is installed
        if (!SherpaOnnxManager.isModelInstalled(requireContext())) {
            micButton.visibility = View.GONE
            Log.w(TAG, "ASR model not installed, hiding mic button")
            return
        }
        
        micButton.visibility = View.VISIBLE
        
        // Setup mic button touch listener (press and hold to speak)
        micButton.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startVoiceRecording()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    stopVoiceRecording()
                    true
                }
                else -> false
            }
        }
    }

    /**
     * Setup quick send candidates RecyclerView.
     */
    private fun setupQuickSend(view: View) {
        quickSendRecyclerView = view.findViewById(R.id.quick_send_recycler)

        quickSendAdapter = QuickSendAdapter(
            onItemClick = { text ->
                // Send the message immediately when chip is clicked
                viewModel.sendMessage(text)
                quickSendManager.trackMessage(text)
                hideQuickSendCandidates()
            },
            onItemLongClick = { text ->
                // Long-press: insert text into input field without sending
                inputField.setText(text)
                inputField.setSelection(text.length)
                inputField.requestFocus()
            }
        )

        quickSendRecyclerView.apply {
            layoutManager = LinearLayoutManager(requireContext(), LinearLayoutManager.VERTICAL, true)
            adapter = quickSendAdapter
        }

        // Detect keyboard visibility using ViewTreeObserver
        val rootView = view.rootView
        rootView.viewTreeObserver.addOnGlobalLayoutListener {
            val rect = android.graphics.Rect()
            rootView.getWindowVisibleDisplayFrame(rect)
            val screenHeight = rootView.height
            val keypadHeight = screenHeight - rect.bottom

            // Keyboard is visible if it takes more than 15% of screen height
            val keyboardVisible = keypadHeight > screenHeight * 0.15

            if (keyboardVisible != isKeyboardVisible) {
                isKeyboardVisible = keyboardVisible
                if (keyboardVisible) {
                    showQuickSendCandidates()
                } else {
                    hideQuickSendCandidates()
                }
            }
        }
    }

    /**
     * Show quick send candidates if any are available.
     */
    private fun showQuickSendCandidates() {
        val candidates = quickSendManager.getCandidates()
        Log.d(TAG, "showQuickSendCandidates: ${candidates.size} candidates")
        if (candidates.isNotEmpty()) {
            // Order: highest frequency at bottom (reversed list since layoutManager is reversed)
            candidates.forEach { Log.d(TAG, "  - ${it.text}: ${it.count}") }
            quickSendAdapter.submitList(candidates.reversed())
            quickSendRecyclerView.visibility = View.VISIBLE
            Log.d(TAG, "QuickSend RecyclerView set to VISIBLE")
        }
    }

    /**
     * Hide quick send candidates.
     */
    private fun hideQuickSendCandidates() {
        quickSendRecyclerView.visibility = View.GONE
    }

    /**
     * Initialize sherpa-onnx voice input.
     */
    private fun initializeVoiceInput() {
        if (isVoiceInputInitialized || isVoiceInitializing) return

        isVoiceInitializing = true
        // Show loading indicator
        micButton.visibility = View.INVISIBLE
        micLoading.visibility = View.VISIBLE

        viewLifecycleOwner.lifecycleScope.launch {
            try {
                sherpaOnnxManager = SherpaOnnxManager(requireContext())
                val success = sherpaOnnxManager?.initialize() ?: false
                if (success) {
                    isVoiceInputInitialized = true
                    isVoiceInitializing = false
                    micLoading.visibility = View.GONE
                    micButton.visibility = View.VISIBLE
                    Log.i(TAG, "Voice input initialized successfully")

                    // Real-time text updates logged for debugging only
                    // Final text with emoji is set in stopVoiceRecording()
                    sherpaOnnxManager?.recognizedText?.collect { text ->
                        if (text.isNotEmpty()) {
                            Log.d(TAG, "Real-time ASR: ")
                        }
                    }
                } else {
                    isVoiceInitializing = false
                    micLoading.visibility = View.GONE
                    micButton.visibility = View.VISIBLE
                    Log.e(TAG, "Failed to initialize voice input")
                    Toast.makeText(requireContext(), "Failed to initialize voice input", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error initializing voice input: ${e.message}", e)
            }
        }
    }

    /**
     * Start voice recording.
     */
    private fun startVoiceRecording() {
        // Check permission first
        if (ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED) {
            requestAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }

        // Initialize if needed
        if (!isVoiceInputInitialized) {
            initializeVoiceInput()
            Toast.makeText(requireContext(), "Initializing voice input...", Toast.LENGTH_SHORT).show()
            return
        }

        // Start recording
        if (sherpaOnnxManager?.startRecording() == true) {
            micButton.setColorFilter(ContextCompat.getColor(requireContext(), android.R.color.holo_green_light))
            // Add green tint overlay to input field
            if (originalInputBackground == null) {
                originalInputBackground = inputField.background
            }
            inputWrapper.background?.setColorFilter(Color.parseColor("#4000FF00"), PorterDuff.Mode.SRC_ATOP)
            Toast.makeText(requireContext(), "Listening...", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Stop voice recording.
     */
    private fun stopVoiceRecording() {
        micButton.clearColorFilter()
        // Restore input field background
        inputWrapper.background?.clearColorFilter()

        val finalText = sherpaOnnxManager?.stopRecording() ?: ""
        if (finalText.isNotEmpty()) {
            val existingText = inputField.text.toString()
            val textWithEmoji = "🎤 $finalText"
            val newText = if (existingText.isNotEmpty()) "$existingText $textWithEmoji" else textWithEmoji
            inputField.setText(newText)
            inputField.setSelection(newText.length)
            isLastInputFromVoice = true
        }
    }

    override fun onDestroyView() {
        parentFragmentManager.removeOnBackStackChangedListener(remoteAgentBackStackListener)
        sherpaOnnxManager?.release()
        sherpaOnnxManager = null
        isVoiceInputInitialized = false
        super.onDestroyView()
    }

    override fun onPause() {
        super.onPause()
        // Set foreground flag false BEFORE showing overlay (fragment onPause runs before activity onPause)
        ScreenAutomationOverlay.isAppInForeground = false
        val isProcessing = viewModel.isProcessing.value
        val hasStreamingMessages = viewModel.messages.value.any { it.isStreaming }
        val hasRecentToolCall = (System.currentTimeMillis() - lastToolCallTime) < 10000 // 10 seconds
        Log.i(TAG, "onPause called, isProcessing=$isProcessing, hasStreamingMessages=$hasStreamingMessages, hasRecentToolCall=$hasRecentToolCall")
        // Show overlay when switching away from Anthroid while agent is processing, streaming, or recently called a tool
        if (isProcessing || hasStreamingMessages || hasRecentToolCall) {
            // Cancel any pending auto-hide (user left the app, keep overlay visible)
            overlayHideRunnable?.let { overlayHandler.removeCallbacks(it) }
            overlayHideRunnable = null
            try {
                val overlay = ScreenAutomationOverlay.getInstance(requireContext())
                if (isProcessing || hasStreamingMessages) {
                    // Still actively processing - show active overlay
                    // Use current tool name if available, otherwise generic message
                    val currentTool = viewModel.currentTool.value
                    val displayText = if (currentTool != null) {
                        val toolName = currentTool.replace("mcp__anthroid__", "").replace("mcp__", "")
                        "🔧 $toolName"
                    } else {
                        "Agent working..."
                    }
                    Log.i(TAG, "Showing active overlay on pause: $displayText")
                    overlay.show(displayText) {
                        viewModel.cancelRequest()
                    }
                } else {
                    // Agent finished but had recent tool call - show completed overlay
                    Log.i(TAG, "Showing completed overlay on pause")
                    overlay.show("Completed") {
                        viewModel.cancelRequest()
                    }
                    overlay.setCompleted("Completed")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to show overlay on pause", e)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Set foreground flag true (fragment onResume runs after activity onResume)
        ScreenAutomationOverlay.isAppInForeground = true
        // Restore input state based on actual fragment presence
        inputField.isEnabled = parentFragmentManager.fragments.none { it is RemoteAgentFragment }
        Log.i(TAG, "onResume called")
        // Refresh mic button visibility (in case settings changed)
        updateMicButtonVisibility()
        // Hide overlay when returning to Anthroid (user can see the chat)
        try {
            val overlay = ScreenAutomationOverlay.getInstance(requireContext())
            overlay.hide()
        } catch (e: Exception) {
            // Ignore
        }
    }

    /**
     * Update mic button visibility based on current settings.
     * Also sets up touch listener if model becomes available.
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun updateMicButtonVisibility() {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(requireContext())
        val asrModel = prefs.getString("asr_model", "none") ?: "none"
        val modelInstalled = SherpaOnnxManager.isModelInstalled(requireContext())
        val shouldShow = asrModel != "none" && modelInstalled
        micButton.visibility = if (shouldShow) View.VISIBLE else View.GONE
        micContainer.visibility = if (shouldShow) View.VISIBLE else View.GONE
        
        // Update input field padding based on mic visibility
        val leftPadding = if (shouldShow) 44 else 12
        val density = resources.displayMetrics.density
        inputField.setPadding(
            (leftPadding * density).toInt(),
            inputField.paddingTop,
            inputField.paddingRight,
            inputField.paddingBottom
        )
        
        // Set up touch listener if showing (in case it wasn't set up during onCreate)
        if (shouldShow) {
            micButton.setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        startVoiceRecording()
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        stopVoiceRecording()
                        true
                    }
                    else -> false
                }
            }
            
            // Long-press on input wrapper also triggers voice recording
            inputWrapper.setOnLongClickListener {
                startVoiceRecording()
                true
            }
            inputWrapper.setOnTouchListener { _, event ->
                if (event.action == MotionEvent.ACTION_UP || event.action == MotionEvent.ACTION_CANCEL) {
                    // Stop recording if it was started by long-press
                    if (sherpaOnnxManager?.isRecording() == true) {
                        stopVoiceRecording()
                    }
                }
                false // Don't consume the event, let it propagate
            }
        } else {
            // Clear listeners when mic is hidden
            inputWrapper.setOnLongClickListener(null)
            inputWrapper.setOnTouchListener(null)
        }
    }

    /**
     * Setup MCP server callback for ask_user_question tool in CLI mode.
     * This allows the MCP server to trigger the question dialog.
     */
    private fun setupMcpQuestionCallback() {
        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
        McpServer.onAskUserQuestion = { pending ->
            Log.i(TAG, "MCP ask_user_question callback triggered")
            // Post to main thread to launch activity
            mainHandler.post {
                try {
                    val intent = android.content.Intent(requireContext(), AskUserQuestionActivity::class.java).apply {
                        putExtra(AskUserQuestionActivity.EXTRA_QUESTIONS_JSON, pending.questionsJson)
                        putExtra(AskUserQuestionActivity.EXTRA_TOOL_ID, pending.toolId)
                        putExtra("IS_MCP_MODE", true)
                    }
                    askUserQuestionLauncher.launch(intent)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to launch AskUserQuestionActivity from MCP", e)
                    McpServer.cancelQuestion()
                }
            }
        }
    }

    private fun observeViewModel() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.messages.collect { messages ->
                Log.d(TAG, "messages.collect: size=${messages.size}")
                messages.forEachIndexed { i, m ->
                    Log.d(TAG, "  [$i] id=${m.id.take(8)}, tool=${m.toolName}, len=${m.content.length}, streaming=${m.isStreaming}")
                }
                // Track tool calls for overlay timing (used in onPause)
                if (messages.any { it.toolName != null }) {
                    lastToolCallTime = System.currentTimeMillis()
                }
                messageAdapter.submitList(messages.toList()) {
                    if (messages.isNotEmpty()) {
                        recyclerView.scrollToPosition(messages.size - 1)
                    }
                }
            }
        }

        // Use fragment's lifecycleScope (not viewLifecycleOwner) so this continues when fragment is paused
        lifecycleScope.launch {
            viewModel.isProcessing.collectLatest { isProcessing ->
                // Keep input enabled so user can type next message while processing
                updateSendButtonState()

                if (isProcessing) {
                    // Track that processing has started (for overlay logic in onPause)
                    hasEverStartedProcessing = true
                    // Cancel any pending hide operation
                    overlayHideRunnable?.let { overlayHandler.removeCallbacks(it) }
                    overlayHideRunnable = null
                    Log.i(TAG, "Processing started")
                } else if (hasEverStartedProcessing) {
                    // Processing completed - update overlay if it's showing (user is outside app)
                    try {
                        val overlay = ScreenAutomationOverlay.getInstance(requireContext())
                        overlay.setCompleted("Completed")
                        Log.i(TAG, "Processing completed, overlay set to Completed")
                        // Auto-hide overlay after 2 seconds when processing completes
                        overlayHideRunnable = Runnable { overlay.hide() }
                        overlayHandler.postDelayed(overlayHideRunnable!!, 2000)
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to update overlay", e)
                    }
                }
            }
        }

        // Observe streaming text to update overlay banner
        // Use fragment's lifecycleScope so updates continue when fragment is paused (user outside app)
        lifecycleScope.launch {
            viewModel.currentResponse.collectLatest { text ->
                if (text.isNotEmpty()) {
                    try {
                        val overlay = ScreenAutomationOverlay.getInstance(requireContext())
                        val displayText = if (text.length > 80) {
                            "..." + text.takeLast(77)
                        } else {
                            text
                        }
                        Log.d(TAG, "currentResponse: ${displayText.take(50)}...")
                        overlay.updateText(displayText.replace("\n", " "))
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to update overlay text", e)
                    }
                }
            }
        }

        // Observe current tool to update overlay banner with tool name
        lifecycleScope.launch {
            viewModel.currentTool.collectLatest { toolName ->
                if (toolName != null) {
                    try {
                        val overlay = ScreenAutomationOverlay.getInstance(requireContext())
                        // Strip MCP prefixes for cleaner display
                        val displayName = toolName.replace("mcp__anthroid__", "")
                            .replace("mcp__", "")
                        Log.d(TAG, "currentTool: $displayName")
                        // Use show() instead of updateText() to ensure overlay is visible
                        overlay.show("🔧 $displayName") {
                            viewModel.cancelRequest()
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to update overlay with tool name", e)
                    }
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.error.collectLatest { error ->
                error?.let {
                    Toast.makeText(requireContext(), it, Toast.LENGTH_LONG).show()
                    viewModel.clearError()
                }
            }
        }

        // Observe slash command events
        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.slashCommandEvent.collect { event ->
                when (event) {
                    is ClaudeViewModel.SlashCommandEvent.ListRemotes -> {
                        showRemoteSessionsDialog(event.hostname)
                    }
                    is ClaudeViewModel.SlashCommandEvent.ConnectRemote -> {
                        openRemoteAgentView(event.session)
                    }
                    is ClaudeViewModel.SlashCommandEvent.AskboxWatches -> {
                        showAskboxWatchesDialog()
                    }
                }
            }
        }

        // Observe pending images
        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.pendingImages.collect { images ->
                updatePendingImagesView(images)
                updateSendButtonState()
            }
        }

        // Observe pending question for ask_user_question tool
        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.pendingQuestion.collectLatest { pending ->
                if (pending != null) {
                    Log.i(TAG, "Pending question received, launching AskUserQuestionActivity")
                    val intent = android.content.Intent(requireContext(), AskUserQuestionActivity::class.java).apply {
                        putExtra(AskUserQuestionActivity.EXTRA_QUESTIONS_JSON, pending.questionsJson)
                        putExtra(AskUserQuestionActivity.EXTRA_TOOL_ID, pending.toolId)
                    }
                    askUserQuestionLauncher.launch(intent)
                }
            }
        }

        // Observe debug messages from adb
        viewLifecycleOwner.lifecycleScope.launch {
            DebugReceiver.debugMessageFlow.collect { message ->
                Log.i(TAG, "Debug message received: ${message.take(50)}...")
                quickSendManager.trackMessage(message)
                viewModel.sendMessage(message)
            }
        }

        // Observe API config changes from adb
        viewLifecycleOwner.lifecycleScope.launch {
            DebugReceiver.apiConfigFlow.collect { config ->
                Log.i(TAG, "API config received: key=${config.apiKey.take(10)}...")
                configureApiFromPrefs()
                viewModel.checkClaudeInstallation()
                Toast.makeText(requireContext(), "API key configured via adb", Toast.LENGTH_SHORT).show()
            }
        }

        // Observe gateway config changes from adb
        viewLifecycleOwner.lifecycleScope.launch {
            DebugReceiver.gatewayConfigFlow.collect { config ->
                Log.i(TAG, "Gateway config received: host=${config.host}, port=${config.port}, tls=${config.useTls}")
                com.anthroid.gateway.GatewayForegroundService.start(
                    requireContext(), config.host, config.port, config.token, config.useTls
                )
                Toast.makeText(requireContext(), "Gateway connecting to ${config.host}:${config.port}", Toast.LENGTH_SHORT).show()
            }
        }

        // Observe debug open-remote-session commands from adb
        viewLifecycleOwner.lifecycleScope.launch {
            DebugReceiver.openRemoteSessionFlow.collect { sessionKey ->
                Log.i(TAG, "Debug: opening remote session $sessionKey")
                val session = RemoteSessionInfo(
                    sessionKey = sessionKey,
                    displayName = sessionKey.substringAfterLast(":").takeIf { it != sessionKey },
                    lastActivity = System.currentTimeMillis(),
                    status = "active",
                    source = RemoteSessionInfo.Source.OPENCLAW,
                )
                openRemoteAgentView(session)
            }
        }

        // Observe read conversation requests from adb
        viewLifecycleOwner.lifecycleScope.launch {
            DebugReceiver.readConversationFlow.collect {
                Log.i(TAG, "Read conversation request received")
                val messages = viewModel.messages.value
                val sb = StringBuilder()
                messages.forEach { msg ->
                    val role = if (msg.role == MessageRole.USER) "USER" else "ASSISTANT"
                    sb.append("[$role] ${msg.content}")
                    if (msg.toolName != null) {
                        sb.append("\nTOOL: ${msg.toolName}(${msg.toolInput?.take(100) ?: ""})")
                    }
                    sb.append("\n\n")
                }
                DebugReceiver.updateConversation(sb.toString())
                Log.i(TAG, "Conversation updated: ${messages.size} messages")
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.isClaudeInstalled.collectLatest { isInstalled ->
                if (!isInstalled) {
                    statusText.visibility = View.VISIBLE
                    statusText.text = "Claude CLI not installed. Run: npm install -g @anthropic-ai/claude-code"
                    sendButton.isEnabled = false
                } else {
                    statusText.visibility = View.GONE
                    sendButton.isEnabled = true
                }
            }
        }
    }

    private fun sendMessage() {
        val message = inputField.text.toString().trim()
        val hasPendingImages = viewModel.pendingImages.value.isNotEmpty()
        if (message.isNotEmpty() || hasPendingImages) {
            // Track message for quick send candidates
            if (message.isNotEmpty()) {
                quickSendManager.trackMessage(message)
            }
            viewModel.sendMessage(message, isLastInputFromVoice)
            inputField.text.clear()
            isLastInputFromVoice = false
            // Refresh candidates if keyboard is still visible
            if (isKeyboardVisible) {
                showQuickSendCandidates()
            }
        }
    }

    /**
     * Update send button icon and state based on processing state and input text.
     * Shows stop icon (square) when processing and input is empty.
     * Shows send icon when not processing or input has text.
     */
    private fun updateSendButtonState() {
        val isProcessing = viewModel.isProcessing.value
        val inputEmpty = inputField.text.toString().trim().isEmpty()
        val hasPendingImages = viewModel.pendingImages.value.isNotEmpty()

        isStopMode = isProcessing && inputEmpty && !hasPendingImages

        if (isStopMode) {
            sendButton.setImageResource(R.drawable.ic_stop)
            sendButton.isEnabled = true
        } else {
            sendButton.setImageResource(android.R.drawable.ic_menu_send)
            // Enable send button only if there's content to send and not processing
            sendButton.isEnabled = !isProcessing || (!inputEmpty || hasPendingImages)
        }
    }

    /**
     * Add a pending image from camera or gallery.
     * Called from MainPagerActivity after camera result.
     */
    fun addPendingImage(uri: Uri) {
        viewModel.addPendingImage(uri)
    }

    /**
     * Append QR code text to the input field.
     * Called from MainPagerActivity after QR scan result.
     */
    fun appendQrText(text: String) {
        val currentText = inputField.text.toString()
        val newText = if (currentText.isEmpty()) text else currentText + " " + text
        inputField.setText(newText)
        inputField.setSelection(newText.length)
        inputField.requestFocus()
    }

    /**
     * Update the pending images preview area.
     */
    private fun updatePendingImagesView(images: List<MessageImage>) {
        pendingImagesContainer.removeAllViews()

        if (images.isEmpty()) {
            pendingImagesScroll.visibility = View.GONE
            return
        }

        pendingImagesScroll.visibility = View.VISIBLE

        images.forEach { image ->
            val itemView = LayoutInflater.from(requireContext())
                .inflate(R.layout.item_pending_image, pendingImagesContainer, false)

            val imageView = itemView.findViewById<ImageView>(R.id.pending_image)
            val removeButton = itemView.findViewById<ImageButton>(R.id.btn_remove_image)

            imageView.setImageURI(image.uri)

            removeButton.setOnClickListener {
                viewModel.removePendingImage(image.id)
            }

            pendingImagesContainer.addView(itemView)
        }
    }

    /**
     * Show history panel (right side, 70% width).
     * Public to allow calling from MainPagerActivity menu.
     */
    fun showConversationHistoryDialog() {
        showHistoryPanel()
    }

    private fun showHistoryPanel() {
        historyPanelContainer.visibility = View.VISIBLE

        // Load conversations
        viewLifecycleOwner.lifecycleScope.launch {
            val conversations = conversationManager.getConversations()
            val stats = conversationManager.getStorageStats()

            conversationAdapter.submitList(conversations)

            if (conversations.isEmpty()) {
                historyEmptyText.visibility = View.VISIBLE
                historyList.visibility = View.GONE
            } else {
                historyEmptyText.visibility = View.GONE
                historyList.visibility = View.VISIBLE
            }

            val sizeKb = stats.totalSizeBytes / 1024
            historyStats.text = "${stats.conversationCount} conversations · ${sizeKb}KB"
        }

        // Animate panel slide in from right
        historyPanel.translationX = historyPanel.width.toFloat()
        historyPanel.animate()
            .translationX(0f)
            .setDuration(200)
            .start()

        historyDimOverlay.alpha = 0f
        historyDimOverlay.animate()
            .alpha(1f)
            .setDuration(200)
            .start()
    }

    /**
     * Update UI based on edit mode selection count.
     */
    private fun updateEditModeUI(selectedCount: Int) {
        if (conversationAdapter.isEditMode) {
            btnDeleteSelected.visibility = View.VISIBLE
            btnNewChat.visibility = View.GONE
            btnDeleteSelected.isEnabled = selectedCount > 0
            btnDeleteSelected.alpha = if (selectedCount > 0) 1.0f else 0.5f
        } else {
            btnDeleteSelected.visibility = View.GONE
            btnNewChat.visibility = View.VISIBLE
        }
    }

    /**
     * Exit edit mode and reset UI.
     */
    private fun exitEditMode() {
        conversationAdapter.exitEditMode()
        updateEditModeUI(0)
    }

    /**
     * Show confirmation dialog before deleting selected conversations.
     */
    private fun showDeleteConfirmDialog() {
        val count = conversationAdapter.getSelectedCount()
        if (count == 0) return

        AlertDialog.Builder(requireContext())
            .setTitle("Delete Conversations")
            .setMessage("Are you sure you want to delete $count conversation(s)?\n\nThis action cannot be undone.")
            .setPositiveButton("Delete") { _, _ ->
                deleteSelectedConversations()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /**
     * Delete selected conversations and refresh list.
     */
    private fun deleteSelectedConversations() {
        val selectedIds = conversationAdapter.getSelectedIds()
        if (selectedIds.isEmpty()) return

        viewLifecycleOwner.lifecycleScope.launch {
            var deletedCount = 0
            for (sessionId in selectedIds) {
                if (conversationManager.deleteConversation(sessionId)) {
                    deletedCount++
                }
            }
            exitEditMode()
            refreshHistoryPanel()
            Toast.makeText(requireContext(), "Deleted $deletedCount conversation(s)", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Show dialog to edit conversation title.
     */
    private fun showEditTitleDialog(conversation: com.anthroid.claude.ConversationManager.Conversation) {
        val input = android.widget.EditText(requireContext()).apply {
            setText(conversation.title)
            setSelection(text.length)
            setPadding(48, 32, 48, 32)
            hint = "Enter title"
        }

        AlertDialog.Builder(requireContext())
            .setTitle("Edit Title")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val newTitle = input.text.toString().trim()
                if (newTitle.isNotEmpty()) {
                    conversationManager.setCustomTitle(conversation.sessionId, newTitle)
                    // Refresh the conversation list
                    refreshHistoryPanel()
                    Toast.makeText(requireContext(), "Title updated", Toast.LENGTH_SHORT).show()
                }
            }
            .setNeutralButton("Reset") { _, _ ->
                conversationManager.setCustomTitle(conversation.sessionId, null)
                refreshHistoryPanel()
                Toast.makeText(requireContext(), "Title reset to default", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()

        // Show keyboard
        input.requestFocus()
        input.postDelayed({
            val imm = requireContext().getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            imm.showSoftInput(input, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }, 200)
    }

    /**
     * Refresh the history panel with updated conversation list.
     */
    private fun refreshHistoryPanel() {
        viewLifecycleOwner.lifecycleScope.launch {
            val conversations = conversationManager.getConversations()
            conversationAdapter.submitList(conversations)
        }
    }

    private fun hideHistoryPanel() {
        // Exit edit mode when closing panel
        if (conversationAdapter.isEditMode) {
            exitEditMode()
        }
        // Animate panel slide out to right
        historyPanel.animate()
            .translationX(historyPanel.width.toFloat())
            .setDuration(200)
            .start()

        historyDimOverlay.animate()
            .alpha(0f)
            .setDuration(200)
            .withEndAction {
                historyPanelContainer.visibility = View.GONE
            }
            .start()
    }

    /**
     * Show dialog to configure API key for Android tools support.
     */
    fun showApiConfigDialog() {
        val input = EditText(requireContext()).apply {
            hint = "sk-ant-api03-..."
            setPadding(48, 32, 48, 32)
        }

        AlertDialog.Builder(requireContext())
            .setTitle("Configure Claude API")
            .setMessage("Enter your Anthropic API key to enable Android tools (notification, location, calendar, etc.)")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                configureApiFromPrefs()
                viewModel.checkClaudeInstallation()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ── Remote Agent View ──────────────────────────────────────────────

    private val sshTmuxClient = SshTmuxClient()

    private fun showRemoteSessionsDialog(hostname: String?) {
        val cache = com.anthroid.remote.RemoteSessionCache(requireContext())
        val cached = hostname?.let { cache.load(it) }
        val cachedDialog = cached?.let { showSessionListDialog(it, hostname) }
        cachedDialog?.first?.setTitle("tmux sessions on $hostname (cached, refreshing...)")
        val progressDialog = if (cachedDialog == null) AlertDialog.Builder(requireContext())
            .setTitle("Discovering remote agents...")
            .setView(ProgressBar(requireContext()).apply {
                setPadding(48, 48, 48, 48)
            })
            .setCancelable(true)
            .show() else null
        var dismissed = false
        (cachedDialog?.first ?: progressDialog)?.setOnDismissListener { dismissed = true }

        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val sessions = if (hostname != null) {
                    // SSH mode: list tmux sessions on hostname
                    sshTmuxClient.listSessions(hostname)
                } else {
                    // OpenClaw mode: list gateway sessions
                    val manager = GatewayForegroundService.instance?.gatewayManager
                    if (manager?.isConnected?.value != true) {
                        throw IllegalStateException("Gateway not connected")
                    }
                    manager.listSessions()
                }

                if (hostname != null) cache.save(hostname, sessions)
                if (dismissed) return@launch
                if (cachedDialog != null) {
                    cachedDialog.second.setNotifyOnChange(false)
                    cachedDialog.second.clear()
                    cachedDialog.second.addAll(sessions)
                    cachedDialog.second.notifyDataSetChanged()
                    cachedDialog.first.setTitle("tmux sessions on $hostname${if (sessions.isEmpty()) " (no sessions)" else ""}")
                    return@launch
                }
                progressDialog?.dismiss()

                if (sessions.isEmpty()) {
                    Toast.makeText(requireContext(),
                        if (hostname != null) "No tmux sessions found on $hostname"
                        else "No gateway sessions found",
                        Toast.LENGTH_SHORT).show()
                    return@launch
                }

                showSessionListDialog(sessions, hostname)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                progressDialog?.dismiss()
                cachedDialog?.first?.setTitle("tmux sessions on $hostname (cached, refresh failed)")
                Log.w(TAG, "Failed to list remote sessions: ${e.message}")
                if (!dismissed || cachedDialog == null) {
                    Toast.makeText(requireContext(), "Error: ${e.message}", Toast.LENGTH_LONG).show()
                }
            } finally {
                progressDialog?.dismiss()
            }
        }
    }

    private fun showSessionListDialog(sessions: List<RemoteSessionInfo>, hostname: String?): Pair<AlertDialog, ArrayAdapter<RemoteSessionInfo>> {
        val title = if (hostname != null) "tmux sessions on $hostname" else "Gateway sessions"
        val adapter = object : ArrayAdapter<RemoteSessionInfo>(requireContext(), 0, sessions.toMutableList()) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val density = resources.displayMetrics.density
                val row = (convertView as? LinearLayout) ?: LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding((16 * density).toInt(), (4 * density).toInt(), (16 * density).toInt(), (4 * density).toInt())
                    addView(ImageView(context).apply {
                        id = android.R.id.icon
                        layoutParams = LinearLayout.LayoutParams((32 * density).toInt(), (32 * density).toInt()).apply {
                            rightMargin = (8 * density).toInt()
                        }
                        setPadding((5 * density).toInt(), (5 * density).toInt(), (5 * density).toInt(), (5 * density).toInt())
                    })
                    addView(TextView(context).apply {
                        id = android.R.id.text1
                        textSize = 14f
                        setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    })
                }
                val session = getItem(position)!!
                val icon = row.findViewById<ImageView>(android.R.id.icon)
                val text = row.findViewById<TextView>(android.R.id.text1)
                val elapsed = if (session.lastActivity > 0) {
                    val ago = (System.currentTimeMillis() - session.lastActivity) / 1000
                    when {
                        ago < 60 -> "${ago}s ago"
                        ago < 3600 -> "${ago / 60}m ago"
                        else -> "${ago / 3600}h ago"
                    }
                } else ""
                val agentSuffix = session.agentId?.let { " [$it]" } ?: ""
                text.text = "[${session.sourceTag}] ${session.label}$agentSuffix${if (elapsed.isNotEmpty()) " — $elapsed" else ""}"

                if (session.source == RemoteSessionInfo.Source.SSH_TMUX && hostname != null) {
                    icon.setImageResource(R.drawable.ic_termux_notification)
                    icon.setColorFilter(ContextCompat.getColor(context, R.color.text_primary))
                    icon.visibility = View.VISIBLE
                    icon.isClickable = true
                    icon.setOnClickListener {
                        openSshTmuxTerminal(hostname, session)
                    }
                } else {
                    icon.setImageDrawable(null)
                    icon.visibility = View.GONE
                    icon.setOnClickListener(null)
                    icon.isClickable = false
                }
                return row
            }
        }

        val dialog = AlertDialog.Builder(requireContext())
            .setTitle(title)
            .setAdapter(adapter) { _, which ->
                adapter.getItem(which)?.let { openRemoteAgentView(it) }
            }
            .setNegativeButton("Cancel", null)
            .show()
        return dialog to adapter
    }

    private fun openSshTmuxTerminal(hostname: String, session: RemoteSessionInfo) {
        if (!SshTmuxClient.isSafeHostname(hostname) || !SshTmuxClient.isSafeSession(session.sessionKey)) {
            Toast.makeText(requireContext(), "Unsafe SSH or tmux session name", Toast.LENGTH_LONG).show()
            return
        }
        val command = "exec ssh -t $hostname 'tmux a -t ${session.sessionKey}'"
        val intent = Intent(requireContext(), TermuxActivity::class.java).apply {
            putExtra(TermuxActivity.EXTRA_INITIAL_COMMAND, command)
            putExtra(TermuxActivity.EXTRA_INITIAL_SESSION_NAME, "ssh:${session.sessionKey}")
            putExtra(TermuxActivity.EXTRA_RETURN_TO_CHAT_ON_BACK, true)
        }
        startActivity(intent)
    }

    /**
     * Open one askbox thread in the conversation view (from the conversation list
     * or a notification tap). The thread id is a UUID and its label is `host/tmux`.
     */
    /** One line of the `/askbox` list: a watch header, or one of its agents. */
    private sealed class AskboxRow {
        data class Watch(val host: String, val lastSeenMs: Long?) : AskboxRow()
        data class Agent(
            val threadId: String,
            val label: String,
            val lastAtMs: Long,
            val lastSeq: Int,
            val unread: Int,
        ) : AskboxRow()
    }

    private fun elapsedShort(ms: Long): String {
        val seconds = (ms / 1000).coerceAtLeast(0)
        return when {
            seconds < 60 -> "${seconds}s ago"
            seconds < 3600 -> "${seconds / 60}m ago"
            seconds < 86400 -> "${seconds / 3600}h ago"
            else -> "${seconds / 86400}d ago"
        }
    }

    /**
     * `/askbox`: every watch that recently polled, how long ago it did, and the
     * agent threads it runs (newest activity first). Tapping an agent opens its
     * conversation. The list comes from `/v1/watches`; the unread counts are
     * local, since the server does not track device reads per thread.
     */
    private fun showAskboxWatchesDialog() {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(requireContext())
        val url = prefs.getString(GatewayForegroundService.PREF_ASKBOX_URL, null)?.trim()
        val token = prefs.getString(GatewayForegroundService.PREF_ASKBOX_DEVICE_TOKEN, null)?.trim()
        if (url.isNullOrEmpty() || token.isNullOrEmpty()) {
            Toast.makeText(requireContext(), "Askbox is not configured (/set-askbox-token)", Toast.LENGTH_LONG).show()
            return
        }
        val progress = AlertDialog.Builder(requireContext())
            .setTitle("Loading askbox watches...")
            .setView(ProgressBar(requireContext()).apply { setPadding(48, 48, 48, 48) })
            .setCancelable(true)
            .show()
        var dismissed = false
        progress.setOnDismissListener { dismissed = true }

        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val payload = com.anthroid.askbox.AskboxClient.create(requireContext(), url, token).watches()
                if (dismissed) return@launch
                progress.dismiss()

                val now = payload.optLong("now", System.currentTimeMillis())
                val unreadByThread = mutableMapOf<String, Int>()
                val history = com.anthroid.askbox.AskboxHistory(requireContext())
                try {
                    history.threads().forEach { unreadByThread[it.id] = it.unread }
                } finally {
                    history.close()
                }

                val rows = mutableListOf<AskboxRow>()
                val watches = payload.optJSONArray("watches")
                for (i in 0 until (watches?.length() ?: 0)) {
                    val watch = watches!!.optJSONObject(i) ?: continue
                    val host = watch.optString("host").ifEmpty { "(unknown)" }
                    val seen = watch.optLong("lastSeenMs", 0L)
                    rows.add(AskboxRow.Watch(host, seen.takeIf { it > 0 }))
                    val agents = watch.optJSONArray("agents")
                    for (j in 0 until (agents?.length() ?: 0)) {
                        val agent = agents!!.optJSONObject(j) ?: continue
                        val threadId = agent.optString("id")
                        if (threadId.isEmpty()) continue
                        rows.add(
                            AskboxRow.Agent(
                                threadId = threadId,
                                label = agent.optString("label").ifEmpty { threadId },
                                lastAtMs = agent.optLong("last_at_ms", 0L),
                                lastSeq = agent.optInt("last_seq", 0),
                                unread = unreadByThread[threadId] ?: 0,
                            )
                        )
                    }
                }
                if (rows.isEmpty()) {
                    Toast.makeText(requireContext(), "No watches yet", Toast.LENGTH_SHORT).show()
                    return@launch
                }
                showAskboxWatchesList(rows, now)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                progress.dismiss()
                Log.w(TAG, "Failed to load askbox watches: ${e.message}")
                if (!dismissed) {
                    Toast.makeText(requireContext(), "Error: ${e.message}", Toast.LENGTH_LONG).show()
                }
            } finally {
                progress.dismiss()
            }
        }
    }

    private fun showAskboxWatchesList(rows: List<AskboxRow>, now: Long) {
        val density = resources.displayMetrics.density
        val ctx = requireContext()
        val adapter = object : BaseAdapter() {
            override fun getCount() = rows.size
            override fun getItem(position: Int): Any = rows[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun isEnabled(position: Int) = rows[position] is AskboxRow.Agent

            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val text = (convertView as? TextView) ?: TextView(ctx).apply {
                    textSize = 14f
                    setPadding((16 * density).toInt(), (6 * density).toInt(), (16 * density).toInt(), (6 * density).toInt())
                }
                when (val row = rows[position]) {
                    is AskboxRow.Watch -> {
                        val ago = row.lastSeenMs?.let { elapsedShort(now - it) } ?: "never"
                        text.text = "${row.host}  ·  polled $ago"
                        text.setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
                        text.setTypeface(null, android.graphics.Typeface.BOLD)
                        text.setBackgroundColor(ContextCompat.getColor(ctx, R.color.remote_header_bg))
                    }
                    is AskboxRow.Agent -> {
                        val ago = if (row.lastAtMs > 0) elapsedShort(now - row.lastAtMs) else "no messages"
                        val unread = if (row.unread > 0) "  ·  ${row.unread} unread" else ""
                        val name = row.label.substringAfter('/', row.label)
                        text.text = "    $name  ·  $ago$unread"
                        text.setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
                        text.setTypeface(null, android.graphics.Typeface.NORMAL)
                        text.setBackgroundColor(android.graphics.Color.TRANSPARENT)
                    }
                }
                return text
            }
        }
        AlertDialog.Builder(requireContext())
            .setTitle("Askbox watches")
            .setAdapter(adapter) { _, which ->
                (rows.getOrNull(which) as? AskboxRow.Agent)?.let { openAskboxThread(it.threadId, it.label) }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    fun openAskboxThread(threadId: String, label: String) {
        val session = RemoteSessionInfo(
            sessionKey = threadId,
            displayName = label,
            lastActivity = System.currentTimeMillis(),
            status = "active",
            source = RemoteSessionInfo.Source.ASKBOX,
        )
        openRemoteAgentView(session)
    }

    private fun openRemoteAgentView(session: RemoteSessionInfo) {
        // Disable outer input while remote agent is open
        inputField.isEnabled = false

        val fragment = RemoteAgentFragment.newInstance(session)
        parentFragmentManager.beginTransaction()
            .add(R.id.fragment_container, fragment, REMOTE_AGENT_TAG)
            .addToBackStack(REMOTE_AGENT_TAG)
            .commit()

        // Re-enable input when remote agent is popped (remove first to avoid duplicates)
        parentFragmentManager.removeOnBackStackChangedListener(remoteAgentBackStackListener)
        parentFragmentManager.addOnBackStackChangedListener(remoteAgentBackStackListener)
    }

    private val remoteAgentBackStackListener = object : androidx.fragment.app.FragmentManager.OnBackStackChangedListener {
        override fun onBackStackChanged() {
            if (view == null) return
            if (!parentFragmentManager.fragments.any { it is RemoteAgentFragment }) {
                inputField.isEnabled = true
                parentFragmentManager.removeOnBackStackChangedListener(this)
            }
        }
    }


}
