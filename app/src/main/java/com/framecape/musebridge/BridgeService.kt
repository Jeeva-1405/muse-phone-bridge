package com.framecape.musebridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Foreground service hosting the HTTP control server.
 *
 * It runs as a foreground service (with a visible notification) so
 * Android does not kill the server while the phone sleeps. It only
 * runs while the user has tapped "Start server" in the app.
 */
class BridgeService : Service() {

    companion object {
        const val PORT = 8767
        const val CHANNEL_ID = "muse_bridge"
        const val NOTIFICATION_ID = 1

        var running = false
            private set
        var listenAddress: String? = null
            private set
    }

    private var server: BridgeHttpServer? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (server != null) {
            // Already running (e.g. START tapped twice quickly): do not
            // create a second server — the second bind would fail with
            // the port in use, and its stopSelf() would kill the first
            // server too.
            return START_STICKY
        }
        val token = TokenStore.getToken(this)
        if (token.isNullOrBlank()) {
            AppLog.add("Cannot start: no token saved yet. Save a token first.")
            stopSelf()
            return START_NOT_STICKY
        }
        val host = pickBindHost()
        createChannel()
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Muse Bridge running")
            .setContentText("Listening on $host:$PORT — Muse can drive this phone")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setOngoing(true)
            .build()
        startForeground(NOTIFICATION_ID, notification)
        return try {
            val http = BridgeHttpServer(host, PORT, token, this)
            http.start()
            server = http
            running = true
            listenAddress = "$host:$PORT"
            AppLog.add("Bridge running on $host:$PORT (token required)")
            // The user wants the server: remember it, and arm the
            // watchdog so a system kill restarts it.
            ServerWanted.set(this, true)
            Watchdog.schedule(this)
            START_STICKY
        } catch (e: Exception) {
            AppLog.add("Failed to start server: ${e.message}")
            stopSelf()
            START_NOT_STICKY
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // The app was swiped from recents: Android kills the service
        // with the task. Restart it if the user still wants the server
        // (the watchdog alarm, already armed, retries within a minute
        // even if this restart is cut short).
        if (ServerWanted.isWanted(this)) {
            try {
                ContextCompat.startForegroundService(
                    this, Intent(this, BridgeService::class.java)
                )
            } catch (e: Exception) {
                AppLog.add("Restart after task removal failed (${e.message}); watchdog will retry")
            }
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        try {
            server?.stop()
        } catch (e: Exception) {
            // Best effort.
        }
        server = null
        running = false
        listenAddress = null
        AppLog.add("Bridge stopped")
        // Deliberately do NOT cancel the watchdog or clear the wanted
        // flag here: onDestroy also runs when the system kills the
        // service, and in that case the watchdog must restart it.
        // Only the user's explicit Stop (MainActivity) cancels it.
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Muse Bridge",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Shows while Muse can drive this phone"
                }
            )
        }
    }
}
