package com.anthroid.main

import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.anthroid.R
import com.anthroid.askbox.AskboxConversations
import com.anthroid.askbox.ConversationItem
import com.anthroid.gateway.GatewayForegroundService
import com.anthroid.gateway.NoticeStore
import com.anthroid.gateway.NoticeTime
import com.anthroid.shared.activity.media.AppCompatActivityUtils
import com.anthroid.shared.theme.NightMode
import kotlinx.coroutines.launch

/**
 * The conversation list: one row per conversation, newest first.
 *
 * An askbox thread (id + name) opens the two-way chat in the remote-agent view.
 * Legacy askme notifications carry their conversation id in the sender field, so
 * every notice from one sender clusters into a single read-only row.
 */
class NoticeListActivity : AppCompatActivity() {
    private companion object {
        const val TAG = "NoticeListActivity"
        const val EXTRA_ASKBOX_THREAD_ID = "askbox_thread_id"
        const val EXTRA_ASKBOX_THREAD_LABEL = "askbox_thread_label"
    }

    private lateinit var store: NoticeStore
    private lateinit var adapter: ConversationAdapter
    private lateinit var emptyView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppCompatActivityUtils.setNightMode(this, NightMode.getAppNightMode().getName(), true)
        setContentView(R.layout.activity_notices)

        AppCompatActivityUtils.setToolbar(this, com.anthroid.shared.R.id.toolbar)
        AppCompatActivityUtils.setShowBackButtonInActionBar(this, true)
        supportActionBar?.title = getString(R.string.action_notices)

        store = NoticeStore.get(this)
        emptyView = findViewById(R.id.notice_empty)
        adapter = ConversationAdapter { item -> openConversation(item) }
        findViewById<RecyclerView>(R.id.notice_list).apply {
            layoutManager = LinearLayoutManager(this@NoticeListActivity)
            adapter = this@NoticeListActivity.adapter
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                // Legacy notices are a flow; askbox threads are re-read on resume.
                store.notices.collect { reload() }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    private fun reload() {
        val items = AskboxConversations.load(this)
        adapter.submit(items)
        emptyView.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
    }

    override fun onSupportNavigateUp(): Boolean {
        onBackPressed()
        return true
    }

    private fun openConversation(item: ConversationItem) {
        if (item.isThread) {
            GatewayForegroundService.cancelAskboxNotification(this, item.id)
            val intent = Intent(this, MainPagerActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(EXTRA_ASKBOX_THREAD_ID, item.id)
                putExtra(EXTRA_ASKBOX_THREAD_LABEL, item.name)
            }
            startActivity(intent)
            return
        }
        openLegacyConversation(item)
    }

    /**
     * A legacy askme conversation is one-way history: mark it read and show the
     * notices in order, since there are no replies to continue.
     */
    private fun openLegacyConversation(item: ConversationItem) {
        val notices = AskboxConversations.legacyNotices(this, item.name)
        notices.forEach { store.markRead(it.id) }
        reload()
        if (notices.isEmpty()) return
        val text = notices.joinToString("\n\n") { notice ->
            "[${NoticeTime.format(notice.sentAtMs ?: notice.receivedAtMs)}] ${notice.body}"
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(item.name)
            .setMessage(text)
            .setPositiveButton(android.R.string.ok, null)
            .show()
        dialog.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)?.apply {
            isSingleLine = false
            maxLines = Int.MAX_VALUE
            ellipsize = null
        }
    }

    private class ConversationAdapter(
        private val onClick: (ConversationItem) -> Unit,
    ) : RecyclerView.Adapter<ConversationAdapter.Holder>() {
        private val items = mutableListOf<ConversationItem>()

        fun submit(conversations: List<ConversationItem>) {
            items.clear()
            items.addAll(conversations)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
            Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_notice, parent, false))

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = items[position]
            holder.title.text = item.name
            holder.snippet.text = item.preview
            holder.snippet.visibility = if (item.preview.isBlank()) View.GONE else View.VISIBLE
            val time = NoticeTime.format(item.lastAtMs)
            holder.time.text = if (item.unread > 0) "$time · ${item.unread} unread" else time
            holder.dot.visibility = if (item.unread > 0) View.VISIBLE else View.INVISIBLE
            holder.itemView.setOnClickListener { onClick(item) }
        }

        class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val title: TextView = view.findViewById(R.id.notice_title)
            val snippet: TextView = view.findViewById(R.id.notice_snippet)
            val time: TextView = view.findViewById(R.id.notice_time)
            val dot: View = view.findViewById(R.id.notice_dot)
        }
    }
}
