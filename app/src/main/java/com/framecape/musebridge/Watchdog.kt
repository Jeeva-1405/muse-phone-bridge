package com.framecape.musebridge

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.core.content.ContextCompat

/**
 * "Server wanted" flag: true from the moment the user taps Start
 * server until they tap Stop server. It is the only thing that
 * decides whether the server should be running — the watchdog and
 * the task-removal restart both consult it, so a system kill or a
 * swipe from recents restarts the server, but the user's explicit
 * Stop is respected.
 */
object ServerWanted {
    private const val PREFS = "bridge_prefs"
    private const val KEY = "server_wanted"

    fun set(context: Context, wanted: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY, wanted).apply()
    }

    fun isWanted(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY, false)
}

/**
 * Watchdog: a repeating inexact alarm (~60 s) that restarts the
 * server if it was wanted but is not running.
 *
 * No exact-alarm permission is needed (inexact is enough for a
 * watchdog) and no new dependency. Starting the foreground service
 * from the alarm is allowed because the app asks the user to exempt
 * it from battery optimisation (button 2), which is one of the
 * Android 12+ exemptions for background foreground-service starts;
 * if the start is refused anyway, the exception is caught and logged
 * and the next alarm tick retries.
 *
 * Why the phone showed no watchdog line on 2026-12-26: the app Log
 * was memory-only, and the receiver runs in a fresh process when the
 * app was killed — so any line it wrote died with that process and
 * could never be seen in the UI. The log is now persisted to a file
 * (see AppLog), so watchdog lines survive and are visible. The
 * receiver is declared in the manifest, and the alarm had simply
 * never had a full 60 s window between the manual stops and restarts
 * that night, so the phone evidence does not prove the watchdog
 * failed — only that its logging was invisible.
 */
object Watchdog {
    private const val INTERVAL_MS = 60_000L
    private const val REQUEST_CODE = 1
    private const val ACTION = "com.framecape.musebridge.WATCHDOG"

    fun schedule(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.setRepeating(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            SystemClock.elapsedRealtime() + INTERVAL_MS,
            INTERVAL_MS,
            pendingIntent(context)
        )
    }

    fun cancel(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.cancel(pendingIntent(context))
    }

    private fun pendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, WatchdogReceiver::class.java).setAction(ACTION)
        return PendingIntent.getBroadcast(
            context, REQUEST_CODE, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}

class WatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // Init the log first: this receiver often runs in a fresh
        // process, and without this its lines would never be visible.
        AppLog.init(context)
        if (!ServerWanted.isWanted(context)) return
        if (BridgeService.running) return
        try {
            ContextCompat.startForegroundService(
                context, Intent(context, BridgeService::class.java)
            )
            AppLog.add("Watchdog: server was not running, restarting it")
        } catch (e: Exception) {
            AppLog.add("Watchdog: could not restart server (${e.message})")
        }
    }
}
