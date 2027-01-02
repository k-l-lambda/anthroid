package com.anthroid.askbox

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.anthroid.gateway.GatewayForegroundService

/**
 * Keeps askbox receiving while the app is not in front.
 *
 * The poller already lives in [GatewayForegroundService] (an ongoing foreground
 * service with `START_STICKY`), so a running process needs nothing more. What
 * this adds is the three cases where nothing would be running:
 *
 *  - **boot** — [AskboxAlarmReceiver] restarts the service when askbox is enabled;
 *  - **task swiped away** — the service re-arms a quick alarm from
 *    `onTaskRemoved`, so an OEM task-kill does not end delivery;
 *  - **Doze** — the alarm is `setExactAndAllowWhileIdle`, so one wake-up per
 *    [ALARM_INTERVAL_MS] gets through where a plain coroutine `delay()` can be
 *    stretched to hours. On wake the poller is nudged to poll immediately.
 *
 * targetSdk is 28, so none of this needs the Android 12+ foreground-service
 * start restrictions or exact-alarm permission.
 */
object AskboxKeepAlive {
    private const val TAG = "AskboxKeepAlive"

    const val ACTION_ASKBOX_ALARM = "com.anthroid.askbox.KEEPALIVE"
    /** A quick retry after the task was removed; enough to outlive the kill. */
    const val RESTART_DELAY_MS = 3_000L
    /** Doze safety net. Android throttles these to roughly one per 9 min. */
    const val ALARM_INTERVAL_MS = 15 * 60 * 1000L

    fun isEnabled(context: Context): Boolean =
        androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
            .getBoolean(GatewayForegroundService.PREF_ASKBOX_ENABLED, false)

    private fun isConfigured(context: Context): Boolean {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
        val url = prefs.getString(GatewayForegroundService.PREF_ASKBOX_URL, null)?.trim()
        val token = prefs.getString(GatewayForegroundService.PREF_ASKBOX_DEVICE_TOKEN, null)?.trim()
        return !url.isNullOrEmpty() && !token.isNullOrEmpty()
    }

    /** Start the service if askbox is enabled and has a URL and token. */
    fun ensureService(context: Context) {
        if (!isEnabled(context) || !isConfigured(context)) return
        try {
            GatewayForegroundService.startAskbox(context)
        } catch (e: Exception) {
            // Android 12+ throws for a background start; the alarm's wake-up
            // window is what makes it legal there, and targetSdk 28 never does.
            Log.w(TAG, "cannot start askbox service: ${e.message}")
        }
    }

    /** Poll immediately if the service is alive; otherwise (re)start it. */
    fun wakeUp(context: Context) {
        val running = GatewayForegroundService.instance
        if (running != null) {
            running.nudgeAskbox()
        } else {
            ensureService(context)
        }
        scheduleAlarm(context)
    }

    fun scheduleAlarm(context: Context, delayMs: Long = ALARM_INTERVAL_MS) {
        val manager = context.getSystemService(AlarmManager::class.java) ?: return
        val pending = alarmIntent(context)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                manager.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    System.currentTimeMillis() + delayMs,
                    pending,
                )
            } else {
                manager.setExact(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + delayMs, pending)
            }
        } catch (e: Exception) {
            // SecurityException happens if exact alarms are not permitted.
            Log.w(TAG, "cannot schedule alarm: ${e.message}")
            try {
                manager.set(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + delayMs, pending)
            } catch (ignored: Exception) {
            }
        }
    }

    fun cancelAlarm(context: Context) {
        val manager = context.getSystemService(AlarmManager::class.java) ?: return
        manager.cancel(alarmIntent(context))
    }

    private fun alarmIntent(context: Context): PendingIntent {
        val intent = Intent(context, AskboxAlarmReceiver::class.java).apply {
            action = ACTION_ASKBOX_ALARM
        }
        return PendingIntent.getBroadcast(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /** Log-friendly uptime, for the status line. */
    fun uptimePrefix(): String = "up ${SystemClock.elapsedRealtime() / 1000}s"
}
