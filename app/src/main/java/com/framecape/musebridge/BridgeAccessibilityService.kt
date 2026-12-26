package com.framecape.musebridge

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * The eyes and hands of the bridge.
 *
 * This is a standard Android AccessibilityService: it can read the
 * screen (the accessibility tree) and act on it (tap, swipe, type,
 * back/home) — no root, no ADB, no extra app needed. It only does
 * anything while the user has the bridge server running.
 *
 * It is deliberately a "dumb executor": the safety gate (confirm
 * before send/pay/delete/...) lives in HttpServer, which checks the
 * element label before calling anything here.
 */
class BridgeAccessibilityService : AccessibilityService() {

    companion object {
        var instance: BridgeAccessibilityService? = null
            private set
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        AppLog.add("Accessibility service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // We poll the windows on demand (observe), so events are only
        // used to know the screen changed. Nothing to do here.
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    /**
     * Run a block on the main thread and wait for it. Tree reads use
     * this. Gestures deliberately do NOT: their completion callback is
     * delivered on the main thread, so waiting for it there would
     * deadlock — gestures run on the caller's thread instead.
     */
    private fun <T> onMain(timeoutMs: Long, block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val ref = AtomicReference<T?>()
        val err = AtomicReference<Exception?>()
        val latch = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post {
            try {
                ref.set(block())
            } catch (e: Exception) {
                err.set(e)
            } finally {
                latch.countDown()
            }
        }
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            throw RuntimeException("timed out waiting for the main thread")
        }
        err.get()?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return ref.get() as T
    }

    /** Screen size as "1080x2400". */
    fun screenSize(): String {
        val dm = resources.displayMetrics
        return "${dm.widthPixels}x${dm.heightPixels}"
    }

    /** Dump the current screen: elements + the foreground package. */
    fun dumpScreen(): Triple<List<UiElement>, String, String> = onMain(5000) {
        val elements = ArrayList<UiElement>()
        var app = "unknown"
        val active = windows.firstOrNull { it.isActive }
        if (active != null) {
            app = active.root?.packageName?.toString() ?: "unknown"
        }
        for (window in windows) {
            val root = window.root ?: continue
            elements.addAll(flattenTree(root))
        }
        // Re-number ids across all windows, in order.
        val numbered = elements.mapIndexed { i, el -> el.copy(id = "n${i + 1}") }
        Triple(numbered, app, screenSize())
    }

    /** Find a node by its global id from the last dump. Re-dumps first,
     *  because ids are assigned across all windows in dump order. */
    fun findNode(id: String): AccessibilityNodeInfo? {
        val (elements, _, _) = dumpScreen()
        val el = elements.firstOrNull { it.id == id } ?: return null
        for (window in windows) {
            val found = findByPoint(window.root, el.x, el.y)
            if (found != null) return found
        }
        return null
    }

    /** Tap an element by its id from the last dump. */
    fun tapNode(id: String): Boolean {
        val node = findNode(id) ?: return false
        val bounds = android.graphics.Rect()
        node.getBoundsInScreen(bounds)
        return tapAt(bounds.centerX(), bounds.centerY())
    }

    private fun findByPoint(node: AccessibilityNodeInfo?, x: Int, y: Int): AccessibilityNodeInfo? {
        if (node == null) return null
        val bounds = android.graphics.Rect()
        node.getBoundsInScreen(bounds)
        if (bounds.contains(x, y)) {
            // Deepest matching child wins.
            for (i in 0 until node.childCount) {
                val child = findByPoint(node.getChild(i), x, y)
                if (child != null) return child
            }
            return node
        }
        return null
    }

    /** Tap at screen coordinates. Returns true if the gesture completed. */
    fun tapAt(x: Int, y: Int): Boolean {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        return runGesture(path, 80)
    }

    /** Swipe from (x1,y1) to (x2,y2). */
    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean {
        val path = Path().apply {
            moveTo(x1.toFloat(), y1.toFloat())
            lineTo(x2.toFloat(), y2.toFloat())
        }
        return runGesture(path, durationMs.coerceIn(50, 5000))
    }

    private fun runGesture(path: Path, durationMs: Long): Boolean {
        val latch = CountDownLatch(1)
        val ok = AtomicBoolean(false)
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val desc = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(desc, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription) {
                ok.set(true)
                latch.countDown()
            }

            override fun onCancelled(gestureDescription: GestureDescription) {
                latch.countDown()
            }
        }, null)
        latch.await(5, TimeUnit.SECONDS)
        return ok.get()
    }

    /**
     * Type text into the currently focused editable field.
     * If x/y are given, tap there first to focus the field.
     * Uses ACTION_SET_TEXT — the supported way to enter text — so it
     * handles Unicode, unlike adb `input text`.
     */
    fun typeText(text: String, x: Int?, y: Int?): Boolean {
        if (x != null && y != null) {
            tapAt(x, y)
            Thread.sleep(300)
        }
        val node = onMain(5000) { findFocusedEditable() } ?: return false
        return try {
            onMain(5000) {
                node.refresh()
                val args = android.os.Bundle().apply {
                    putCharSequence(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        text
                    )
                }
                node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            }
        } catch (e: Exception) {
            false
        }
    }

    private fun findFocusedEditable(): AccessibilityNodeInfo? {
        for (window in windows) {
            val found = findEditable(window.root)
            if (found != null) return found
        }
        return null
    }

    private fun findEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isFocused && node.isEditable) return node
        for (i in 0 until node.childCount) {
            val child = findEditable(node.getChild(i))
            if (child != null) return child
        }
        return null
    }

    /** Global-action keys: BACK, HOME, RECENTS, NOTIFICATIONS, QUICK_SETTINGS, POWER. */
    fun globalKey(name: String): Boolean {
        val action = when (name.uppercase()) {
            "BACK" -> GLOBAL_ACTION_BACK
            "HOME" -> GLOBAL_ACTION_HOME
            "RECENTS" -> GLOBAL_ACTION_RECENTS
            "NOTIFICATIONS" -> GLOBAL_ACTION_NOTIFICATIONS
            "QUICK_SETTINGS" -> GLOBAL_ACTION_QUICK_SETTINGS
            "POWER" -> GLOBAL_ACTION_POWER_DIALOG
            else -> return false
        }
        return performGlobalAction(action)
    }

    /**
     * Best-effort keys that have no global action (ENTER, DELETE, TAB):
     * look for a clickable on-screen key with that label — including the
     * on-screen keyboard's keys, which appear in the accessibility tree
     * — and tap it. Returns false when no such key is visible.
     */
    fun labelledKey(name: String): Boolean {
        val wanted = when (name.uppercase()) {
            "ENTER" -> setOf("enter", "done", "go", "search", "send", "next")
            "DELETE" -> setOf("delete")
            "TAB" -> setOf("tab", "next")
            else -> return false
        }
        val target = onMain(5000) {
            var found: AccessibilityNodeInfo? = null
            for (window in windows) {
                found = findLabelled(window.root, wanted)
                if (found != null) break
            }
            found
        } ?: return false
        val bounds = android.graphics.Rect()
        target.getBoundsInScreen(bounds)
        return tapAt(bounds.centerX(), bounds.centerY())
    }

    private fun findLabelled(
        node: AccessibilityNodeInfo?,
        wanted: Set<String>
    ): AccessibilityNodeInfo? {
        if (node == null) return null
        val label = (node.text?.toString().orEmpty() + " " +
            node.contentDescription?.toString().orEmpty()).trim().lowercase()
        if (node.isClickable && label in wanted) return node
        for (i in 0 until node.childCount) {
            val child = findLabelled(node.getChild(i), wanted)
            if (child != null) return child
        }
        return null
    }

    /** Launch an app by package name. */
    fun openApp(packageName: String): Boolean {
        return try {
            val intent = packageManager.getLaunchIntentForPackage(packageName)
                ?: return false
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            true
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Screenshot (Android 11+ only). Calls back with PNG bytes, or null
     * when the platform refuses / the API is unavailable.
     */
    fun takeScreenshotPng(callback: (ByteArray?) -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            callback(null)
            return
        }
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        try {
                            // ScreenshotResult has no getBitmap() on API
                            // 30-35: it carries a HardwareBuffer. Wrap it,
                            // copy it to a software bitmap, then encode.
                            val buffer = result.hardwareBuffer
                            val hwBitmap = android.graphics.Bitmap
                                .wrapHardwareBuffer(buffer, result.colorSpace)
                            if (hwBitmap == null) {
                                buffer.close()
                                callback(null)
                                return
                            }
                            val bitmap = hwBitmap.copy(
                                android.graphics.Bitmap.Config.ARGB_8888,
                                false
                            )
                            hwBitmap.recycle()
                            buffer.close()
                            if (bitmap == null) {
                                callback(null)
                                return
                            }
                            val out = ByteArrayOutputStream()
                            bitmap.compress(
                                android.graphics.Bitmap.CompressFormat.PNG,
                                100, out
                            )
                            bitmap.recycle()
                            callback(out.toByteArray())
                        } catch (e: Exception) {
                            callback(null)
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        callback(null)
                    }
                }
            )
        } catch (e: Exception) {
            callback(null)
        }
    }
}
