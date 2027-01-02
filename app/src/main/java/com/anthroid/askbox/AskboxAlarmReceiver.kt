package com.anthroid.askbox

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Restarts askbox polling at boot and after a Doze wake-up.
 *
 * Wired to `BOOT_COMPLETED` and to [AskboxKeepAlive.ACTION_ASKBOX_ALARM]; both
 * paths are cheap when askbox is disabled or unconfigured.
 */
class AskboxAlarmReceiver : BroadcastReceiver() {
    companion object {
        private const val TAG = "AskboxAlarm"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (!AskboxKeepAlive.isEnabled(context)) {
            AskboxKeepAlive.cancelAlarm(context)
            return
        }
        when (action) {
            Intent.ACTION_BOOT_COMPLETED -> {
                Log.i(TAG, "boot completed: starting askbox")
                AskboxKeepAlive.ensureService(context)
                AskboxKeepAlive.scheduleAlarm(context)
            }
            AskboxKeepAlive.ACTION_ASKBOX_ALARM -> {
                Log.i(TAG, "alarm: waking askbox")
                // wakeUp covers both cases: nudge a live poller, or start the
                // service after the task was swiped away.
                AskboxKeepAlive.wakeUp(context)
            }
            else -> Log.d(TAG, "ignored action $action")
        }
    }
}
