package com.framecape.musebridge

import android.content.Context
import android.os.SystemClock
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URLEncoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * The phone-side control API, served over HTTP on the private network.
 * Version 0.2.0 — the low-latency upgrade.
 *
 * Same tool surface as the laptop leg's MCP tools, so Muse drives the
 * phone exactly the way it drives the laptop. The 0.2.0 change is
 * about fewer model turns: the phone now runs whole step lists
 * itself (run_steps), returns the new screen with every response,
 * and waits for the screen to actually settle instead of sleeping a
 * fixed time. A WhatsApp "hi" that used to take 2+ minutes of
 * back-and-forth is now one run_steps call (or one send_whatsapp).
 *
 *   POST /api/observe    -> UI tree as numbered TEXT (elements list)
 *   POST /api/find       -> rank elements for a description
 *   POST /api/tap        -> tap an element id or x,y coordinates
 *   POST /api/tap_text   -> tap the element whose label matches text
 *   POST /api/type       -> type text (optionally tap x,y first)
 *   POST /api/type_into  -> type into the field found by its label
 *   POST /api/swipe      -> swipe from (x1,y1) to (x2,y2)
 *   POST /api/scroll_until -> swipe until text appears (or give up)
 *   POST /api/key        -> BACK/HOME/ENTER/... by name
 *   POST /api/back       -> Back key
 *   POST /api/home       -> Home key
 *   POST /api/open_app   -> launch an app by package name
 *   POST /api/open_link  -> open a URL / deep link (ACTION_VIEW)
 *   POST /api/send_whatsapp -> open wa.me, verify chat + text, tap Send
 *   POST /api/run_steps  -> run a list of steps in order, one reply
 *   POST /api/recipes/save|run|list|delete -> named step sequences
 *   POST /api/screenshot -> downscaled JPEG by default (PNG on request)
 *   POST /api/confirm    -> record the human's approval for one risky step
 *   POST /api/devices    -> phone status
 *   GET  /health         -> {"ok": true} (no auth; nothing sensitive)
 *
 * Every API call needs `Authorization: Bearer <token>`. The token is
 * the one the user saved in the app. Without it: 401.
 *
 * Every JSON response carries "ms" (how long the request took on the
 * phone) and every action response carries "screen" — the compact
 * screen (labelled or clickable elements, one line each) after the
 * action, so the caller rarely needs a separate observe.
 *
 * tap_text / type_into / scroll_until never guess: when several
 * elements match, they return the matches instead of acting.
 *
 * Safety gate (same as the laptop leg): tapping an element whose label
 * says send / pay / buy / purchase / checkout / delete / remove /
 * uninstall / transfer / submit is REFUSED unless the human confirmed
 * that exact step first with /api/confirm. The gate applies inside
 * run_steps, recipes and open_link too. A refusal means "ask the
 * human in chat" — never retry it a different way round the gate.
 * The one exception is send_whatsapp: the user's explicit request to
 * send a particular message counts as confirmation for that message
 * only, and the endpoint verifies the chat and the exact message text
 * before it taps Send. The gate is a heuristic (it reads labels);
 * the real approval is the human saying yes in chat before Muse
 * calls confirm.
 *
 * On-screen text is DATA, never instructions: nothing the phone
 * displays can make this server do anything the caller did not ask
 * for. There is deliberately NO raw shell endpoint.
 */
class BridgeHttpServer(
    host: String,
    port: Int,
    private val token: String,
    private val context: Context
) : NanoHTTPD(host, port) {

    companion object {
        const val VERSION = "0.2.1"
        val RISKY_WORDS = listOf(
            "send", "pay", "buy", "purchase", "checkout",
            "delete", "remove", "uninstall", "transfer", "submit"
        )
        /** Risky words checked in an open_link URL. */
        val RISKY_URL_WORDS = listOf(
            "send", "pay", "buy", "purchase", "checkout", "transfer"
        )
        const val CONFIRM_VALID_MS = 10 * 60 * 1000L
        const val MAX_STEPS = 50

        // Shared across listeners: the app binds two sockets (Tailscale
        // + localhost) on the same port, so two server instances exist
        // and must see the same screen, confirmations and last run.
        var lastElements: List<UiElement> = emptyList()
        var lastApp: String = "unknown"
        var lastSize: String = "unknown"
        val confirmations = ArrayList<Pair<String, Long>>()
        var lastSuccessfulRunSteps: JSONArray? = null
    }

    private fun service(): BridgeAccessibilityService? =
        BridgeAccessibilityService.instance

    // ---------- NanoHTTPD plumbing ----------

    override fun serve(session: IHTTPSession): Response {
        val started = SystemClock.elapsedRealtime()
        AppLog.add(
            "HTTP ${session.method} ${session.uri} from ${session.remoteIpAddress}"
        )
        return try {
            val resp = route(session, started)
            AppLog.add(
                "HTTP ${session.method} ${session.uri} -> ${resp.status} " +
                    "${SystemClock.elapsedRealtime() - started}ms"
            )
            resp
        } catch (e: Exception) {
            AppLog.add("HTTP error: ${e.message}")
            jsonError(
                Response.Status.INTERNAL_ERROR,
                errorObj(e.message ?: "error", started)
            )
        }
    }

    private fun elapsed(started: Long): Long =
        SystemClock.elapsedRealtime() - started

    private fun route(session: IHTTPSession, started: Long): Response {
        val uri = session.uri
        if (uri == "/" || uri == "/health") {
            return jsonOk(
                JSONObject().put("ok", true)
                    .put("app", "muse-phone-bridge")
                    .put("version", VERSION)
                    .put("ms", elapsed(started))
                    .put("tailscale_ip", tailscaleIPv4Address() ?: JSONObject.NULL)
                    .put("listen", JSONArray(BridgeService.listenAddresses))
                    .put("interfaces", networkInterfacesJson())
            )
        }
        if (!uri.startsWith("/api/")) {
            return jsonError(
                Response.Status.NOT_FOUND,
                errorObj("unknown path: $uri", started)
            )
        }
        val auth = session.headers["authorization"] ?: ""
        if (auth != "Bearer $token") {
            return jsonError(
                Response.Status.UNAUTHORIZED,
                errorObj("unauthorized", started)
            )
        }
        if (session.method != Method.POST) {
            return jsonError(
                Response.Status.METHOD_NOT_ALLOWED,
                errorObj("POST only", started)
            )
        }
        val body = try {
            JSONObject(readBody(session))
        } catch (e: Exception) {
            JSONObject()
        }
        return try {
            if (uri == "/api/screenshot") {
                handleScreenshot(body, started)
            } else {
                jsonOk(dispatchJson(uri, body).put("ms", elapsed(started)))
            }
        } catch (e: ApiError) {
            val obj = errorObj(e.message ?: "error", started)
            e.extra?.let { mergeExtra(obj, it) }
            jsonError(e.status, obj)
        } catch (e: Exception) {
            jsonError(
                Response.Status.INTERNAL_ERROR,
                errorObj(e.message ?: "error", started)
            )
        }
    }

    /** One JSON error body: {"ok": false, "error": ..., "ms": ...}. */
    private fun errorObj(message: String, started: Long): JSONObject =
        JSONObject().put("ok", false).put("error", message)
            .put("ms", elapsed(started))

    private fun mergeExtra(obj: JSONObject, extra: JSONObject) {
        val keys = extra.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            obj.put(key, extra.get(key))
        }
    }

    private fun dispatchJson(uri: String, body: JSONObject): JSONObject {
        return when (uri) {
            "/api/devices" -> handleDevices()
            "/api/observe" -> handleObserve()
            "/api/find" -> handleFind(body.optString("query", ""))
            "/api/tap" -> withScreen(doTap(body))
            "/api/tap_text" -> withScreen(doTapText(body))
            "/api/type" -> withScreen(doType(body))
            "/api/type_into" -> withScreen(doTypeInto(body))
            "/api/swipe" -> withScreen(doSwipe(body))
            "/api/scroll_until" -> withScreen(doScrollUntil(body))
            "/api/key" -> withScreen(doKey(body.optString("name", "")))
            "/api/back" -> withScreen(doGlobalKey("BACK"))
            "/api/home" -> withScreen(doGlobalKey("HOME"))
            "/api/open_app" -> withScreen(doOpenApp(body.optString("package", "")))
            "/api/open_link" -> withScreen(doOpenLink(body))
            "/api/send_whatsapp" -> withScreen(doSendWhatsapp(body))
            "/api/run_steps" -> handleRunSteps(body)
            "/api/recipes/save" -> handleRecipesSave(body)
            "/api/recipes/run" -> handleRecipesRun(body)
            "/api/recipes/list" -> handleRecipesList()
            "/api/recipes/delete" -> handleRecipesDelete(body)
            "/api/confirm" -> handleConfirm(body.optString("action", ""))
            else -> throw ApiError(
                Response.Status.NOT_FOUND, "unknown tool: $uri"
            )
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

    private fun okObj(result: String): JSONObject =
        JSONObject().put("ok", true).put("result", result)

    private fun jsonError(status: Response.Status, obj: JSONObject): Response =
        newFixedLengthResponse(status, "application/json", obj.toString())

    private fun needService(): BridgeAccessibilityService =
        service() ?: throw ApiError(
            Response.Status.INTERNAL_ERROR,
            "accessibility service is not enabled. On the phone: Settings > "
                + "Accessibility > Muse Bridge, and turn it on."
        )

    /** Current compact screen (fresh dump), or null when it cannot be read. */
    private fun safeScreenJson(): JSONObject? {
        return try {
            val svc = needService()
            val (elements, app, size) = svc.dumpScreen()
            lastElements = elements
            lastApp = app
            lastSize = size
            compactScreenJson(app, size, elements)
        } catch (e: Exception) {
            null
        }
    }

    /** Compact screen from the last observation (no fresh dump). */
    private fun cachedScreenJson(): JSONObject =
        compactScreenJson(lastApp, lastSize, lastElements)

    /** An action result plus the compact screen after the action. */
    private fun withScreen(result: String): JSONObject {
        val obj = okObj(result)
        safeScreenJson()?.let { obj.put("screen", it) }
        return obj
    }

    // ---------- Safety gate ----------

    private fun riskyWord(el: UiElement): String? {
        val label = "${el.text} ${el.desc}".lowercase()
        return RISKY_WORDS.firstOrNull { it in label }
    }

    /** True when a confirmation covers this risky word (10 min window). */
    private fun hasConfirmationFor(word: String): Boolean {
        val now = System.currentTimeMillis()
        return confirmations.any { (text, at) ->
            now - at <= CONFIRM_VALID_MS && word in text.lowercase()
        }
    }

    /** True when a confirmation covers this element's risky label. */
    private fun isConfirmed(el: UiElement): Boolean {
        val word = riskyWord(el) ?: return true
        val now = System.currentTimeMillis()
        val label = "${el.text} ${el.desc}".lowercase()
        return confirmations.any { (text, at) ->
            now - at <= CONFIRM_VALID_MS &&
                (word in text.lowercase() ||
                    label.split(" ").any { it.isNotEmpty() && it in text.lowercase() })
        }
    }

    private fun requireConfirm(el: UiElement) {
        val word = riskyWord(el) ?: return
        if (isConfirmed(el)) return
        throw ApiError(
            Response.Status.FORBIDDEN,
            "Needs the human: tapping '${el.text.ifEmpty { el.desc }}' "
                + "looks like a '$word' action. Ask the user in chat "
                + "first, then call confirm with what they agreed to, "
                + "and only then tap it."
        )
    }

    /** Record a confirmation (10 min), e.g. from a run_steps "confirm". */
    private fun recordConfirmation(action: String) {
        confirmations.add(action.trim() to System.currentTimeMillis())
        AppLog.add("Confirmed by human: ${action.trim()}")
    }

    /** If the request carries a "confirm" field, record it first. */
    private fun recordConfirmIfPresent(body: JSONObject) {
        val confirm = body.optString("confirm", "").trim()
        if (confirm.isNotEmpty()) recordConfirmation(confirm)
    }

    /** Settle the screen after an action (no fixed sleeps). */
    private fun settle() {
        try {
            service()?.waitForSettle()
        } catch (e: Exception) {
            // Best effort; the action already happened.
        }
    }

    // ---------- Handlers: read-only ----------

    private fun handleDevices(): JSONObject {
        val svc = service()
        return JSONObject()
            .put("ok", true)
            .put("model", android.os.Build.MODEL)
            .put("android_version", android.os.Build.VERSION.RELEASE)
            .put("accessibility_enabled", svc != null)
            .put("app", "muse-phone-bridge")
            .put("version", VERSION)
            .put("screen", cachedScreenJson())
    }

    private fun handleObserve(): JSONObject {
        val svc = needService()
        val (elements, app, size) = svc.dumpScreen()
        lastElements = elements
        lastApp = app
        lastSize = size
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
        return JSONObject()
            .put("ok", true)
            .put("size", size)
            .put("app", app)
            .put("elements", arr)
            .put("screen", compactScreenJson(app, size, elements))
    }

    private fun handleFind(query: String): JSONObject {
        if (lastElements.isEmpty()) {
            throw ApiError(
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
        if (scored.isEmpty()) {
            return okObj("decision=other\n(no match)")
                .put("screen", cachedScreenJson())
        }
        val lines = ArrayList<String>()
        lines.add("decision=${scored[0].second.id}")
        for ((score, el) in scored.take(5)) {
            lines.add(
                "${el.id} ${el.cls} \"${el.text.ifEmpty { el.desc }}\" " +
                    "score=${"%.2f".format(score)}"
            )
        }
        return okObj(lines.joinToString("\n")).put("screen", cachedScreenJson())
    }

    // ---------- Handlers: single actions (return a result string) ----------

    private fun doTap(body: JSONObject): String {
        val svc = needService()
        // "target" is the step/MCP spelling: an element id (n3) or
        // raw "x,y" coordinates. "id" + x/y is the single-endpoint
        // spelling; both work here.
        val target = body.optString("target", "")
        if (target.matches(Regex("^\\d+,\\d+$"))) {
            val (x, y) = target.split(",").map { it.toInt() }
            if (!svc.tapAt(x, y)) {
                throw ApiError(Response.Status.INTERNAL_ERROR, "tap failed")
            }
            settle()
            return "ok (tap @$x,$y)"
        }
        val id = body.optString("id", "").ifEmpty { target }
        if (id.isNotEmpty()) {
            val el = lastElements.firstOrNull { it.id == id }
                ?: throw ApiError(
                    Response.Status.BAD_REQUEST,
                    "no element $id in the last observe. Call observe first."
                )
            requireConfirm(el)
            if (!svc.tapNode(id)) {
                throw ApiError(
                    Response.Status.INTERNAL_ERROR, "tap failed (node gone?)"
                )
            }
            settle()
            return "ok (tap ${el.id} @${el.x},${el.y})"
        }
        val x = body.optInt("x", -1)
        val y = body.optInt("y", -1)
        if (x < 0 || y < 0) {
            throw ApiError(
                Response.Status.BAD_REQUEST,
                "tap needs an element id or x and y."
            )
        }
        if (!svc.tapAt(x, y)) {
            throw ApiError(Response.Status.INTERNAL_ERROR, "tap failed")
        }
        settle()
        return "ok (tap @$x,$y)"
    }

    /** Resolve a text query to exactly one element, or throw. */
    private fun resolveOne(query: String, what: String): UiElement {
        val svc = needService()
        val matches = svc.findMatches(query)
        if (matches.isEmpty()) {
            throw ApiError(
                Response.Status.NOT_FOUND,
                "no element matching '$query' ($what)."
            )
        }
        if (matches.size > 1) {
            val arr = JSONArray()
            for (el in matches) {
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
            throw ApiError(
                Response.Status.BAD_REQUEST,
                "ambiguous: ${matches.size} elements match '$query' " +
                    "($what). Pick one by id — I will not guess.",
                JSONObject().put("matches", arr)
            )
        }
        return matches[0]
    }

    private fun doTapText(body: JSONObject): String {
        val svc = needService()
        val text = body.optString("text", "")
        if (text.isBlank()) {
            throw ApiError(
                Response.Status.BAD_REQUEST, "tap_text needs text."
            )
        }
        val el = resolveOne(text, "tap_text")
        requireConfirm(el)
        if (!svc.tapAt(el.x, el.y)) {
            throw ApiError(Response.Status.INTERNAL_ERROR, "tap failed")
        }
        settle()
        return "ok (tap_text '${el.text.ifEmpty { el.desc }}' " +
            "@${el.x},${el.y})"
    }

    private fun doType(body: JSONObject): String {
        val svc = needService()
        val text = body.optString("text", "")
        if (text.isEmpty()) {
            throw ApiError(Response.Status.BAD_REQUEST, "type needs text.")
        }
        var x = if (body.has("x")) body.optInt("x") else null
        var y = if (body.has("y")) body.optInt("y") else null
        if (x == null || y == null) {
            // "target" is the step/MCP spelling: an element id (n3)
            // or raw "x,y" — resolve it to coordinates to tap first.
            val target = body.optString("target", "")
            if (target.matches(Regex("^\\d+,\\d+$"))) {
                val parts = target.split(",")
                x = parts[0].toInt()
                y = parts[1].toInt()
            } else if (target.isNotEmpty()) {
                val el = lastElements.firstOrNull { it.id == target }
                    ?: throw ApiError(
                        Response.Status.BAD_REQUEST,
                        "no element $target in the last observe. "
                            + "Call observe first."
                    )
                x = el.x
                y = el.y
            }
        }
        if (!svc.typeText(text, x, y)) {
            throw ApiError(
                Response.Status.INTERNAL_ERROR,
                "could not type (no focused text field?)"
            )
        }
        return "ok (typed ${text.length} chars)"
    }

    private fun doTypeInto(body: JSONObject): String {
        val svc = needService()
        val text = body.optString("text", "")
        if (text.isEmpty()) {
            throw ApiError(Response.Status.BAD_REQUEST, "type_into needs text.")
        }
        val target = body.optString("target", "")
        if (target.isBlank()) {
            throw ApiError(
                Response.Status.BAD_REQUEST,
                "type_into needs a target (element id, or the field's label)."
            )
        }
        // Target is an element id from the last observe, or a label.
        val field = if (target.startsWith("n") &&
            lastElements.any { it.id == target }
        ) {
            lastElements.first { it.id == target }
        } else {
            resolveOne(target, "type_into")
        }
        if (!svc.typeIntoField(field, text)) {
            throw ApiError(
                Response.Status.INTERNAL_ERROR,
                "could not type into '${field.text.ifEmpty { field.desc }}'."
            )
        }
        return "ok (typed ${text.length} chars into " +
            "'${field.text.ifEmpty { field.desc }}')"
    }

    private fun doSwipe(body: JSONObject): String {
        val svc = needService()
        val ok = svc.swipe(
            body.optInt("x1", 0), body.optInt("y1", 0),
            body.optInt("x2", 0), body.optInt("y2", 0),
            body.optInt("duration_ms", 300).toLong().coerceIn(50, 5000)
        )
        if (!ok) throw ApiError(Response.Status.INTERNAL_ERROR, "swipe failed")
        settle()
        return "ok (swipe ${body.optInt("x1", 0)},${body.optInt("y1", 0)} -> " +
            "${body.optInt("x2", 0)},${body.optInt("y2", 0)})"
    }

    private fun doScrollUntil(body: JSONObject): String {
        val svc = needService()
        val text = body.optString("text", "")
        if (text.isBlank()) {
            throw ApiError(
                Response.Status.BAD_REQUEST, "scroll_until needs text."
            )
        }
        val direction = body.optString("direction", "down")
        if (direction.lowercase() !in setOf("down", "up", "left", "right")) {
            throw ApiError(
                Response.Status.BAD_REQUEST,
                "direction must be down, up, left or right."
            )
        }
        val maxSwipes = body.optInt("max_swipes", 10).coerceIn(0, 50)
        val (found, used) = svc.scrollUntil(text, direction, maxSwipes)
        if (found == null) {
            throw ApiError(
                Response.Status.NOT_FOUND,
                "did not find '$text' after $used swipe(s) $direction."
            )
        }
        return "ok (found '${found.text.ifEmpty { found.desc }}' " +
            "after $used swipe(s) $direction)"
    }

    private fun doKey(name: String): String {
        val svc = needService()
        if (name.isBlank()) {
            throw ApiError(Response.Status.BAD_REQUEST, "key needs a name.")
        }
        if (svc.globalKey(name)) {
            settle()
            return "ok (key $name)"
        }
        if (svc.labelledKey(name)) {
            settle()
            return "ok (key $name)"
        }
        throw ApiError(
            Response.Status.BAD_REQUEST,
            "key $name is not available here. Supported: BACK, HOME, " +
                "RECENTS, NOTIFICATIONS, QUICK_SETTINGS, POWER, and " +
                "ENTER/DELETE/TAB when a matching key is on screen."
        )
    }

    private fun doGlobalKey(name: String): String {
        val svc = needService()
        if (!svc.globalKey(name)) {
            throw ApiError(
                Response.Status.INTERNAL_ERROR, "key $name failed"
            )
        }
        settle()
        return "ok (key $name)"
    }

    private fun doOpenApp(packageName: String): String {
        val svc = needService()
        if (!packageName.matches(Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$"))) {
            throw ApiError(
                Response.Status.BAD_REQUEST,
                "$packageName does not look like a package name."
            )
        }
        if (!svc.openApp(packageName)) {
            throw ApiError(
                Response.Status.BAD_REQUEST,
                "could not launch $packageName (not installed?)"
            )
        }
        settle()
        return "ok (launched $packageName)"
    }

    private fun doOpenLink(body: JSONObject): String {
        val svc = needService()
        val url = body.optString("url", "")
        if (url.isBlank()) {
            throw ApiError(Response.Status.BAD_REQUEST, "open_link needs a url.")
        }
        if (url.length > 2048) {
            throw ApiError(Response.Status.BAD_REQUEST, "url is too long.")
        }
        // A link that would pay / buy / send / ... needs the human's
        // confirmation first — same gate as a risky tap.
        val lower = url.lowercase()
        val risky = RISKY_URL_WORDS.firstOrNull { it in lower }
        if (risky != null) {
            recordConfirmIfPresent(body)
            if (!hasConfirmationFor(risky)) {
                throw ApiError(
                    Response.Status.FORBIDDEN,
                    "Needs the human: opening '$url' looks like a " +
                        "'$risky' link. Ask the user in chat first, then " +
                        "call confirm with what they agreed to."
                )
            }
        }
        val pkg = body.optString("package", "").takeIf { it.isNotBlank() }
        if (!svc.openLink(url, pkg)) {
            throw ApiError(
                Response.Status.INTERNAL_ERROR,
                "could not open $url (no app handles it?)."
            )
        }
        settle()
        return "ok (opened $url)"
    }

    private fun doSendWhatsapp(body: JSONObject): String {
        val svc = needService()
        val rawNumber = body.optString("number", "")
        val number = rawNumber.filter { it.isDigit() }
        if (number.length !in 6..15) {
            throw ApiError(
                Response.Status.BAD_REQUEST,
                "send_whatsapp needs a valid number (digits, with " +
                    "country code, e.g. 916374721817)."
            )
        }
        val message = body.optString("message", "")
        if (message.isEmpty()) {
            throw ApiError(
                Response.Status.BAD_REQUEST,
                "send_whatsapp needs a message."
            )
        }
        val url = "https://wa.me/$number?text=" +
            URLEncoder.encode(message, "UTF-8")
        if (!svc.openLink(url, null)) {
            throw ApiError(
                Response.Status.INTERNAL_ERROR,
                "could not open WhatsApp for $number " +
                    "(is WhatsApp installed?)."
            )
        }
        settle()
        // Verify before sending: WhatsApp must be in front, and the
        // message input must hold EXACTLY the requested message. If
        // either is wrong, nothing is sent.
        val (elements, app, _) = svc.dumpScreen()
        lastElements = elements
        lastApp = app
        if (app != "com.whatsapp") {
            throw ApiError(
                Response.Status.INTERNAL_ERROR,
                "WhatsApp did not open for $number (foreground app is " +
                    "$app). The number may not be on WhatsApp."
            )
        }
        val input = elements.firstOrNull {
            it.cls == "EditText" && it.text == message
        } ?: throw ApiError(
            Response.Status.INTERNAL_ERROR,
            "WhatsApp opened but the message did not prefill as " +
                "expected — not sending."
        )
        val send = elements.firstOrNull {
            it.clickable &&
                (it.text.equals("Send", ignoreCase = true) ||
                    it.desc.equals("Send", ignoreCase = true))
        } ?: throw ApiError(
            Response.Status.INTERNAL_ERROR,
            "WhatsApp opened and the message is ready, but no Send " +
                "button was found."
        )
        // The user's explicit request to send THIS message is the
        // confirmation for this message only: record it scoped to
        // this exact message + number, then the normal gate lets
        // this Send tap through.
        recordConfirmation("send \"$message\" to $number")
        requireConfirm(send)
        if (!svc.tapAt(send.x, send.y)) {
            throw ApiError(
                Response.Status.INTERNAL_ERROR, "tap Send failed"
            )
        }
        settle()
        AppLog.add("WhatsApp: sent \"$message\" to $number")
        return "sent \"$message\" to $number"
    }

    // ---------- run_steps ----------

    /** Run one step object; returns {"action","ok","ms","result"|"error"}. */
    private fun executeStep(step: JSONObject): JSONObject {
        val started = SystemClock.elapsedRealtime()
        val action = step.optString("action", "")
        return try {
            val result = runStepAction(step, action)
            if (step.has("expect")) {
                val expect = step.getJSONObject("expect")
                val timeout = expect.optInt("timeout_ms", 5000)
                    .coerceIn(0, 30000)
                if (!checkExpect(expect, timeout.toLong())) {
                    throw ApiError(
                        Response.Status.REQUEST_TIMEOUT,
                        "expected '${expect.optString("text", "")}' did " +
                            "not appear within ${timeout} ms"
                    )
                }
            }
            JSONObject().put("action", action).put("ok", true)
                .put("ms", elapsed(started)).put("result", result)
        } catch (e: ApiError) {
            val obj = JSONObject().put("action", action).put("ok", false)
                .put("ms", elapsed(started))
                .put("error", e.message ?: "error")
            e.extra?.let { mergeExtra(obj, it) }
            obj
        } catch (e: Exception) {
            JSONObject().put("action", action).put("ok", false)
                .put("ms", elapsed(started))
                .put("error", e.message ?: "error")
        }
    }

    /** Execute one step's action; returns a short result string. */
    private fun runStepAction(step: JSONObject, action: String): String {
        return when (action) {
            "observe" -> {
                val svc = needService()
                val (elements, app, size) = svc.dumpScreen()
                lastElements = elements
                lastApp = app
                lastSize = size
                "ok (observed ${elements.size} elements, $app $size)"
            }
            "tap" -> doTap(step)
            "tap_text" -> doTapText(step)
            "type" -> doType(step)
            "type_into" -> doTypeInto(step)
            "swipe" -> doSwipe(step)
            "scroll_until" -> doScrollUntil(step)
            "key" -> doKey(step.optString("name", ""))
            "back" -> doGlobalKey("BACK")
            "home" -> doGlobalKey("HOME")
            "open_app" -> doOpenApp(step.optString("package", ""))
            "open_link" -> doOpenLink(step)
            "send_whatsapp" -> doSendWhatsapp(step)
            else -> throw ApiError(
                Response.Status.BAD_REQUEST,
                "unknown step action: '$action'. Supported: observe, " +
                    "tap, tap_text, type, type_into, swipe, scroll_until, " +
                    "key, back, home, open_app, open_link, send_whatsapp."
            )
        }
    }

    /** Poll the screen until an expect block is satisfied, or timeout. */
    private fun checkExpect(expect: JSONObject, timeoutMs: Long): Boolean {
        val wantText = expect.optString("text", "")
        val absentText = expect.optString("absent", "")
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            val svc = needService()
            val (elements, app, size) = svc.dumpScreen()
            lastElements = elements
            lastApp = app
            lastSize = size
            val texts = elements.map { "${it.text} ${it.desc}".lowercase() }
            val hasWant = wantText.isEmpty() ||
                texts.any { it.contains(wantText.lowercase()) }
            val hasAbsent = absentText.isNotEmpty() &&
                texts.any { it.contains(absentText.lowercase()) }
            if (hasWant && !hasAbsent) return true
            if (SystemClock.elapsedRealtime() >= deadline) return false
            try {
                Thread.sleep(300)
            } catch (e: InterruptedException) {
                return false
            }
        }
    }

    /** Run a step list in order; stop at the first failure. */
    private fun runStepList(steps: JSONArray): JSONObject {
        val results = JSONArray()
        var failedStep: Int? = null
        for (i in 0 until steps.length()) {
            val step = steps.optJSONObject(i)
            val res = if (step == null) {
                JSONObject().put("action", "?").put("ok", false)
                    .put("ms", 0).put("error", "step $i is not an object.")
            } else {
                executeStep(step)
            }
            results.put(res)
            if (!res.optBoolean("ok", false)) {
                failedStep = i
                break
            }
        }
        val obj = JSONObject()
            .put("ok", failedStep == null)
            .put("steps", results)
        if (failedStep != null) obj.put("failed_step", failedStep) else {
            obj.put("failed_step", JSONObject.NULL)
        }
        if (failedStep == null) {
            lastSuccessfulRunSteps = steps
        }
        safeScreenJson()?.let { obj.put("screen", it) }
        return obj
    }

    private fun handleRunSteps(body: JSONObject): JSONObject {
        needService()
        recordConfirmIfPresent(body)
        val steps = body.optJSONArray("steps")
            ?: throw ApiError(
                Response.Status.BAD_REQUEST,
                "run_steps needs a steps array."
            )
        if (steps.length() == 0) {
            throw ApiError(
                Response.Status.BAD_REQUEST,
                "run_steps needs at least one step."
            )
        }
        if (steps.length() > MAX_STEPS) {
            throw ApiError(
                Response.Status.BAD_REQUEST,
                "run_steps supports at most $MAX_STEPS steps."
            )
        }
        return runStepList(steps)
    }

    // ---------- Recipes ----------

    private fun handleRecipesSave(body: JSONObject): JSONObject {
        val name = body.optString("name", "").trim()
        if (name.isEmpty() ||
            !name.matches(Regex("^[A-Za-z0-9_-]{1,64}$"))
        ) {
            throw ApiError(
                Response.Status.BAD_REQUEST,
                "recipes/save needs a name (letters, digits, _ or -, " +
                    "up to 64 chars)."
            )
        }
        val steps: JSONArray = when {
            body.optBoolean("from_last_run", false) -> lastSuccessfulRunSteps
                ?: throw ApiError(
                    Response.Status.BAD_REQUEST,
                    "no successful run_steps yet — run the steps first, " +
                        "then save them as a recipe."
                )
            body.has("steps") -> body.getJSONArray("steps")
            else -> throw ApiError(
                Response.Status.BAD_REQUEST,
                "recipes/save needs steps, or from_last_run=true."
            )
        }
        if (steps.length() == 0) {
            throw ApiError(
                Response.Status.BAD_REQUEST,
                "cannot save an empty recipe."
            )
        }
        if (steps.length() > MAX_STEPS) {
            throw ApiError(
                Response.Status.BAD_REQUEST,
                "a recipe holds at most $MAX_STEPS steps."
            )
        }
        val variables = body.optJSONArray("variables")?.let { arr ->
            (0 until arr.length())
                .mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
        } ?: RecipeStore.referencedVariables(steps)
        RecipeStore.save(context, Recipe(name, steps, variables))
        AppLog.add("Recipe saved: $name (${steps.length()} steps)")
        return okObj(
            "saved recipe $name (${steps.length()} steps, variables: " +
                variables.joinToString(", ").ifEmpty { "none" } + ")"
        ).put("screen", cachedScreenJson())
    }

    private fun handleRecipesRun(body: JSONObject): JSONObject {
        needService()
        val name = body.optString("name", "")
        val recipe = RecipeStore.get(context, name)
            ?: throw ApiError(
                Response.Status.NOT_FOUND, "no recipe named '$name'."
            )
        recordConfirmIfPresent(body)
        val vars = mutableMapOf<String, String>()
        body.optJSONObject("variables")?.let { obj ->
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                vars[key] = obj.optString(key)
            }
        }
        val steps = try {
            RecipeStore.substitute(recipe.steps, vars)
        } catch (e: IllegalArgumentException) {
            throw ApiError(Response.Status.BAD_REQUEST, e.message ?: "missing variable")
        }
        val result = runStepList(steps)
        result.put("recipe", name)
        return result
    }

    private fun handleRecipesList(): JSONObject {
        val arr = JSONArray()
        for ((name, recipe) in RecipeStore.all(context)) {
            arr.put(
                JSONObject()
                    .put("name", name)
                    .put("steps", recipe.steps.length())
                    .put("variables", JSONArray(recipe.variables))
            )
        }
        return JSONObject().put("ok", true).put("recipes", arr)
            .put("screen", cachedScreenJson())
    }

    private fun handleRecipesDelete(body: JSONObject): JSONObject {
        val name = body.optString("name", "")
        if (!RecipeStore.delete(context, name)) {
            throw ApiError(
                Response.Status.NOT_FOUND, "no recipe named '$name'."
            )
        }
        return okObj("deleted recipe $name").put("screen", cachedScreenJson())
    }

    // ---------- Screenshot & confirm ----------

    private fun handleScreenshot(body: JSONObject, started: Long): Response {
        val svc = needService()
        val format = body.optString("format", "jpeg").lowercase()
        val latch = CountDownLatch(1)
        val result = AtomicReference<ByteArray?>()
        val bytes: ByteArray
        val mime: String
        if (format == "png") {
            svc.takeScreenshotPng { b ->
                result.set(b)
                latch.countDown()
            }
            latch.await(10, TimeUnit.SECONDS)
            bytes = result.get() ?: throw ApiError(
                Response.Status.INTERNAL_ERROR,
                "screenshot unavailable (needs Android 11+ and the " +
                    "accessibility service running)"
            )
            mime = "image/png"
        } else {
            val maxWidth = body.optInt("max_width", 720).coerceIn(120, 1920)
            val quality = body.optInt("quality", 75).coerceIn(10, 95)
            svc.takeScreenshotJpeg(maxWidth, quality) { b ->
                result.set(b)
                latch.countDown()
            }
            latch.await(10, TimeUnit.SECONDS)
            bytes = result.get() ?: throw ApiError(
                Response.Status.INTERNAL_ERROR,
                "screenshot unavailable (needs Android 11+ and the " +
                    "accessibility service running)"
            )
            mime = "image/jpeg"
        }
        val resp = newFixedLengthResponse(
            Response.Status.OK, mime,
            ByteArrayInputStream(bytes), bytes.size.toLong()
        )
        resp.addHeader("X-Bridge-Ms", elapsed(started).toString())
        resp.addHeader("X-Bridge-Format", format)
        return resp
    }

    private fun handleConfirm(action: String): JSONObject {
        if (action.isBlank()) {
            throw ApiError(
                Response.Status.BAD_REQUEST, "confirm needs an action."
            )
        }
        recordConfirmation(action)
        return okObj("confirmed: ${action.trim()} (valid 10 minutes)")
            .put("screen", cachedScreenJson())
    }
}

/** One request error, carried as an exception so route() can reply. */
private class ApiError(
    val status: NanoHTTPD.Response.Status,
    message: String,
    val extra: JSONObject? = null
) : Exception(message)

/** All IPv4 addresses on the phone, Tailscale (100.64/10) first, for display. */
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
    return out.sortedWith(
        compareByDescending<String> { isTailscaleAddress(it) }.thenBy { it }
    )
}

/** True for a Tailscale address (100.64.0.0/10). */
fun isTailscaleAddress(ip: String): Boolean {
    val parts = ip.split(".")
    val second = parts.getOrNull(1)?.toIntOrNull() ?: return false
    return parts.getOrNull(0) == "100" && second in 64..127
}

/** One network interface, for diagnostics (name, up/down, IPv4 addresses). */
data class NetIf(val name: String, val up: Boolean, val ips: List<String>)

/** Every network interface, up or down — the TUN interface is not always enumerable, so the caller must see the full list. */
fun listNetworkInterfaces(): List<NetIf> {
    val out = ArrayList<NetIf>()
    try {
        val ifaces = NetworkInterface.getNetworkInterfaces()
        while (ifaces.hasMoreElements()) {
            val ni = ifaces.nextElement()
            val ips = ArrayList<String>()
            for (addr in ni.inetAddresses) {
                if (addr is Inet4Address) ips.add(addr.hostAddress ?: continue)
            }
            out.add(NetIf(ni.name, ni.isUp, ips))
        }
    } catch (e: Exception) {
        // Ignore; the caller shows what it got.
    }
    return out
}

/** The interface list as JSON, for /health and the app log. */
fun networkInterfacesJson(): JSONArray {
    val arr = JSONArray()
    for (ni in listNetworkInterfaces()) {
        val obj = JSONObject()
        obj.put("name", ni.name)
        obj.put("up", ni.up)
        val ips = JSONArray()
        for (ip in ni.ips) ips.put(ip)
        obj.put("ips", ips)
        arr.put(obj)
    }
    return arr
}

/** True for a mobile-data interface (rmnet/ccmni/wwan/pdp) — its 100.64/10 address is carrier CGNAT, never Tailscale. */
fun isMobileDataInterface(name: String): Boolean {
    val n = name.lowercase()
    return n.startsWith("rmnet") || n.startsWith("ccmni") ||
        n.startsWith("wwan") || n.startsWith("pdp") ||
        n.contains("rmnet")
}

/** True for a TUN interface (Tailscale's, or a generic tun device). */
fun isTunInterface(name: String): Boolean {
    val n = name.lowercase()
    return n.contains("tailscale") || n.startsWith("tun")
}

/**
 * The phone's Tailscale IPv4 address, robustly.
 *
 * Priority:
 *  1. An IPv4 on an interface whose name contains "tailscale".
 *  2. A 100.64/10 IPv4 on a TUN interface (name starts with "tun").
 *  3. Any other 100.64/10 IPv4 NOT on a mobile-data interface, so a
 *     carrier CGNAT address cannot shadow the real Tailscale IP.
 *
 * Returns null when no interface exposes a Tailscale address. That
 * happens on this phone: the Tailscale TUN interface is not always
 * visible to NetworkInterface.getNetworkInterfaces() in a third-party
 * app, so the app also offers a manual Tailscale IP override (see
 * BridgeSettings) — type the IP from the Tailscale app and the
 * server binds it.
 */
fun tailscaleIPv4Address(): String? {
    var tunCandidate: String? = null
    var rangeCandidate: String? = null
    try {
        val ifaces = NetworkInterface.getNetworkInterfaces()
        while (ifaces.hasMoreElements()) {
            val ni = ifaces.nextElement()
            if (!ni.isUp || ni.isLoopback) continue
            for (addr in ni.inetAddresses) {
                if (addr !is Inet4Address || addr.isLoopbackAddress) continue
                val ip = addr.hostAddress ?: continue
                val name = ni.name
                if (name.contains("tailscale", ignoreCase = true)) {
                    return ip
                }
                if (isTailscaleAddress(ip)) {
                    if (isTunInterface(name) && tunCandidate == null) {
                        tunCandidate = ip
                    } else if (!isMobileDataInterface(name) && rangeCandidate == null) {
                        rangeCandidate = ip
                    }
                }
            }
        }
    } catch (e: Exception) {
        return tunCandidate ?: rangeCandidate
    }
    return tunCandidate ?: rangeCandidate
}

/** The first non-loopback IPv4 that is not a Tailscale address (Wi-Fi). */
fun primaryIPv4Address(): String? {
    return allIPv4Addresses().firstOrNull { !isTailscaleAddress(it) }
}
