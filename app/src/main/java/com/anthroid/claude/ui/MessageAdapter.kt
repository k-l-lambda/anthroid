package com.anthroid.claude.ui

import android.util.Log
import android.content.Context
import android.text.method.LinkMovementMethod
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import androidx.core.content.ContextCompat
import com.anthroid.R
import com.anthroid.claude.Message
import com.anthroid.claude.MessageImage
import com.anthroid.claude.MessageRole
import io.noties.markwon.Markwon
import io.noties.markwon.ext.strikethrough.StrikethroughPlugin
import io.noties.markwon.ext.tables.TablePlugin
import io.noties.markwon.linkify.LinkifyPlugin
import java.text.SimpleDateFormat
import java.util.*

/**
 * Adapter for displaying chat messages in RecyclerView.
 */
class MessageAdapter(
    private val onImageClick: ((MessageImage) -> Unit)? = null,
    private val onToolClick: ((Message) -> Unit)? = null,
    private val onFailedClick: ((Message) -> Unit)? = null,
    private val onMessageClick: ((Message) -> Unit)? = null
) : ListAdapter<Message, RecyclerView.ViewHolder>(MessageDiffCallback()) {

    companion object {
        private const val TAG = "MessageAdapter"
        private const val VIEW_TYPE_USER = 0
        private const val VIEW_TYPE_ASSISTANT = 1
        private const val VIEW_TYPE_TOOL = 2
        private const val PAYLOAD_CONTENT_CHANGED = "content_changed"

        @Volatile
        private var markwonInstance: Markwon? = null

        fun getMarkwon(context: Context): Markwon {
            return markwonInstance ?: synchronized(this) {
                markwonInstance ?: Markwon.builder(context.applicationContext)
                    .usePlugin(StrikethroughPlugin.create())
                    .usePlugin(TablePlugin.create(context.applicationContext))
                    .usePlugin(LinkifyPlugin.create())
                    .build()
                    .also { markwonInstance = it }
            }
        }
    }

    override fun getItemViewType(position: Int): Int {
        return when (getItem(position).role) {
            MessageRole.USER -> VIEW_TYPE_USER
            MessageRole.ASSISTANT -> VIEW_TYPE_ASSISTANT
            MessageRole.SYSTEM -> VIEW_TYPE_ASSISTANT
            MessageRole.TOOL -> VIEW_TYPE_TOOL
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        return when (viewType) {
            VIEW_TYPE_USER -> {
                val view = LayoutInflater.from(parent.context).inflate(R.layout.item_message_user, parent, false)
                MessageViewHolder(view, isAssistant = false, onImageClick = onImageClick, onFailedClick = onFailedClick, onMessageClick = onMessageClick)
            }
            VIEW_TYPE_TOOL -> {
                val view = LayoutInflater.from(parent.context).inflate(R.layout.item_message_tool, parent, false)
                ToolViewHolder(view, onToolClick = onToolClick)
            }
            else -> {
                val view = LayoutInflater.from(parent.context).inflate(R.layout.item_message_assistant, parent, false)
                MessageViewHolder(view, isAssistant = true, onImageClick = onImageClick, onFailedClick = onFailedClick, onMessageClick = onMessageClick)
            }
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (holder) {
            is MessageViewHolder -> holder.bind(getItem(position))
            is ToolViewHolder -> holder.bind(getItem(position))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isEmpty()) {
            when (holder) {
                is MessageViewHolder -> holder.bind(getItem(position))
                is ToolViewHolder -> holder.bind(getItem(position))
            }
        } else {
            // Partial bind - just update content
            when (holder) {
                is MessageViewHolder -> holder.updateContent(getItem(position))
                is ToolViewHolder -> holder.updateContent(getItem(position))
            }
        }
    }

    class MessageViewHolder(
        itemView: View,
        private val isAssistant: Boolean = false,
        private val onImageClick: ((MessageImage) -> Unit)? = null,
        private val onFailedClick: ((Message) -> Unit)? = null,
        private val onMessageClick: ((Message) -> Unit)? = null
    ) : RecyclerView.ViewHolder(itemView) {
        private val contentText: TextView = itemView.findViewById(R.id.message_content)
        private val timestampText: TextView = itemView.findViewById(R.id.message_timestamp)
        private val streamingIndicator: ProgressBar? = itemView.findViewById(R.id.streaming_indicator)
        private val interruptedIndicator: TextView? = itemView.findViewById(R.id.interrupted_indicator)
        private val imagesContainer: LinearLayout? = itemView.findViewById(R.id.images_container)

        // Thinking UI elements (only present in assistant layout)
        private val thinkingIndicator: View? = itemView.findViewById(R.id.thinking_indicator)
        private val thinkingTimer: TextView? = itemView.findViewById(R.id.thinking_timer)
        private val thinkingBlock: View? = itemView.findViewById(R.id.thinking_block)
        private val thinkingHeader: View? = itemView.findViewById(R.id.thinking_header)
        private val thinkingExpandIcon: TextView? = itemView.findViewById(R.id.thinking_expand_icon)
        private val thinkingSummary: TextView? = itemView.findViewById(R.id.thinking_summary)
        private val thinkingContent: TextView? = itemView.findViewById(R.id.thinking_content)

        private val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
        private val dateTimeFormat = SimpleDateFormat("M/d HH:mm", Locale.getDefault())
        private val markwon: Markwon by lazy { getMarkwon(itemView.context) }

        init {
            if (isAssistant) {
                contentText.movementMethod = LinkMovementMethod.getInstance()
            }
        }

        private fun formatTimestamp(timestamp: Long): String {
            val cal = java.util.Calendar.getInstance()
            val todayYear = cal.get(java.util.Calendar.YEAR)
            val todayDay = cal.get(java.util.Calendar.DAY_OF_YEAR)
            cal.timeInMillis = timestamp
            val isToday = cal.get(java.util.Calendar.YEAR) == todayYear &&
                cal.get(java.util.Calendar.DAY_OF_YEAR) == todayDay
            return if (isToday) timeFormat.format(Date(timestamp))
                   else dateTimeFormat.format(Date(timestamp))
        }

        fun bind(message: Message) {
            Log.d(TAG, "bind: id=${message.id.take(8)}, len=${message.content.length}, streaming=${message.isStreaming}, thinking=${message.isThinking}, interrupted=${message.isInterrupted}, images=${message.images.size}")
            updateContent(message)
            updateImages(message)
            timestampText.text = buildString {
                append(formatTimestamp(message.timestamp))
                when (message.delivery) {
                    com.anthroid.askbox.DeliveryState.SENDING -> append(" · sending…")
                    com.anthroid.askbox.DeliveryState.UNREAD -> append(" · unread")
                    com.anthroid.askbox.DeliveryState.READ -> append(" · read")
                    com.anthroid.askbox.DeliveryState.FAILED -> append(" · failed · tap to retry")
                    null -> Unit
                }
            }
            // A failed send is retried by tapping the bubble; any other bubble
            // with a click handler (a question) opens its dialog.
            when {
                message.delivery == com.anthroid.askbox.DeliveryState.FAILED && onFailedClick != null -> {
                    itemView.setOnClickListener { onFailedClick.invoke(message) }
                    itemView.isClickable = true
                }
                onMessageClick != null -> {
                    itemView.setOnClickListener { onMessageClick.invoke(message) }
                    itemView.isClickable = true
                }
                else -> {
                    itemView.setOnClickListener(null)
                    itemView.isClickable = false
                }
            }
        }

        fun updateContent(message: Message) {
            // --- Thinking indicator (active thinking phase) ---
            if (message.isThinking) {
                thinkingIndicator?.visibility = View.VISIBLE
                streamingIndicator?.visibility = View.GONE
                interruptedIndicator?.visibility = View.GONE
                thinkingBlock?.visibility = View.GONE
                // Show elapsed time from content field (set by ViewModel)
                if (message.content.isNotEmpty() && message.content.matches(Regex("\\d+s"))) {
                    thinkingTimer?.text = message.content
                    thinkingTimer?.visibility = View.VISIBLE
                } else {
                    thinkingTimer?.visibility = View.GONE
                }
                contentText.visibility = View.GONE
                return
            }

            // Not thinking - hide thinking indicator
            thinkingIndicator?.visibility = View.GONE

            // --- Collapsible thinking block (after thinking completes) ---
            if (message.thinkingContent != null) {
                thinkingBlock?.visibility = View.VISIBLE
                val charCount = message.thinkingContent.length
                thinkingSummary?.text = "Thinking ($charCount chars)"

                thinkingHeader?.setOnClickListener {
                    val expanded = thinkingContent?.visibility == View.VISIBLE
                    thinkingContent?.visibility = if (expanded) View.GONE else View.VISIBLE
                    thinkingExpandIcon?.text = if (expanded) "▶" else "▼"
                    if (!expanded) {
                        // Lazy-load thinking text
                        thinkingContent?.text = message.thinkingContent
                    }
                }
            } else {
                thinkingBlock?.visibility = View.GONE
            }

            // --- Main content rendering ---
            if (message.isStreaming && message.content.isEmpty()) {
                contentText.text = "..."
                contentText.visibility = View.VISIBLE
                streamingIndicator?.visibility = View.VISIBLE
                interruptedIndicator?.visibility = View.GONE
                if (isAssistant) contentText.setTextColor(ContextCompat.getColor(itemView.context, R.color.assistant_message_text))
            } else {
                // Use Markwon for assistant messages, plain text for user messages
                if (isAssistant && !message.isError && message.content.isNotEmpty()) {
                    markwon.setMarkdown(contentText, message.content)
                } else {
                    contentText.text = message.content
                }
                streamingIndicator?.visibility = if (message.isStreaming) View.VISIBLE else View.GONE
                interruptedIndicator?.visibility = if (message.isInterrupted) View.VISIBLE else View.GONE
                // Show error messages in red
                if (message.isError) {
                    contentText.setTextColor(ContextCompat.getColor(itemView.context, R.color.text_error))
                } else if (message.isInterrupted) {
                    contentText.setTextColor(ContextCompat.getColor(itemView.context, R.color.text_secondary))
                } else {
                    if (isAssistant) contentText.setTextColor(ContextCompat.getColor(itemView.context, R.color.assistant_message_text))
                }
            }
            // Hide content text if empty and has images
            if (message.content.isEmpty() && message.images.isNotEmpty()) {
                contentText.visibility = View.GONE
            } else {
                contentText.visibility = View.VISIBLE
            }
        }

        private fun updateImages(message: Message) {
            imagesContainer?.let { container ->
                container.removeAllViews()
                if (message.images.isEmpty()) {
                    container.visibility = View.GONE
                    return
                }

                container.visibility = View.VISIBLE
                val context = itemView.context
                val imageSize = (60 * context.resources.displayMetrics.density).toInt()
                val imageMargin = (4 * context.resources.displayMetrics.density).toInt()

                message.images.forEach { messageImage ->
                    val imageView = ImageView(context).apply {
                        layoutParams = LinearLayout.LayoutParams(imageSize, imageSize).apply {
                            marginEnd = imageMargin
                        }
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        setBackgroundColor(ContextCompat.getColor(context, R.color.image_placeholder))
                        try {
                            setImageURI(messageImage.uri)
                        } catch (e: Exception) {
                            Log.e(TAG, "Failed to load image: ${messageImage.uri}", e)
                        }
                        // Add click listener for image preview
                        setOnClickListener {
                            onImageClick?.invoke(messageImage)
                        }
                    }
                    container.addView(imageView)
                }
            }
        }
    }

    class ToolViewHolder(
        itemView: View,
        private val onToolClick: ((Message) -> Unit)? = null
    ) : RecyclerView.ViewHolder(itemView) {
        private val toolBubble: View = itemView.findViewById(R.id.tool_bubble)
        private val toolIcon: TextView = itemView.findViewById(R.id.tool_icon)
        private val toolName: TextView = itemView.findViewById(R.id.tool_name)
        private val toolInput: TextView = itemView.findViewById(R.id.tool_input)
        private val streamingIndicator: ProgressBar? = itemView.findViewById(R.id.streaming_indicator)
        private var currentMessage: Message? = null

        fun bind(message: Message) {
            Log.d(TAG, "bind tool: id=${message.id.take(8)}, name=${message.toolName}, streaming=${message.isStreaming}, error=${message.isError}")
            currentMessage = message
            updateContent(message)
            // Add click listener for tool detail dialog
            toolBubble.setOnClickListener {
                currentMessage?.let { msg ->
                    onToolClick?.invoke(msg)
                }
            }
        }

        fun updateContent(message: Message) {
            // Always update currentMessage so click handler has latest data
            currentMessage = message
            // Strip MCP server prefixes from tool name for cleaner display
            val displayName = (message.toolName ?: "Tool")
                .removePrefix("mcp__anthroid__")
                .removePrefix("mcp__")
            toolName.text = displayName
            // Show first line of toolOutput (execution label, e.g. "Exec: `pwd`") stripped of
            // leading emoji as cover text; fall back to toolInput if not available.
            val outputLabel = message.toolOutput?.trim()?.let { output ->
                val firstLine = output.substringBefore("\n").trim()
                val spaceIdx = firstLine.indexOfFirst { c -> c == ' ' }
                if (spaceIdx > 0) {
                    firstLine.substring(spaceIdx + 1)
                        .takeIf { !it.startsWith("{") && !it.startsWith("Error") && !it.startsWith("Unknown") }
                } else null
            }
            toolInput.text = outputLabel ?: (message.toolInput ?: message.content)
            streamingIndicator?.visibility = if (message.isStreaming) View.VISIBLE else View.GONE

            // Update colors based on state
            val context = itemView.context
            when {
                message.isStreaming -> {
                    // Running: light blue
                    toolBubble.setBackgroundResource(R.drawable.bg_message_tool_running)
                    toolName.setTextColor(context.getColor(R.color.tool_running_name))
                }
                message.isError -> {
                    // Error: red
                    toolBubble.setBackgroundResource(R.drawable.bg_message_tool_error)
                    toolName.setTextColor(context.getColor(R.color.tool_error_name))
                }
                else -> {
                    // Success: green
                    toolBubble.setBackgroundResource(R.drawable.bg_message_tool)
                    toolName.setTextColor(context.getColor(R.color.tool_name_color))
                }
            }
        }
    }

    class MessageDiffCallback : DiffUtil.ItemCallback<Message>() {
        override fun areItemsTheSame(oldItem: Message, newItem: Message): Boolean {
            return oldItem.id == newItem.id
        }

        override fun areContentsTheSame(oldItem: Message, newItem: Message): Boolean {
            return oldItem.content == newItem.content &&
                   oldItem.isStreaming == newItem.isStreaming &&
                   oldItem.isError == newItem.isError &&
                   oldItem.isInterrupted == newItem.isInterrupted &&
                   oldItem.isThinking == newItem.isThinking &&
                   oldItem.thinkingContent == newItem.thinkingContent &&
                   oldItem.role == newItem.role &&
                   oldItem.toolName == newItem.toolName &&
                   oldItem.toolInput == newItem.toolInput &&
                   oldItem.toolOutput == newItem.toolOutput &&
                   oldItem.delivery == newItem.delivery &&
                   oldItem.images == newItem.images
        }

        override fun getChangePayload(oldItem: Message, newItem: Message): Any? {
            if (oldItem.content != newItem.content ||
                oldItem.isStreaming != newItem.isStreaming ||
                oldItem.isInterrupted != newItem.isInterrupted ||
                oldItem.isThinking != newItem.isThinking ||
                oldItem.thinkingContent != newItem.thinkingContent ||
                oldItem.toolOutput != newItem.toolOutput ||
                oldItem.isError != newItem.isError) {
                return PAYLOAD_CONTENT_CHANGED
            }
            return null
        }
    }
}
