package com.framecape.musebridge

import android.content.Context
import android.os.Handler
import android.os.Looper
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * The phone-side control API, served over HTTP on the private network.
 *
 * Same tool surface as the laptop leg's MCP tools, so Muse drives the
 * phone exactly the way it drives the laptop:
 *
 *   POST /api/observe    -> UI tree as numbered TEXT (elements list)
 *   POST /api/find       -> rank elements for a description
 *   POST /api/tap        -> tap an element id or x,y coordinates
 *   POST /api/swipe      -> swipe from (x1,y1) to (x2,y2)
 *   POST /api/type       -> type text (optionally tap x,y first)
 *   POST /api/key        -> BACK/HOME/ENTER/... by name
 *   POST /api/back       -> Back key
 *   POST /api/home       -> Home key
 *   POST /api/open_app   -> launch an app by package name
 *   POST /api/screenshot -> PNG bytes (Android 11+ only)
 *   POST /api/confirm    -> record the human's approval for one risky step
 *   POST /api/devices    -> phone status
 *   GET  /health         -> {"ok": true} (no auth; nothing sensitive)
 *
 * Every /api/* call needs `Authorization: Bearer <token>`. The token is
 * the one the user saved in the app. Without it: 401.
 *
 * Safety gate (same as the laptop leg): tapping an element whose label
 * says send / pay / buy / purchase / checkout / delete / remove /
 * uninstall / transfer / submit is REFUSED unless the human confirmed
 * that exact step first with /api/confirm. A refusal means "ask the
 * human in chat" — never retry it a different way round the gate.
 * The gate is a heuristic (it reads labels); the real approval is the
 * human saying yes in chat before Muse calls confirm.
 *
 * There is deliberately NO raw shell endpoint: the only things this
 * server can do are the actions above.
 */
class BridgeHttpServer(
    host: String,
    port: Int,
    private val token: String,
    private val context: Context
) : NanoHTTPD(host, port) {

    companion object {
        const val VERSION = "0.1.0"
        val RISKY_WORDS = listOf(
            "send", "pay", "buy", "purchase", "checkout",
            "delete", "remove", "uninstall", "transfer", "submit"
        )
    }

    private var lastElements: List<UiElement> = emptyList()
    private val confirmations = ArrayList<Pair<String, Long>>()

    private fun service(): BridgeAccessibilityService? =
        BridgeAccessibilityService.instance

    // ---------- NanoHTTPD plumbing ----------

    override fun serve(session: IHTTPSession): Response {
        return try {
            route(session)
        } catch (e: Exception) {
            AppLog.add("HTTP error: ${e.message}")
            jsonError(Response.Status.INTERNAL_ERROR, e.message ?: "error")
        }
    }

    private fun route(session: IHTTPSession): Response {
        val uri = session.uri
        if (uri == "/" || uri == "/health") {
            return jsonOk(
                JSONObject().put("ok", true)
                    .put("app", "muse-phone-bridge")
                    .put("version", VERSION)
            )
        }
        if (!uri.startsWith("/api/")) {
            return jsonError(Response.Status.NOT_FOUND, "unknown path: $uri")
        }
        val auth = session.headers["authorization"] ?: ""
        if (auth != "Bearer $token") {
            return jsonError(Response.Status.UNAUTHORIZED, "unauthorized")
        }
        if (session.method != Method.POST) {
            return jsonError(Response.Status.METHOD_NOT_ALLOWED, "POST only")
        }
        val body = try {
            JSONObject(readBody(session))
        } catch (e: Exception) {
            JSONObject()
        }
        return when (uri) {
            "/api/devices" -> handleDevices()
            "/api/observe" -> handleObserve()
            "/api/find" -> handleFind(body.optString("query", ""))
            "/api/tap" -> handleTap(body)
            "/api/swipe" -> handleSwipe(body)
            "/api/type" -> handleType(body)
            "/api/key" -> handleKey(body.optString("name", ""))
            "/api/back" -> handleGlobalKey("BACK")
            "/api/home" -> handleGlobalKey("HOME")
            "/api/open_app" -> handleOpenApp(body.optString("package", ""))
            "/api/screenshot" -> handleScreenshot()
            "/api/confirm" -> handleConfirm(body.optString("action", ""))
            else -> jsonError(Response.Status.NOT_FOUND, "unknown tool: $uri")
        }
    }

    private fun readBody(session: IHTTPSession): String {
        val len = session.headers["content-length"]?.toIntOrNull() ?: 0
        if (len <= 0) return ""
        val buf = ByteArray(len)
        var read = 0
        while (read < len) {
            val n = session.inputStream.read(buf, read, len - read)
            if (n < 0) break
            read += n
        }
        return String(buf, 0, read, Charsets.UTF_8)
    }

    private fun jsonOk(obj: JSONObject): Response =
        newFixedLengthResponse(
            Response.Status.OK, "application/json", obj.toString()
        )

    private fun ok(text: String): Response =
        jsonOk(JSONObject().put("ok", true).put("result", text))

    private fun jsonError(status: Response.Status, message: String): Response =
        newFixedLengthResponse(
            status, "application/json",
            JSONObject().put("ok", false).put("error", message).toString()
        )

    private fun needService(): BridgeAccessibilityService =
        service() ?: throw IllegalStateException(
            "accessibility service is not enabled. On the phone: Settings > "
                + "Accessibility > Muse Bridge, and turn it on."
        )

    // ---------- Handlers ----------

    private fun handleDevices(): Response {
        val svc = service()
        val obj = JSONObject()
            .put("ok", true)
            .put("model", android.os.Build.MODEL)
            .put("android_version", android.os.Build.VERSION.RELEASE)
            .put("accessibility_enabled", svc != null)
            .put("app", "muse-phone-bridge")
            .put("version", VERSION)
        return jsonOk(obj)
    }

    private fun handleObserve(): Response {
        val svc = needService()
        val (elements, app, size) = svc.dumpScreen()
        lastElements = elements
        val arr = JSONArray()
        for (el in elements) {
            arr.put(
                JSONObject()
                    .put("id", el.id)
                    .put("class", el.cls)
                    .put("text", el.text)
                    .put("desc", el.desc)
                    .put("x", el.x)
                    .put("y", el.y)
                    .put("clickable", el.clickable)
            )
        }
        return jsonOk(
            JSONObject()
                .put("ok", true)
                .put("size", size)
                .put("app", app)
                .put("elements", arr)
        )
    }

    private fun handleFind(query: String): Response {
        if (lastElements.isEmpty()) {
            return jsonError(
                Response.Status.BAD_REQUEST,
                "no observation yet — call observe first."
            )
        }
        val q = query.lowercase()
        val scored = lastElements.mapNotNull { el ->
            val text = el.text.lowercase()
            val desc = el.desc.lowercase()
            val cls = el.cls.lowercase()
            val score = when {
                text == q -> 1.0
                q in text -> 0.9
                q in desc -> 0.8
                q in cls -> 0.5
                q.split(" ").any { it.isNotEmpty() && (it in text || it in desc) } -> 0.4
                else -> null
            } ?: return@mapNotNull null
            score to el
        }.sortedByDescending { it.first }
        if (scored.isEmpty()) return ok("decision=other\n(no match)")
        val lines = ArrayList<String>()
        lines.add("decision=${scored[0].second.id}")
        for ((score, el) in scored.take(5)) {
            lines.add(
                "${el.id} ${el.cls} \"${el.text.ifEmpty { el.desc }}\" " +
                    "score=${"%.2f".format(score)}"
            )
        }
        return ok(lines.joinToString("\n"))
    }

    private fun riskyWord(el: UiElement): String? {
        val label = "${el.text} ${el.desc}".lowercase()
        return RISKY_WORDS.firstOrNull { it in label }
    }

    private fun requireConfirm(el: UiElement) {
        val word = riskyWord(el) ?: return
        val now = System.currentTimeMillis()
        val label = "${el.text} ${el.desc}".lowercase()
        val confirmed = confirmations.any { (text, at) ->
            now - at <= 10 * 60 * 1000 &&
                (word in text.lowercase() ||
                    label.split(" ").any { it.isNotEmpty() && it in text.lowercase() })
        }
        if (!confirmed) {
            throw IllegalStateException(
                "Needs the human: tapping '${el.text.ifEmpty { el.desc }}' "
                    + "looks like a '$word' action. Ask the user in chat "
                    + "first, then call confirm with what they agreed to, "
                    + "and only then tap it."
            )
        }
    }

    private fun handleTap(body: JSONObject): Response {
        val svc = needService()
        val id = body.optString("id", "")
        if (id.isNotEmpty()) {
            val el = lastElements.firstOrNull { it.id == id }
                ?: return jsonError(
                    Response.Status.BAD_REQUEST,
                    "no element $id in the last observe. Call observe first."
                )
            requireConfirm(el)
            val done = svc.tapNode(id)
            if (!done) return jsonError(
                Response.Status.INTERNAL_ERROR, "tap failed (node gone?)"
            )
            return ok("ok (tap ${el.id} @${el.x},${el.y})")
        }
        val x = body.optInt("x", -1)
        val y = body.optInt("y", -1)
        if (x < 0 || y < 0) {
            return jsonError(
                Response.Status.BAD_REQUEST,
                "tap needs an element id or x and y."
            )
        }
        if (!svc.tapAt(x, y)) {
            return jsonError(
                Response.Status.INTERNAL_ERROR, "tap failed"
            )
        }
        return ok("ok (tap @$x,$y)")
    }

    private fun handleSwipe(body: JSONObject): Response {
        val svc = needService()
        val ok = svc.swipe(
            body.optInt("x1", 0), body.optInt("y1", 0),
            body.optInt("x2", 0), body.optInt("y2", 0),
            body.optInt("duration_ms", 300).toLong().coerceIn(50, 5000)
        )
        if (!ok) return jsonError(Response.Status.INTERNAL_ERROR, "swipe failed")
        return ok(
            "ok (swipe ${body.optInt("x1", 0)},${body.optInt("y1", 0)} -> " +
                "${body.optInt("x2", 0)},${body.optInt("y2", 0)})"
        )
    }

    private fun handleType(body: JSONObject): Response {
        val svc = needService()
        val text = body.optString("text", "")
        if (text.isEmpty()) {
            return jsonError(Response.Status.BAD_REQUEST, "type needs text.")
        }
        val x = if (body.has("x")) body.optInt("x") else null
        val y = if (body.has("y")) body.optInt("y") else null
        if (!svc.typeText(text, x, y)) {
            return jsonError(
                Response.Status.INTERNAL_ERROR,
                "could not type (no focused text field?)"
            )
        }
        return ok("ok (typed ${text.length} chars)")
    }

    private fun handleKey(name: String): Response {
        val svc = needService()
        if (name.isBlank()) {
            return jsonError(Response.Status.BAD_REQUEST, "key needs a name.")
        }
        if (svc.globalKey(name)) return ok("ok (key $name)")
        if (svc.labelledKey(name)) return ok("ok (key $name)")
        return jsonError(
            Response.Status.BAD_REQUEST,
            "key $name is not available here. Supported: BACK, HOME, " +
                "RECENTS, NOTIFICATIONS, QUICK_SETTINGS, POWER, and " +
                "ENTER/DELETE/TAB when a matching key is on screen."
        )
    }

    private fun handleGlobalKey(name: String): Response {
        val svc = needService()
        if (!svc.globalKey(name)) {
            return jsonError(
                Response.Status.INTERNAL_ERROR, "key $name failed"
            )
        }
        return ok("ok (key $name)")
    }

    private fun handleOpenApp(packageName: String): Response {
        val svc = needService()
        if (!packageName.matches(Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$"))) {
            return jsonError(
                Response.Status.BAD_REQUEST,
                "$packageName does not look like a package name."
            )
        }
        if (!svc.openApp(packageName)) {
            return jsonError(
                Response.Status.BAD_REQUEST,
                "could not launch $packageName (not installed?)"
            )
        }
        return ok("ok (launched $packageName)")
    }

    private fun handleScreenshot(): Response {
        val svc = needService()
        val latch = CountDownLatch(1)
        val result = AtomicReference<ByteArray?>()
        svc.takeScreenshotPng { bytes ->
            result.set(bytes)
            latch.countDown()
        }
        latch.await(10, TimeUnit.SECONDS)
        val bytes = result.get()
            ?: return jsonError(
                Response.Status.INTERNAL_ERROR,
                "screenshot unavailable (needs Android 11+ and the " +
                    "accessibility service running)"
            )
        return newFixedLengthResponse(
            Response.Status.OK, "image/png",
            ByteArrayInputStream(bytes), bytes.size.toLong()
        )
    }

    private fun handleConfirm(action: String): Response {
        if (action.isBlank()) {
            return jsonError(
                Response.Status.BAD_REQUEST, "confirm needs an action."
            )
        }
        confirmations.add(action.trim() to System.currentTimeMillis())
        AppLog.add("Confirmed by human: $action")
        return ok("confirmed: ${action.trim()} (valid 10 minutes)")
    }
}

/** Prefer a Tailscale address (100.64.0.0/10), else the Wi-Fi address. */
fun pickBindHost(): String {
    try {
        val ifaces = NetworkInterface.getNetworkInterfaces()
        var wifi: String? = null
        while (ifaces.hasMoreElements()) {
            val ni = ifaces.nextElement()
            if (!ni.isUp || ni.isLoopback) continue
            for (addr in ni.inetAddresses) {
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    val ip = addr.hostAddress ?: continue
                    if (ip.startsWith("100.")) {
                        val second = ip.split(".").getOrNull(1)?.toIntOrNull()
                        if (second != null && second in 64..127) return ip
                    }
                    if (wifi == null) wifi = ip
                }
            }
        }
        return wifi ?: "0.0.0.0"
    } catch (e: Exception) {
        return "0.0.0.0"
    }
}

/** All IPv4 addresses on the phone, for display (Wi-Fi + Tailscale). */
fun allIPv4Addresses(): List<String> {
    val out = ArrayList<String>()
    try {
        val ifaces = NetworkInterface.getNetworkInterfaces()
        while (ifaces.hasMoreElements()) {
            val ni = ifaces.nextElement()
            if (!ni.isUp || ni.isLoopback) continue
            for (addr in ni.inetAddresses) {
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    out.add(addr.hostAddress ?: continue)
                }
            }
        }
    } catch (e: Exception) {
        // Ignore; the caller shows "—".
    }
    return out
}
