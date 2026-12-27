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

    /** One HTTP server per bind address (Tailscale + localhost). */
    private var servers: List<BridgeHttpServer> = emptyList()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        AppLog.init(this)
        if (servers.isNotEmpty()) {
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
        // Bind explicitly, never 0.0.0.0. Two listeners on the same
        // port: the Tailscale address (found by interface NAME —
        // "tailscale0" — because a carrier CGNAT address is also
        // 100.64/10 and binding to that instead of the real Tailscale
        // address is the likely reason binding to "the Tailscale IP"
        // did not answer on 2026-12-26) plus localhost. When Tailscale
        // is not connected, the Wi-Fi address takes its place so the
        // app still works on home Wi-Fi. Binding two sockets to the
        // same port on different addresses does not conflict; each
        // only answers traffic for its own address. The phone has no
        // public IP, and the bearer token check is unchanged.
        val bindAddresses = ArrayList<String>()
        val tailscale = tailscaleIPv4Address()
        if (tailscale != null) {
            bindAddresses.add(tailscale)
        } else {
            primaryIPv4Address()?.let { bindAddresses.add(it) }
        }
        bindAddresses.add("127.0.0.1")
        val display = bindAddresses.firstOrNull() ?: "127.0.0.1"
        createChannel()
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Muse Bridge running")
            .setContentText("Listening on $display:$PORT — Muse can drive this phone")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setOngoing(true)
            .build()
        startForeground(NOTIFICATION_ID, notification)
        return try {
            val started = ArrayList<BridgeHttpServer>()
            // Publish the list before binding, so the catch below (and
            // onDestroy) stops a half-started set if a later bind fails.
            servers = started
            for (host in bindAddresses) {
                val http = BridgeHttpServer(host, PORT, token, this)
                http.start()
                started.add(http)
                AppLog.add("Bridge listening on $host:$PORT")
            }
            running = true
            listenAddresses = bindAddresses.map { "$it:$PORT" }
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
            for (http in servers) {
                try {
                    http.stop()
                } catch (ignored: Exception) {
                    // Best effort.
                }
            }
            servers = emptyList()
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
        for (http in servers) {
            try {
                http.stop()
            } catch (e: Exception) {
                // Best effort.
            }
        }
        servers = emptyList()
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
