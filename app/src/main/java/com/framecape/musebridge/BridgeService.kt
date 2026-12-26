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
        /** "ip:port" of the first address (Tailscale first) — kept for the notification. */
        var listenAddress: String? = null
            private set
        /** "ip:port" for every local address, Tailscale first. */
        var listenAddresses: List<String> = emptyList()
            private set
    }

    private var server: BridgeHttpServer? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        AppLog.init(this)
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
        // Bind the wildcard, not one picked IP. Binding only the
        // Tailscale address did not serve requests over Tailscale:
        // on 2026-12-26 the VM's /health requests got "Empty reply
        // from server" while the app claimed to be bound to the
        // Tailscale IP — the connection was accepted somewhere in
        // the Tailscale stack but never reached NanoHTTPD. The
        // wildcard listens on every interface (Tailscale, Wi-Fi,
        // loopback), so it answers however the request is forwarded.
        // The phone has no public IP, so this is still private-network
        // only; the bearer token check is unchanged.
        val addresses = allIPv4Addresses()
        val display = addresses.firstOrNull() ?: "0.0.0.0"
        createChannel()
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Muse Bridge running")
            .setContentText("Listening on $display:$PORT — Muse can drive this phone")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setOngoing(true)
            .build()
        startForeground(NOTIFICATION_ID, notification)
        return try {
            val http = BridgeHttpServer("0.0.0.0", PORT, token, this)
            http.start()
            server = http
            running = true
            listenAddresses = addresses.map { "$it:$PORT" }
            listenAddress = listenAddresses.firstOrNull()
            AppLog.add(
                "Bridge running on ${listenAddresses.joinToString(", ")} (token required)"
            )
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
        listenAddresses = emptyList()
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
