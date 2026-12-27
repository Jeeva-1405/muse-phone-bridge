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

    /** Uptime (ms) of the last accessibility event, for the settle wait. */
    @Volatile
    private var lastEventAt: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        AppLog.add("Accessibility service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Record the event time: this is what the settle wait watches.
        // Events fire whenever the screen changes (a tap landing, a
        // page loading, a keyboard appearing), so "no event for 300 ms"
        // means the screen has stopped moving.
        lastEventAt = android.os.SystemClock.uptimeMillis()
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

    /**
     * Wait until accessibility events stop for [quietMs] (default
     * 300 ms), or [timeoutMs] (default 3 s) passes. This replaces
     * fixed sleeps after an action: instead of guessing how long a
     * screen takes to settle, we watch for the screen to actually
     * stop changing. A short grace (100 ms) first lets the action's
     * own first event arrive, so we never return instantly before
     * the screen has had a chance to move. Returns true when the
     * screen went quiet, false on timeout (the caller proceeds
     * anyway — a timeout is not an error, the screen may just be
     * animating).
     */
    fun waitForSettle(quietMs: Long = 300, timeoutMs: Long = 3000): Boolean {
        val start = android.os.SystemClock.uptimeMillis()
        try {
            Thread.sleep(100)
        } catch (e: InterruptedException) {
            // Continue to the quiet check.
        }
        while (true) {
            val quietFor = android.os.SystemClock.uptimeMillis() - lastEventAt
            if (quietFor >= quietMs) return true
            if (android.os.SystemClock.uptimeMillis() - start >= timeoutMs) {
                return false
            }
            try {
                Thread.sleep(50)
            } catch (e: InterruptedException) {
                return false
            }
        }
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

    /**
     * All elements whose text or content description contains [query]
     * (case-insensitive substring). The caller decides what to do with
     * them: exactly one means act on it, several means return the list
     * instead of guessing, none means report "not found".
     */
    fun findMatches(query: String): List<UiElement> {
        val (elements, _, _) = dumpScreen()
        val q = query.lowercase()
        if (q.isBlank()) return emptyList()
        return elements.filter { el ->
            el.text.lowercase().contains(q) ||
                el.desc.lowercase().contains(q)
        }
    }

    /** The foreground package name, or "unknown". */
    fun foregroundPackage(): String {
        val (_, app, _) = dumpScreen()
        return app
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

    /**
     * Swipe repeatedly in [direction] ("down", "up", "left", "right")
     * until an element matching [text] appears, or [maxSwipes] runs
     * out. Each swipe covers 70% of the screen in that direction and
     * waits for the screen to settle before looking. Returns the
     * matching element and how many swipes it took, or (null, swipes)
     * when the text never appeared.
     */
    fun scrollUntil(
        text: String,
        direction: String,
        maxSwipes: Int
    ): Pair<UiElement?, Int> {
        val dm = resources.displayMetrics
        val w = dm.widthPixels
        val h = dm.heightPixels
        val (x1, y1, x2, y2) = when (direction.lowercase()) {
            "up" -> listOf(w / 2, (h * 0.3).toInt(), w / 2, (h * 0.7).toInt())
            "left" -> listOf((w * 0.7).toInt(), h / 2, (w * 0.3).toInt(), h / 2)
            "right" -> listOf((w * 0.3).toInt(), h / 2, (w * 0.7).toInt(), h / 2)
            else -> listOf(w / 2, (h * 0.7).toInt(), w / 2, (h * 0.3).toInt())
        }
        // Check the current screen first — the target may already be
        // visible with no swipe at all.
        var found = findMatches(text).firstOrNull()
        var used = 0
        while (found == null && used < maxSwipes.coerceIn(0, 50)) {
            if (!swipe(x1, y1, x2, y2, 300)) break
            used++
            waitForSettle()
            found = findMatches(text).firstOrNull()
        }
        return found to used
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
            waitForSettle()
        }
        val node = onMain(5000) { findFocusedEditable() } ?: return false
        val done = try {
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
        if (done) waitForSettle()
        return done
    }

    /**
     * Type into a specific field element (found by id or by its label):
     * tap it to focus, then set the text. Returns false when the field
     * cannot be focused or has no editable node.
     */
    fun typeIntoField(field: UiElement, text: String): Boolean {
        tapAt(field.x, field.y)
        waitForSettle()
        val node = onMain(5000) { findFocusedEditable() } ?: return false
        val done = try {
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
        if (done) waitForSettle()
        return done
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
     * Open a URL / deep link with an ACTION_VIEW intent — a web link
     * opens in the browser, a wa.me link opens WhatsApp to that chat,
     * an app deep link opens its app. When [packageName] is given, the
     * intent is restricted to that app. Returns false when nothing can
     * handle the link. The caller checks what actually opened; this
     * only fires the intent.
     */
    fun openLink(uri: String, packageName: String?): Boolean {
        return try {
            val intent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(uri))
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (!packageName.isNullOrBlank()) intent.setPackage(packageName)
            startActivity(intent)
            true
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Screenshot (Android 11+ only). Calls back with a software
     * bitmap, or null when the platform refuses / the API is
     * unavailable. The bitmap is the full-resolution screen; callers
     * downscale it before encoding (a screenshot is only a fallback
     * for when the element list is not enough, so it should stay small).
     */
    fun takeScreenshotBitmap(callback: (android.graphics.Bitmap?) -> Unit) {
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
                            callback(bitmap)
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

    /**
     * Screenshot as a downscaled JPEG (default: max 720 px wide,
     * quality 75). A JPEG at that size is a fraction of the PNG, and
     * screenshots are only a fallback for when the element list is
     * not enough — so small is the point. Calls back with the JPEG
     * bytes, or null when unavailable.
     */
    fun takeScreenshotJpeg(
        maxWidth: Int,
        quality: Int,
        callback: (ByteArray?) -> Unit
    ) {
        takeScreenshotBitmap { bitmap ->
            if (bitmap == null) {
                callback(null)
                return@takeScreenshotBitmap
            }
            try {
                val w = bitmap.width
                val h = bitmap.height
                val scaled = if (w > maxWidth.coerceIn(120, 1920)) {
                    val ratio = maxWidth.toFloat() / w.toFloat()
                    android.graphics.Bitmap.createScaledBitmap(
                        bitmap,
                        maxWidth,
                        (h * ratio).toInt().coerceAtLeast(1),
                        true
                    )
                } else {
                    bitmap
                }
                val out = ByteArrayOutputStream()
                scaled.compress(
                    android.graphics.Bitmap.CompressFormat.JPEG,
                    quality.coerceIn(10, 95), out
                )
                if (scaled !== bitmap) scaled.recycle()
                bitmap.recycle()
                callback(out.toByteArray())
            } catch (e: Exception) {
                try {
                    bitmap.recycle()
                } catch (ignored: Exception) {
                    // Best effort.
                }
                callback(null)
            }
        }
    }

    /** Screenshot as a full-resolution PNG (kept for compatibility). */
    fun takeScreenshotPng(callback: (ByteArray?) -> Unit) {
        takeScreenshotBitmap { bitmap ->
            if (bitmap == null) {
                callback(null)
                return@takeScreenshotBitmap
            }
            try {
                val out = ByteArrayOutputStream()
                bitmap.compress(
                    android.graphics.Bitmap.CompressFormat.PNG,
                    100, out
                )
                bitmap.recycle()
                callback(out.toByteArray())
            } catch (e: Exception) {
                try {
                    bitmap.recycle()
                } catch (ignored: Exception) {
                    // Best effort.
                }
                callback(null)
            }
        }
    }
}
