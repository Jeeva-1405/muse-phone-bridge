package com.framecape.musebridge

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Stores the bridge bearer token on the phone.
 *
 * EncryptedSharedPreferences first (the token is only useful on the
 * private Tailscale network / home Wi-Fi, but there is no reason to
 * leave it in plain text). If the keystore is unavailable on the
 * device, falls back to plain SharedPreferences and says so in the log
 * — the token still works, it is just stored less safely.
 */
object TokenStore {
    private const val PREFS_ENCRYPTED = "bridge_prefs_enc"
    private const val PREFS_PLAIN = "bridge_prefs"
    private const val KEY_TOKEN = "bridge_token"

    fun getToken(context: Context): String? {
        return prefs(context).getString(KEY_TOKEN, null)?.takeIf { it.isNotBlank() }
    }

    fun hasToken(context: Context): Boolean = getToken(context) != null

    fun setToken(context: Context, token: String) {
        prefs(context).edit().putString(KEY_TOKEN, token.trim()).apply()
    }

    private fun prefs(context: Context): SharedPreferences {
        return try {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                context,
                PREFS_ENCRYPTED,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (e: Exception) {
            AppLog.add("Token storage: encrypted prefs unavailable (${e.message}), using plain prefs")
            context.getSharedPreferences(PREFS_PLAIN, Context.MODE_PRIVATE)
        }
    }
}

/** Tiny in-app log so the user can see what the server is doing. */
object AppLog {
    private val lines = ArrayDeque<String>()
    private var listener: ((String) -> Unit)? = null

    @Synchronized
    fun add(line: String) {
        lines.addLast(line)
        if (lines.size > 100) lines.removeFirst()
        listener?.invoke(line)
    }

    @Synchronized
    fun all(): List<String> = lines.toList()

    fun setListener(l: ((String) -> Unit)?) {
        listener = l
    }
}
