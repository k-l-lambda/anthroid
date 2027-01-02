package com.anthroid.main

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import android.os.IBinder
import android.util.Log
import android.view.Menu
import android.view.MenuItem
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import com.anthroid.R
import com.anthroid.app.TermuxActivity
import com.anthroid.accessibility.ScreenAutomationOverlay
import com.anthroid.app.TermuxService
import com.anthroid.app.activities.SettingsActivity
import com.anthroid.claude.AskUserQuestionActivity
import com.anthroid.claude.CameraCaptureActivity
import com.anthroid.claude.DebugReceiver
import com.anthroid.claude.TerminalCommandBridge
import com.anthroid.gateway.GatewayAnswerMapper
import com.anthroid.gateway.GatewayForegroundService
import com.anthroid.gateway.GatewayNotice
import com.anthroid.gateway.GatewayNotificationHelper
import com.anthroid.gateway.GatewayManager
import com.anthroid.gateway.NoticeStore
import com.anthroid.terminal.TerminalSession
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * Main activity that hosts ClaudeFragment as the default screen.
 * Terminal and Settings accessible via ActionBar menu.
 * Also binds to TermuxService to enable terminal command bridge for Claude.
 */
class MainPagerActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "MainPagerActivity"
        private const val PREF_BG_ACTIVITY_PROMPT_OFF = "bg_activity_prompt_off"
        private const val PREF_ASKBOX_BATTERY_PROMPT_SHOWN = "askbox_battery_prompt_shown"
    }

    private var termuxService: TermuxService? = null
    private var serviceBound = false
    // Cancelled and restarted because onCreateOptionsMenu runs again on every invalidate.
    private var noticeBadgeJob: Job? = null

    // Permission request launcher
    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        permissions.entries.forEach { (permission, granted) ->
            Log.d(TAG, "Permission $permission: ${if (granted) "granted" else "denied"}")
        }
    }

    // Camera activity launcher
    private val cameraLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            @Suppress("DEPRECATION")
            val imageUri = result.data?.getParcelableExtra<Uri>(CameraCaptureActivity.EXTRA_IMAGE_URI)
            val qrText = result.data?.getStringExtra(CameraCaptureActivity.EXTRA_QR_TEXT)
            val fragment = supportFragmentManager.findFragmentById(R.id.fragment_container)
            if (fragment is ClaudeFragment) {
                if (imageUri != null) {
                    Log.d(TAG, "Camera result: $imageUri")
                    fragment.addPendingImage(imageUri)
                } else if (qrText != null) {
                    Log.d(TAG, "QR scan result: " + qrText.take(50) + "...")
                    fragment.appendQrText(qrText)
                }
            }
        }
    }

    // Required permissions for Android tools
    private fun getRequiredPermissions(): Array<String> {
        val permissions = mutableListOf<String>()

        // Notification permission (Android 13+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        // Location permissions
        permissions.add(Manifest.permission.ACCESS_FINE_LOCATION)
        permissions.add(Manifest.permission.ACCESS_COARSE_LOCATION)

        // Calendar permissions
        permissions.add(Manifest.permission.READ_CALENDAR)
        permissions.add(Manifest.permission.WRITE_CALENDAR)

        // SMS permission (read by terminal scripts via com.anthroid.sms)
        permissions.add(Manifest.permission.READ_SMS)

        // Media permissions (Android 13+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.READ_MEDIA_IMAGES)
            permissions.add(Manifest.permission.READ_MEDIA_VIDEO)
            permissions.add(Manifest.permission.READ_MEDIA_AUDIO)
        } else {
            permissions.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            permissions.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }

        return permissions.toTypedArray()
    }

    private fun checkAndRequestPermissions() {
        val permissionsToRequest = getRequiredPermissions().filter { permission ->
            ContextCompat.checkSelfPermission(this, permission) != PackageManager.PERMISSION_GRANTED
        }.toTypedArray()

        if (permissionsToRequest.isNotEmpty()) {
            Log.d(TAG, "Requesting permissions: ${permissionsToRequest.joinToString()}")
            permissionLauncher.launch(permissionsToRequest)
        } else {
            Log.d(TAG, "All permissions already granted")
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            Log.d(TAG, "TermuxService connected")
            val binder = service as? TermuxService.LocalBinder
            termuxService = binder?.service

            termuxService?.let { svc ->
                // Register terminal command bridge
                TerminalCommandBridge.register(svc, ::getCurrentSession)

                // Ensure at least one session exists for command execution
                if (svc.termuxSessions.isEmpty()) {
                    Log.d(TAG, "No terminal sessions, creating one for Claude")
                    val termuxSession = svc.createTermuxSession(null, null, null, null, false, "claude-session")
                    // Force-initialize emulator with default dimensions (80x24)
                    // Without this, the emulator stays null until a TerminalView is attached
                    termuxSession?.terminalSession?.let { ts ->
                        if (ts.emulator == null) {
                            Log.d(TAG, "Initializing terminal emulator with default 80x24")
                            ts.updateSize(80, 24, 0, 0)
                        }
                    }
                    Log.d(TAG, "Terminal session created and initialized")
                } else {
                    // Ensure existing session has emulator initialized
                    svc.termuxSessions.firstOrNull()?.terminalSession?.let { ts ->
                        if (ts.emulator == null) {
                            Log.d(TAG, "Initializing existing session emulator with default 80x24")
                            ts.updateSize(80, 24, 0, 0)
                        }
                    }
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.d(TAG, "TermuxService disconnected")
            TerminalCommandBridge.unregister()
            termuxService = null
        }
    }

    /**
     * Get current/first available terminal session for command execution.
     */
    private fun getCurrentSession(): TerminalSession? {
        val service = termuxService ?: return null
        val sessions = service.termuxSessions
        return if (sessions.isNotEmpty()) {
            sessions[0].terminalSession
        } else {
            null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Check if bootstrap is needed - redirect to Terminal if so
        val binDir = java.io.File("/data/data/com.anthroid/files/usr/bin")
        val bashBinary = java.io.File(binDir, "bash")
        if (!binDir.exists() || !bashBinary.exists()) {
            Log.d(TAG, "Bootstrap not complete, redirecting to Terminal")
            startActivity(Intent(this, TermuxActivity::class.java))
            finish()
            return
        }

        setContentView(R.layout.activity_main_pager)
        
        // Check and request required permissions for Android tools
        checkAndRequestPermissions()
        
        // Bind to TermuxService early and keep it bound
        bindTermuxService()

        // Load ClaudeFragment if not already present
        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(R.id.fragment_container, ClaudeFragment.newInstance())
                .commit()
        }

        // Handle notification deep-link
        handleNotificationDeepLink(intent)

        // Offer the OEM background-activity exemption once the gateway connection has
        // been lost to a background freeze (see GatewaySession liveness watchdog).
        lifecycleScope.launchWhenResumed {
            GatewayManager.backgroundStallMs.collect { gapMs ->
                if (gapMs != null) {
                    GatewayManager.backgroundStallMs.value = null
                    maybePromptBackgroundActivity(gapMs)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
    }

    override fun onStop() {
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        ScreenAutomationOverlay.isAppInForeground = true
        // Clear gateway message notifications when user returns to app
        GatewayForegroundService.instance?.notificationHelper?.clearAll()
        // Clear direct Claude response notification
        NotificationManagerCompat.from(this).cancel(49999)
        // If an askbox conversation is the one on screen, its alert is stale.
        GatewayForegroundService.askboxFocusedThread?.let {
            GatewayForegroundService.cancelAskboxNotification(this, it)
        }
        maybePromptAskboxBatteryExemption()
    }

    /**
     * askbox only receives while its foreground service survives. Doze and OEM
     * battery managers can still stop it, so ask once for the exemption — and
     * keep the service (and its alarm) armed either way.
     */
    private fun maybePromptAskboxBatteryExemption() {
        if (!com.anthroid.askbox.AskboxKeepAlive.isEnabled(this)) return
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(this)
        if (prefs.getBoolean(PREF_ASKBOX_BATTERY_PROMPT_SHOWN, false)) return
        val power = getSystemService(android.os.PowerManager::class.java)
        if (power?.isIgnoringBatteryOptimizations(packageName) == true) return
        prefs.edit().putBoolean(PREF_ASKBOX_BATTERY_PROMPT_SHOWN, true).apply()
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Let askbox receive in the background")
            .setMessage(
                "askbox keeps polling through a foreground service. Battery " +
                    "optimisation can still stop it while the screen is off, which " +
                    "delays or loses messages.\n\nAllow Anthroid to run without " +
                    "battery restrictions to keep receiving agent replies."
            )
            .setPositiveButton("Allow") { _, _ ->
                try {
                    startActivity(
                        Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                            .setData(Uri.fromParts("package", packageName, null))
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "Cannot open battery settings: ${e.message}")
                }
                // Whatever the user answers, keep the wake-up alarm armed.
                com.anthroid.askbox.AskboxKeepAlive.scheduleAlarm(this)
            }
            .setNegativeButton("Not now", null)
            .show()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        intent?.let { handleNotificationDeepLink(it) }
    }

    private fun handleNotificationDeepLink(intent: Intent) {
        // A tap on an askbox question notification opens the question dialog.
        val askboxQuestionId = intent.getStringExtra("askbox_question_id")
        if (askboxQuestionId != null) {
            intent.removeExtra("askbox_question_id")
            intent.removeExtra("askbox_thread_id")
            openAskboxQuestion(askboxQuestionId)
            return
        }
        // An askbox thread tap (from the conversation list or its notification)
        // opens that thread in the remote-agent conversation view.
        val askboxThreadId = intent.getStringExtra("askbox_thread_id")
        if (askboxThreadId != null) {
            intent.removeExtra("askbox_thread_id")
            val label = intent.getStringExtra("askbox_thread_label") ?: askboxThreadId
            val fragment = supportFragmentManager.findFragmentById(R.id.fragment_container)
            if (fragment is ClaudeFragment) {
                fragment.openAskboxThread(askboxThreadId, label)
            }
            return
        }
        // A question tap takes priority: an agent is blocked on it. Consume the extra
        // so a configuration change or a later onNewIntent cannot reopen the dialog.
        val questionId = intent.getStringExtra(GatewayNotificationHelper.EXTRA_QUESTION_ID)
        if (questionId != null) {
            intent.removeExtra(GatewayNotificationHelper.EXTRA_QUESTION_ID)
            // Opening it from the shade counts as reading it, same as opening from the list.
            NoticeStore.get(this).markReadByQuestionId(questionId)
            openGatewayQuestion(questionId)
            return
        }
        // A session-less notification (notification.push) carries its own text, because
        // there is no session to open. Show it rather than deep-linking nowhere.
        val noticeId = intent.getStringExtra(GatewayNotificationHelper.EXTRA_NOTICE_ID)
        intent.removeExtra(GatewayNotificationHelper.EXTRA_NOTICE_ID)
        val notice = GatewayNotificationHelper.consumeStandaloneNotice(intent)
        if (notice != null) {
            val store = NoticeStore.get(this)
            // Notifications posted before the id extra existed fall back to a content match.
            if (noticeId != null) store.markRead(noticeId) else store.markReadMatching(notice)
            showGatewayNotice(notice)
            return
        }
        val sessionKey = intent.getStringExtra(GatewayNotificationHelper.EXTRA_SESSION_KEY)
        if (sessionKey != null) {
            val canonicalSessionKey = GatewayManager.canonicalSessionKey(sessionKey)
            Log.d(TAG, "Notification deep-link to session: $sessionKey -> $canonicalSessionKey")
            GatewayForegroundService.instance?.notificationHelper?.clearSession(sessionKey)
            DebugReceiver.emitOpenRemoteSession(canonicalSessionKey)
        }
    }

    /**
     * ColorOS / OxygenOS / realme UI (Hans) freeze background apps even when they run a
     * foreground service, which cuts the gateway connection. The exemption is per app:
     * App info > Battery usage > "Allow background activity". There is no API to read
     * it, so prompt after an observed stall, at most until the user opts out.
     */
    private fun maybePromptBackgroundActivity(gapMs: Long) {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(this)
        if (prefs.getBoolean(PREF_BG_ACTIVITY_PROMPT_OFF, false)) return
        if (!hasOplusBatteryManager()) {
            Log.i(TAG, "Background stall of ${gapMs / 1000}s; no known OEM exemption page to offer")
            return
        }
        val gap = if (gapMs < 120_000) "${gapMs / 1000} s" else "${gapMs / 60_000} min"
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Gateway was paused in the background")
            .setMessage(
                "The system stopped Anthroid for $gap while it was in the background, " +
                    "so the gateway connection dropped and agent questions or messages " +
                    "could be missed.\n\nTo keep it connected, open App info, tap " +
                    "\"Battery usage\" and choose \"Allow background activity\"."
            )
            .setPositiveButton("Open App info") { _, _ ->
                try {
                    startActivity(
                        Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                            .setData(Uri.fromParts("package", packageName, null))
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "Cannot open App info: ${e.message}")
                }
            }
            .setNeutralButton("Don't ask again") { _, _ ->
                prefs.edit().putBoolean(PREF_BG_ACTIVITY_PROMPT_OFF, true).apply()
            }
            .setNegativeButton("Later", null)
            .show()
    }

    private fun hasOplusBatteryManager(): Boolean = try {
        packageManager.getPackageInfo("com.oplus.battery", 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    /**
     * Render a session-less gateway notification. The text arrived with the
     * notification itself, so nothing is fetched and this works offline.
     */
    private fun showGatewayNotice(notice: GatewayNotice) {
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(notice.displayTitle())
            .setMessage(notice.body)
            .setPositiveButton(android.R.string.ok, null)
            .show()
        // AppCompat's DialogTitle is single-line, then two lines, then ellipsized, which
        // hides the trailing send time of a long title. Let the title wrap in full.
        dialog.findViewById<android.widget.TextView>(androidx.appcompat.R.id.alertTitle)?.apply {
            isSingleLine = false
            maxLines = Int.MAX_VALUE
            ellipsize = null
        }
    }

    // askbox question opened from its notification (or the conversation list).
    private var activeAskboxQuestionId: String? = null

    private val askboxQuestionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val questionId = activeAskboxQuestionId
        activeAskboxQuestionId = null
        if (questionId == null) return@registerForActivityResult
        if (result.resultCode == RESULT_OK) {
            val answersJson = result.data?.getStringExtra(AskUserQuestionActivity.EXTRA_ANSWERS_JSON)
            if (answersJson != null) submitAskboxAnswer(questionId, answersJson)
        }
    }

    /** Open a pending askbox question in the same dialog the gateway questions use. */
    private fun openAskboxQuestion(questionId: String) {
        val history = com.anthroid.askbox.AskboxHistory(this)
        val message = try { history.messageById(questionId) } finally { history.close() }
        if (message == null || !message.isQuestion || !message.awaitsAnswer()) {
            Log.i(TAG, "askbox question $questionId is no longer pending")
            android.widget.Toast.makeText(
                this, "That question is no longer waiting for an answer", android.widget.Toast.LENGTH_SHORT
            ).show()
            return
        }
        GatewayForegroundService.cancelAskboxNotification(this, message.sessionId)
        activeAskboxQuestionId = questionId
        val intent = Intent(this, AskUserQuestionActivity::class.java).apply {
            putExtra(AskUserQuestionActivity.EXTRA_QUESTIONS_JSON, com.anthroid.askbox.AskboxMessage.questionsJson(message))
            putExtra(AskUserQuestionActivity.EXTRA_TOOL_ID, questionId)
            putExtra(AskUserQuestionActivity.EXTRA_SENT_AT_MS, message.createdAtMs)
            putExtra("IS_MCP_MODE", false)
        }
        try {
            askboxQuestionLauncher.launch(intent)
        } catch (e: Exception) {
            activeAskboxQuestionId = null
            Log.e(TAG, "Failed to open askbox question $questionId", e)
        }
    }

    private fun submitAskboxAnswer(questionId: String, answersJson: String) {
        val history = com.anthroid.askbox.AskboxHistory(this)
        val message = try { history.messageById(questionId) } finally { history.close() }
        if (message == null) return
        val parsed = com.anthroid.askbox.AskboxAnswer.fromDialog(message, answersJson) ?: return
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(this)
        val url = prefs.getString(GatewayForegroundService.PREF_ASKBOX_URL, null)?.trim()
        val token = prefs.getString(GatewayForegroundService.PREF_ASKBOX_DEVICE_TOKEN, null)?.trim()
        if (url.isNullOrEmpty() || token.isNullOrEmpty()) return
        lifecycleScope.launch {
            runCatching {
                com.anthroid.askbox.AskboxClient.create(this@MainPagerActivity, url, token)
                    .answer(questionId, parsed.first, parsed.second)
            }.onSuccess { Log.i(TAG, "Answered askbox question $questionId") }
                .onFailure { Log.w(TAG, "askbox answer failed: ${it.message}") }
        }
    }

    // Question id currently shown in AskUserQuestionActivity, so the result can be
    // routed back to the right gateway question.
    private var activeGatewayQuestionId: String? = null

    private val gatewayQuestionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val questionId = activeGatewayQuestionId
        activeGatewayQuestionId = null
        if (questionId == null) {
            Log.w(TAG, "Question result with no active question id")
            return@registerForActivityResult
        }
        val manager = GatewayForegroundService.instance?.gatewayManager
        if (manager == null) {
            Log.w(TAG, "Question result but gateway manager is gone; question $questionId left pending")
            return@registerForActivityResult
        }
        val answersJson = result.data?.getStringExtra(AskUserQuestionActivity.EXTRA_ANSWERS_JSON)
        if (result.resultCode == RESULT_OK && answersJson != null) {
            val answers = parseGatewayAnswers(questionId, answersJson, manager)
            if (answers == null) {
                Log.w(TAG, "Could not map answers for question $questionId")
                return@registerForActivityResult
            }
            lifecycleScope.launch {
                val ok = manager.resolveQuestion(questionId, answers)
                Log.i(TAG, "Answered gateway question $questionId: accepted=$ok")
                GatewayForegroundService.instance?.notificationHelper?.clearQuestion(questionId)
            }
        } else {
            // Dismissed without answering. Cancel explicitly so the asking agent is
            // released now instead of waiting out its full timeout.
            lifecycleScope.launch {
                manager.cancelQuestion(questionId)
                GatewayForegroundService.instance?.notificationHelper?.clearQuestion(questionId)
            }
        }
    }

    /**
     * Map AskUserQuestionActivity's answer shape (question text -> comma-joined
     * labels) onto the gateway's shape (questionId -> string[]).
     */
    private fun parseGatewayAnswers(
        questionId: String,
        answersJson: String,
        manager: GatewayManager,
    ): Map<String, List<String>>? {
        val pending = manager.getPendingQuestion(questionId) ?: return null
        return GatewayAnswerMapper.map(pending, answersJson)
    }

    /**
     * Open the question dialog for one gateway question. Re-reads the question from
     * the gateway when it is not in the local cache (cold start after a process
     * death, or a tap on a notification older than this process).
     */
    private fun openGatewayQuestion(questionId: String) {
        val manager = GatewayForegroundService.instance?.gatewayManager
        if (manager == null) {
            Log.w(TAG, "Cannot open question $questionId: gateway not running")
            android.widget.Toast.makeText(
                this, "Gateway not connected", android.widget.Toast.LENGTH_SHORT
            ).show()
            return
        }
        lifecycleScope.launch {
            val cached = manager.getPendingQuestion(questionId)
            val question = if (cached != null && !cached.isExpired()) {
                cached
            } else {
                manager.fetchQuestion(questionId)
            }
            GatewayForegroundService.instance?.notificationHelper?.clearQuestion(questionId)
            if (question == null) {
                Log.i(TAG, "Question $questionId is no longer pending")
                android.widget.Toast.makeText(
                    this@MainPagerActivity,
                    "That question is no longer waiting for an answer",
                    android.widget.Toast.LENGTH_LONG
                ).show()
                return@launch
            }
            activeGatewayQuestionId = questionId
            val intent = Intent(this@MainPagerActivity, AskUserQuestionActivity::class.java).apply {
                putExtra(AskUserQuestionActivity.EXTRA_QUESTIONS_JSON, question.questionsJson)
                putExtra(AskUserQuestionActivity.EXTRA_TOOL_ID, questionId)
                // Gateway creation time; a new gateway question always carries one.
                question.createdAtMs?.let {
                    putExtra(AskUserQuestionActivity.EXTRA_SENT_AT_MS, it)
                }
                putExtra("IS_MCP_MODE", false)
            }
            try {
                gatewayQuestionLauncher.launch(intent)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to launch question dialog for $questionId", e)
                activeGatewayQuestionId = null
            }
        }
    }

    override fun onPause() {
        super.onPause()
        ScreenAutomationOverlay.isAppInForeground = false
    }
    
    override fun onDestroy() {
        // Unbind from TermuxService only when activity is destroyed
        unbindTermuxService()
        super.onDestroy()
    }

    private fun bindTermuxService() {
        if (!serviceBound) {
            Log.d(TAG, "Binding to TermuxService")
            val intent = Intent(this, TermuxService::class.java)
            // Start service first to ensure it exists
            startService(intent)
            bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
            serviceBound = true
        }
    }

    private fun unbindTermuxService() {
        if (serviceBound) {
            Log.d(TAG, "Unbinding from TermuxService")
            TerminalCommandBridge.unregister()
            unbindService(serviceConnection)
            serviceBound = false
            termuxService = null
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_main, menu)
        // The bell is a custom action view so it can carry an unread dot; its click is
        // therefore wired here rather than through onOptionsItemSelected alone.
        menu.findItem(R.id.action_notices)?.actionView?.setOnClickListener {
            openNoticeList()
        }
        observeUnreadBadge(menu)
        return true
    }

    private fun openNoticeList() {
        startActivity(Intent(this, NoticeListActivity::class.java))
    }

    /**
     * Keep the bell dot in sync with the cache. repeatOnLifecycle stops the collector
     * while the activity is not started, so a push received in the background is picked
     * up when it resumes instead of becoming a leaked listener.
     */
    private fun observeUnreadBadge(menu: Menu) {
        noticeBadgeJob?.cancel()
        noticeBadgeJob = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                NoticeStore.get(this@MainPagerActivity).notices.collect { notices ->
                    val hasUnread = notices.any { !it.read }
                    menu.findItem(R.id.action_notices)?.actionView
                        ?.findViewById<View>(R.id.notices_action_dot)
                        ?.visibility = if (hasUnread) View.VISIBLE else View.GONE
                }
            }
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_notices -> {
                openNoticeList()
                true
            }
            R.id.action_terminal -> {
                startActivity(Intent(this, TermuxActivity::class.java))
                true
            }
            R.id.action_camera -> {
                // Launch camera capture activity
                cameraLauncher.launch(Intent(this, CameraCaptureActivity::class.java))
                true
            }
            R.id.action_history -> {
                // Show conversation history dialog via ClaudeFragment
                val fragment = supportFragmentManager.findFragmentById(R.id.fragment_container)
                if (fragment is ClaudeFragment) {
                    fragment.showConversationHistoryDialog()
                }
                true
            }
            R.id.action_settings -> {
                startActivity(Intent(this, SettingsActivity::class.java))
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }
}
