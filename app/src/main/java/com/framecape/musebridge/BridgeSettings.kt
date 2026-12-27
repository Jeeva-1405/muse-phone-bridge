package com.framecape.musebridge

import android.content.Context

/**
 * The manual Tailscale IP override.
 *
 * The Tailscale TUN interface is not always visible to
 * NetworkInterface.getNetworkInterfaces() in a third-party app, so
 * auto-detection can return null even while Tailscale is connected
 * (that is what happened on 2026-12-27: the server bound Wi-Fi only
 * and was unreachable over Tailscale). When the user types the IP
 * shown in the Tailscale app (e.g. 100.70.21.89) here, the server
 * binds that address + localhost instead of auto-detecting. An IP
 * address is not a secret, so plain SharedPreferences is fine.
 * The server must be restarted for a change to take effect.
 */
object BridgeSettings {
    private const val PREFS = "bridge_settings"
    private const val KEY_TAILSCALE_IP = "tailscale_ip"

    fun getTailscaleIp(context: Context): String? {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_TAILSCALE_IP, null)
            ?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun setTailscaleIp(context: Context, ip: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_TAILSCALE_IP, ip.trim()).apply()
    }

    fun clearTailscaleIp(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(KEY_TAILSCALE_IP).apply()
    }

    /** True for a dotted-quad IPv4 address (basic shape check only). */
    fun isValidIpv4(ip: String): Boolean {
        val parts = ip.trim().split(".")
        if (parts.size != 4) return false
        return parts.all { p ->
            val n = p.toIntOrNull() ?: return false
            n in 0..255 && p == n.toString()
        }
    }
}
