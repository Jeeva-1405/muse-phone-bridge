package com.framecape.musebridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat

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
            START_STICKY
        } catch (e: Exception) {
            AppLog.add("Failed to start server: ${e.message}")
            stopSelf()
            START_NOT_STICKY
        }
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
