package com.anthroid.askbox

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Drains the askbox inbox into [AskboxHistory].
 *
 * Poll policy — retreat, never reset to a fixed rate:
 *  - an agent is blocked on an answer → long-poll 25 s, so the answer lands as
 *    soon as the user taps;
 *  - recent traffic → [MIN_ACTIVE_INTERVAL_MS];
 *  - otherwise every quiet poll multiplies the interval until [MAX_IDLE_INTERVAL_MS].
 *
 * Any received message snaps the interval back to the fast end. Doze can stretch
 * these sleeps; the foreground service is what keeps the process alive, and that
 * is the accepted cost of not depending on FCM.
 */
class AskboxPoller(
    private val gateway: AskboxGateway,
    private val history: AskboxHistory,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Idle ceiling; the settings screen sets it (default [MAX_IDLE_INTERVAL_MS]). */
    private val maxIdleIntervalMs: Long = MAX_IDLE_INTERVAL_MS,
) {
    companion object {
        private const val TAG = "AskboxPoller"
        const val MIN_ACTIVE_INTERVAL_MS = 5_000L
        const val MAX_IDLE_INTERVAL_MS = 120_000L
        /** While a conversation is on screen, never wait longer than this. */
        const val FOREGROUND_MAX_INTERVAL_MS = 10_000L
        const val PENDING_WAIT_S = 25
    }

    /** Fresh agent messages, after they are stored. */
    @Volatile var onNewMessages: ((List<AskboxMessage>) -> Unit)? = null
    /** Human-readable connection state for the foreground notification. */
    @Volatile var onStatus: ((String) -> Unit)? = null

    /** Thread currently on screen; messages from it do not raise a notification. */
    @Volatile var focusedThread: String? = null

    /** True while a conversation is on screen in the foreground. */
    @Volatile var inForeground: (() -> Boolean)? = null

    private var job: Job? = null
    private var interval = MIN_ACTIVE_INTERVAL_MS

    /** Set by [nudge]: cut the current sleep short so the next poll happens now. */
    @Volatile private var wakeRequested = false

    /**
     * Poll now instead of waiting out the retreat. Called when a Doze wake-up
     * alarm fires, so a poll that Doze stretched does not stay stretched.
     */
    fun nudge() {
        wakeRequested = true
    }

    private suspend fun sleepWithWake(totalMs: Long) {
        var remaining = totalMs
        while (remaining > 0) {
            if (wakeRequested) {
                wakeRequested = false
                return
            }
            val step = minOf(1_000L, remaining)
            delay(step)
            remaining -= step
        }
    }

    /** Cursor to resume from; a fresh process starts at the newest stored row. */
    private fun resumeCursor(): Long = history.maxSeq()

    fun start(scope: CoroutineScope) {
        if (job?.isActive == true) return
        job = scope.launch { loop() }
        Log.i(TAG, "Poller started from seq=${resumeCursor()}")
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    val isRunning: Boolean get() = job?.isActive == true

    private suspend fun loop() {
        var since = resumeCursor()
        interval = MIN_ACTIVE_INTERVAL_MS
        while (currentCoroutineContext().isActive) {
            val wait = if (history.hasPendingQuestion(clock())) PENDING_WAIT_S else 0
            try {
                val page = gateway.inbox(since, wait)
                val next = AskboxCursor.advance(since, page)
                if (page.items.isNotEmpty()) {
                    history.insertAll(page.items)
                    val fresh = page.items.filter { it.role == AskboxMessage.ROLE_AGENT }
                    if (fresh.isNotEmpty()) {
                        interval = MIN_ACTIVE_INTERVAL_MS // activity: back to the fast end
                        onNewMessages?.invoke(fresh)
                    }
                }
                if (next != since) {
                    since = next
                    gateway.ack(next)
                }
                val cap = if (inForeground?.invoke() == true) FOREGROUND_MAX_INTERVAL_MS else maxIdleIntervalMs
                onStatus?.invoke("Connected · next poll ${interval / 1000}s")
                if (wait == 0 && page.items.isEmpty()) {
                    interval = interval.coerceAtMost(cap)
                    sleepWithWake(interval)
                    interval = (interval * 2).coerceAtMost(cap)
                } else if (wait == 0) {
                    delay(500)
                }
                // wait > 0 already blocked server-side for up to 25 s: loop straight on.
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Throwable) {
                val reason = err.message ?: err.javaClass.simpleName
                onStatus?.invoke("connection failed: $reason")
                Log.w(TAG, "Poll failed: $reason")
                sleepWithWake(interval)
                interval = (interval * 2).coerceAtMost(maxIdleIntervalMs)
            }
        }
    }
}
