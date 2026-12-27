package com.framecape.musebridge

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject

/**
 * One on-screen element, in the same shape as the ADB leg's observe
 * output — so driving the phone feels exactly like driving the laptop:
 * numbered ids (n1, n2, ...), short class name, text, content
 * description, centre coordinates, clickable flag.
 */
data class UiElement(
    val id: String,
    val cls: String,
    val text: String,
    val desc: String,
    val x: Int,
    val y: Int,
    val clickable: Boolean
)

/** Flatten an accessibility tree into a numbered element list. */
fun flattenTree(root: AccessibilityNodeInfo?): List<UiElement> {
    val out = ArrayList<UiElement>()
    fun walk(node: AccessibilityNodeInfo?) {
        if (node == null) return
        try {
            val text = node.text?.toString().orEmpty()
            val desc = node.contentDescription?.toString().orEmpty()
            val clickable = node.isClickable
            if (text.isNotEmpty() || desc.isNotEmpty() || clickable) {
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                out.add(
                    UiElement(
                        id = "n${out.size + 1}",
                        cls = (node.className?.toString() ?: "").substringAfterLast('.'),
                        text = text,
                        desc = desc,
                        x = bounds.centerX(),
                        y = bounds.centerY(),
                        clickable = clickable
                    )
                )
            }
            for (i in 0 until node.childCount) {
                walk(node.getChild(i))
            }
        } catch (e: Exception) {
            // A stale node: skip it, keep the rest of the tree.
        }
    }
    walk(root)
    return out
}

/** Format elements exactly like the ADB leg's observe text. */
fun formatScreen(
    device: String,
    size: String,
    app: String,
    elements: List<UiElement>
): String {
    val lines = ArrayList<String>()
    lines.add("<screen device=$device size=$size app=$app>")
    for (el in elements) {
        val label = el.text.ifEmpty { el.desc }
        val desc = if (el.desc.isNotEmpty() && el.text.isNotEmpty()) " desc=\"${el.desc}\"" else ""
        val click = if (el.clickable) " clickable" else ""
        lines.add("${el.id} ${el.cls} \"$label\"$desc @${el.x},${el.y}$click")
    }
    lines.add("</screen>")
    return lines.joinToString("\n")
}

/**
 * Compact screen: one line per element, in the same shape as
 * formatScreen's lines but without the <screen> wrapper. The element
 * list from flattenTree already contains ONLY labelled (non-empty
 * text or description) or clickable elements, so this is exactly the
 * "labelled or clickable, one line each" view every response returns.
 */
fun compactScreenLines(elements: List<UiElement>): List<String> {
    return elements.map { el ->
        val label = el.text.ifEmpty { el.desc }
        val desc = if (el.desc.isNotEmpty() && el.text.isNotEmpty()) " desc=\"${el.desc}\"" else ""
        val click = if (el.clickable) " clickable" else ""
        "${el.id} ${el.cls} \"$label\"$desc @${el.x},${el.y}$click"
    }
}

/** Compact screen as JSON: {"app", "size", "screen": [one line each]}. */
fun compactScreenJson(
    app: String,
    size: String,
    elements: List<UiElement>
): JSONObject {
    val arr = JSONArray()
    for (line in compactScreenLines(elements)) arr.put(line)
    return JSONObject()
        .put("app", app)
        .put("size", size)
        .put("screen", arr)
}
