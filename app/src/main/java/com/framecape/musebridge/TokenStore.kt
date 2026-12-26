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

/**
 * Tiny in-app log so the user can see what the server is doing.
 *
 * Persisted to a file in internal storage, not just memory: the
 * watchdog receiver runs in a fresh process when the app was killed,
 * and a memory-only log would lose its lines (and any exception it
 * logs) the moment that process ends. Every line is appended to the
 * file as it is written; on init the last 100 lines are loaded back
 * into memory and the file is trimmed to them.
 */
object AppLog {
    private const val FILE_NAME = "bridge_log.txt"
    private const val MAX_LINES = 100

    private val lines = ArrayDeque<String>()
    private var listener: ((String) -> Unit)? = null
    private var logFile: java.io.File? = null

    /**
     * Call once from any component that has a Context (MainActivity,
     * BridgeService, WatchdogReceiver) so the log survives process
     * death. Safe to call repeatedly; only the first call wins.
     */
    @Synchronized
    fun init(context: Context) {
        if (logFile != null) return
        val file = java.io.File(context.filesDir, FILE_NAME)
        logFile = file
        if (lines.isEmpty()) {
            try {
                lines.addAll(file.readLines().takeLast(MAX_LINES))
            } catch (e: Exception) {
                // No log file yet, or unreadable — start empty.
            }
            // Trim the file to the lines we are keeping.
            try {
                file.writeText(lines.joinToString("\n") + if (lines.isEmpty()) "" else "\n")
            } catch (e: Exception) {
                // Logging must never break the app.
            }
        }
    }

    @Synchronized
    fun add(line: String) {
        lines.addLast(line)
        while (lines.size > MAX_LINES) lines.removeFirst()
        listener?.invoke(line)
        logFile?.let { file ->
            try {
                file.appendText(line + "\n")
            } catch (e: Exception) {
                // Logging must never break the app.
            }
        }
    }

    @Synchronized
    fun all(): List<String> = lines.toList()

    fun setListener(l: ((String) -> Unit)?) {
        listener = l
    }
}
