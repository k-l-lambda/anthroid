package com.anthroid.main

import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.anthroid.R
import com.anthroid.claude.AskUserQuestionActivity
import com.anthroid.gateway.GatewayAnswerMapper
import com.anthroid.gateway.GatewayForegroundService
import com.anthroid.gateway.GatewayManager
import com.anthroid.gateway.NoticeDetailText
import com.anthroid.gateway.NoticeStore
import com.anthroid.gateway.StoredNotice
import com.anthroid.shared.activity.media.AppCompatActivityUtils
import com.anthroid.shared.theme.NightMode
import kotlinx.coroutines.launch

/**
 * Cached gateway pushes, newest first. A push notification is the only copy of its text,
 * so entries survive dismissal and are re-readable here; questions are shown read-only
 * because the live panel is the only place an answer can still be given.
 */
class NoticeListActivity : AppCompatActivity() {
    private companion object {
        const val TAG = "NoticeListActivity"
    }

    private lateinit var store: NoticeStore
    private lateinit var adapter: NoticeAdapter
    private lateinit var emptyView: TextView
    // Question currently open in the interactive panel, so its result routes back.
    private var activeQuestionId: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppCompatActivityUtils.setNightMode(this, NightMode.getAppNightMode().getName(), true)
        setContentView(R.layout.activity_notices)

        AppCompatActivityUtils.setToolbar(this, com.anthroid.shared.R.id.toolbar)
        AppCompatActivityUtils.setShowBackButtonInActionBar(this, true)
        supportActionBar?.title = getString(R.string.action_notices)

        store = NoticeStore.get(this)
        emptyView = findViewById(R.id.notice_empty)
        adapter = NoticeAdapter { notice -> openDetail(notice) }
        findViewById<RecyclerView>(R.id.notice_list).apply {
            layoutManager = LinearLayoutManager(this@NoticeListActivity)
            adapter = this@NoticeListActivity.adapter
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                store.notices.collect { notices ->
                    adapter.submit(notices)
                    emptyView.visibility = if (notices.isEmpty()) View.VISIBLE else View.GONE
                }
            }
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        onBackPressed()
        return true
    }

    /** Opening an entry is what marks it read; the row dot and the bell dot follow. */
    private fun openDetail(notice: StoredNotice) {
        store.markRead(notice.id)
        dismissShadeEntry(notice)
        // A question that the gateway still accepts an answer for reopens in question
        // mode: read-only text would invite an answer it cannot send. Once it is
        // answered, cancelled or expired, the cached copy is history and stays text.
        val pending = notice.questionId?.let { id ->
            GatewayForegroundService.instance?.gatewayManager
                ?.getPendingQuestion(id)
                ?.takeIf { !it.isExpired() }
        }
        if (pending != null) {
            openInQuestionMode(pending)
            return
        }
        showReadOnlyDetail(notice)
    }

    private fun openInQuestionMode(question: GatewayManager.PendingGatewayQuestion) {
        GatewayForegroundService.instance?.notificationHelper?.clearQuestion(question.questionId)
        activeQuestionId = question.questionId
        val intent = Intent(this, AskUserQuestionActivity::class.java).apply {
            putExtra(AskUserQuestionActivity.EXTRA_QUESTIONS_JSON, question.questionsJson)
            putExtra(AskUserQuestionActivity.EXTRA_TOOL_ID, question.questionId)
            question.createdAtMs?.let {
                putExtra(AskUserQuestionActivity.EXTRA_SENT_AT_MS, it)
            }
            putExtra("IS_MCP_MODE", false)
        }
        try {
            questionLauncher.launch(intent)
        } catch (e: Exception) {
            activeQuestionId = null
            Log.e(TAG, "Failed to open question ${question.questionId}", e)
        }
    }

    private val questionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val questionId = activeQuestionId
        activeQuestionId = null
        val manager = GatewayForegroundService.instance?.gatewayManager
        if (questionId == null || manager == null) return@registerForActivityResult
        val answersJson = result.data?.getStringExtra(AskUserQuestionActivity.EXTRA_ANSWERS_JSON)
        if (result.resultCode == RESULT_OK && answersJson != null) {
            val pending = manager.getPendingQuestion(questionId)
            val answers = pending?.let { GatewayAnswerMapper.map(it, answersJson) }
            if (answers == null) {
                Log.w(TAG, "Could not map answers for question $questionId")
                return@registerForActivityResult
            }
            lifecycleScope.launch {
                manager.resolveQuestion(questionId, answers)
                GatewayForegroundService.instance?.notificationHelper?.clearQuestion(questionId)
            }
        } else {
            // Dismissed without answering: cancel, so the asking agent is released now.
            lifecycleScope.launch {
                manager.cancelQuestion(questionId)
                GatewayForegroundService.instance?.notificationHelper?.clearQuestion(questionId)
            }
        }
    }

    /**
     * Reading an entry here retires its notification too, so the shade does not keep
     * offering something already read. Only the newest notice owns the single standalone
     * notification; older cached rows must not clear it.
     */
    private fun dismissShadeEntry(notice: StoredNotice) {
        val helper = GatewayForegroundService.instance?.notificationHelper ?: return
        val newestNoticeId = store.notices.value
            .firstOrNull { it.kind == StoredNotice.Kind.NOTICE }?.id
        helper.clearStoredNotice(notice, isNewestNotice = notice.id == newestNoticeId)
    }

    private fun showReadOnlyDetail(notice: StoredNotice) {
        val heading = if (notice.kind == StoredNotice.Kind.QUESTION) {
            getString(R.string.notice_kind_question, notice.title.trim())
        } else {
            notice.displayTitle()
        }
        val text = getString(R.string.question_sent_time, notice.displaySendTime()) +
            "\n\n" + NoticeDetailText.detail(notice)
        val dialog = AlertDialog.Builder(this)
            .setTitle(heading)
            .setMessage(text)
            .setPositiveButton(android.R.string.ok, null)
            .show()
        // Same wrapping fix as the live notification dialog: a long heading must not
        // ellipsize, or the send time at its end disappears again.
        dialog.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)?.apply {
            isSingleLine = false
            maxLines = Int.MAX_VALUE
            ellipsize = null
        }
    }

    private class NoticeAdapter(
        private val onClick: (StoredNotice) -> Unit,
    ) : RecyclerView.Adapter<NoticeAdapter.Holder>() {
        private val items = mutableListOf<StoredNotice>()

        fun submit(notices: List<StoredNotice>) {
            items.clear()
            items.addAll(notices)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
            Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_notice, parent, false))

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val notice = items[position]
            val context = holder.itemView.context
            holder.title.text = if (notice.kind == StoredNotice.Kind.QUESTION) {
                context.getString(R.string.notice_kind_question, notice.title.trim())
            } else {
                notice.displayTitle()
            }
            holder.snippet.text = notice.body
            holder.snippet.visibility = if (notice.body.isBlank()) View.GONE else View.VISIBLE
            holder.time.text = context.getString(R.string.question_sent_time, notice.displaySendTime())
            holder.dot.visibility = if (notice.read) View.INVISIBLE else View.VISIBLE
            holder.itemView.setOnClickListener { onClick(notice) }
        }

        class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val title: TextView = view.findViewById(R.id.notice_title)
            val snippet: TextView = view.findViewById(R.id.notice_snippet)
            val time: TextView = view.findViewById(R.id.notice_time)
            val dot: View = view.findViewById(R.id.notice_dot)
        }
    }
}
