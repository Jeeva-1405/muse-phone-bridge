package com.framecape.musebridge

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

/**
 * The app's one screen: status, token, start/stop, and the three setup
 * steps in order — (1) Accessibility service, (2) allow background
 * running, (3) start the server.
 *
 * Nothing here drives the phone by itself. The server (BridgeService)
 * only runs while the user has tapped Start, and the Accessibility
 * service only works while the user has enabled it in Settings.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var addressText: TextView
    private lateinit var checksText: TextView
    private lateinit var tokenInput: EditText
    private lateinit var tailscaleIpInput: EditText
    private lateinit var startStopButton: Button
    private lateinit var logText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        addressText = findViewById(R.id.addressText)
        checksText = findViewById(R.id.checksText)
        tokenInput = findViewById(R.id.tokenInput)
        tailscaleIpInput = findViewById(R.id.tailscaleIpInput)
        startStopButton = findViewById(R.id.startStopButton)
        logText = findViewById(R.id.logText)

        findViewById<Button>(R.id.saveTokenButton).setOnClickListener {
            val token = tokenInput.text.toString().trim()
            if (token.length < 8) {
                Toast.makeText(
                    this, "Use a longer token — at least 8 characters",
                    Toast.LENGTH_SHORT
                ).show()
                return@setOnClickListener
            }
            TokenStore.setToken(this, token)
            tokenInput.text.clear()
            AppLog.add("Token saved (change it anytime)")
            Toast.makeText(this, "Token saved", Toast.LENGTH_SHORT).show()
            refreshStatus()
        }

        findViewById<Button>(R.id.saveTailscaleIpButton).setOnClickListener {
            val ip = tailscaleIpInput.text.toString().trim()
            if (ip.isEmpty()) {
                BridgeSettings.clearTailscaleIp(this)
                AppLog.add("Tailscale IP override cleared (auto-detect)")
                Toast.makeText(
                    this, "Override cleared — auto-detect", Toast.LENGTH_SHORT
                ).show()
            } else if (!BridgeSettings.isValidIpv4(ip)) {
                Toast.makeText(
                    this, "Not a valid IPv4 address", Toast.LENGTH_SHORT
                ).show()
                return@setOnClickListener
            } else {
                BridgeSettings.setTailscaleIp(this, ip)
                AppLog.add("Tailscale IP override saved: $ip (restart the server)")
                Toast.makeText(
                    this, "Saved — restart the server to use it",
                    Toast.LENGTH_LONG
                ).show()
            }
            refreshStatus()
        }

        startStopButton.setOnClickListener {
            if (BridgeService.running) {
                // The user's explicit Stop is the only thing that
                // clears the wanted flag and cancels the watchdog;
                // a system kill must not do either (see BridgeService).
                ServerWanted.set(this, false)
                Watchdog.cancel(this)
                stopService(Intent(this, BridgeService::class.java))
            } else {
                if (!TokenStore.hasToken(this)) {
                    Toast.makeText(
                        this, "Save a token first", Toast.LENGTH_SHORT
                    ).show()
                    return@setOnClickListener
                }
                if (!isAccessibilityEnabled()) {
                    Toast.makeText(
                        this,
                        "Enable the Accessibility service first (button 1)",
                        Toast.LENGTH_LONG
                    ).show()
                    return@setOnClickListener
                }
                requestNotificationPermissionIfNeeded()
                ContextCompat.startForegroundService(
                    this, Intent(this, BridgeService::class.java)
                )
            }
            refreshStatus()
        }

        findViewById<Button>(R.id.accessibilityButton).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            Toast.makeText(
                this,
                "Turn on Muse Bridge in the Accessibility list",
                Toast.LENGTH_LONG
            ).show()
        }

        findViewById<Button>(R.id.batteryButton).setOnClickListener {
            val intent = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }

        AppLog.init(applicationContext)
        AppLog.setListener { line ->
            runOnUiThread {
                logText.append(line + "\n")
            }
        }
        logText.text = AppLog.all().joinToString("\n")
        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    override fun onDestroy() {
        AppLog.setListener(null)
        super.onDestroy()
    }

    private fun refreshStatus() {
        val running = BridgeService.running
        statusText.text =
            if (running) "Status: RUNNING" else "Status: stopped"
        addressText.text =
            if (running && BridgeService.listenAddresses.isNotEmpty()) {
                "Address: " + BridgeService.listenAddresses.joinToString(", ") { "http://$it" }
            } else {
                "Address: " + (BridgeService.listenAddress?.let { "http://$it" }
                    ?: allIPv4Addresses().joinToString(", ").ifEmpty { "—" })
            }
        val checks = ArrayList<String>()
        checks.add(
            if (isAccessibilityEnabled()) "Accessibility: ON"
            else "Accessibility: OFF — tap button 1"
        )
        checks.add(
            if (TokenStore.hasToken(this)) "Token: saved"
            else "Token: not saved yet"
        )
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        checks.add(
            if (pm.isIgnoringBatteryOptimizations(packageName))
                "Background running: allowed"
            else "Background running: not allowed — tap button 2"
        )
        BridgeSettings.getTailscaleIp(this)?.let {
            checks.add("Tailscale IP override: $it")
        }
        checksText.text = "Checks: " + checks.joinToString(" · ")
        startStopButton.text = if (running) "Stop server" else "Start server"
        // Prefill the override field with the saved value, unless the
        // user is typing a different one right now.
        val saved = BridgeSettings.getTailscaleIp(this) ?: ""
        if (tailscaleIpInput.text.toString() != saved &&
            !tailscaleIpInput.hasFocus()
        ) {
            tailscaleIpInput.setText(saved)
        }
    }

    private fun isAccessibilityEnabled(): Boolean {
        val am = getSystemService(ACCESSIBILITY_SERVICE) as AccessibilityManager
        val enabled = am.getEnabledAccessibilityServiceList(
            AccessibilityServiceInfo.FEEDBACK_ALL_MASK
        )
        // AccessibilityServiceInfo.id is the SHORT flattened name
        // ("com.framecape.musebridge/.BridgeAccessibilityService"),
        // so compare against flattenToShortString, not flattenToString
        // (which gives the long form and never matches).
        val mine = ComponentName(
            this, BridgeAccessibilityService::class.java
        ).flattenToShortString()
        return enabled.any { it.id == mine }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1
            )
        }
    }
}
