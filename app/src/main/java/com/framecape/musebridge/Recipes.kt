package com.framecape.musebridge

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Recipes: named, saved run_steps sequences with variables.
 *
 * A recipe is a successful run_steps sequence saved under a name, so
 * a repeated task runs in one call instead of a fresh round of
 * thinking each time. Steps may contain {{variable}} placeholders in
 * any string field; the values are supplied when the recipe runs.
 *
 * Recipes live in plain SharedPreferences on the phone (they contain
 * only UI steps — taps, text, package names — no tokens and no
 * secrets). Only save a sequence that completed successfully; the
 * server enforces this for `from_last_run` saves.
 */
data class Recipe(
    val name: String,
    val steps: JSONArray,
    val variables: List<String>
)

object RecipeStore {
    private const val PREFS = "bridge_recipes"
    private const val KEY = "recipes_json"

    /** All saved recipes, by name. */
    fun all(context: Context): Map<String, Recipe> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, null) ?: return emptyMap()
        val out = LinkedHashMap<String, Recipe>()
        try {
            val root = JSONObject(raw)
            val names = root.keys()
            while (names.hasNext()) {
                val name = names.next()
                val obj = root.optJSONObject(name) ?: continue
                out[name] = Recipe(
                    name,
                    obj.optJSONArray("steps") ?: JSONArray(),
                    obj.optJSONArray("variables")?.let { arr ->
                        (0 until arr.length()).mapNotNull { i ->
                            arr.optString(i).takeIf { it.isNotBlank() }
                        }
                    } ?: emptyList()
                )
            }
        } catch (e: Exception) {
            AppLog.add("Recipes: saved recipes are unreadable (${e.message})")
        }
        return out
    }

    fun get(context: Context, name: String): Recipe? = all(context)[name]

    fun save(context: Context, recipe: Recipe) {
        val root = JSONObject()
        for ((key, value) in all(context)) {
            if (key == recipe.name) continue
            root.put(key, recipeToJson(value))
        }
        root.put(recipe.name, recipeToJson(recipe))
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY, root.toString()).apply()
    }

    fun delete(context: Context, name: String): Boolean {
        val current = all(context)
        if (!current.containsKey(name)) return false
        val root = JSONObject()
        for ((key, value) in current) {
            if (key != name) root.put(key, recipeToJson(value))
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY, root.toString()).apply()
        return true
    }

    private fun recipeToJson(recipe: Recipe): JSONObject {
        val vars = JSONArray()
        for (v in recipe.variables) vars.put(v)
        return JSONObject()
            .put("steps", recipe.steps)
            .put("variables", vars)
    }

    /**
     * Replace {{variable}} placeholders in a step list with the
     * supplied values. Throws when a referenced variable has no
     * value — a recipe must never run with a placeholder left in.
     */
    fun substitute(steps: JSONArray, values: Map<String, String>): JSONArray {
        val out = JSONArray()
        for (i in 0 until steps.length()) {
            out.put(substituteValue(steps.get(i), values))
        }
        return out
    }

    private fun substituteValue(value: Any?, values: Map<String, String>): Any? {
        return when (value) {
            is String -> {
                var text: String = value
                val pattern = Regex("\\{\\{\\s*([A-Za-z0-9_]+)\\s*\\}\\}")
                for (match in pattern.findAll(value)) {
                    val name = match.groupValues[1]
                    val replacement = values[name]
                        ?: throw IllegalArgumentException(
                            "recipe needs a value for variable '$name'"
                        )
                    text = text.replace(match.value, replacement)
                }
                text
            }
            is JSONObject -> {
                val obj = JSONObject()
                val keys = value.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    obj.put(key, substituteValue(value.get(key), values))
                }
                obj
            }
            is JSONArray -> {
                val arr = JSONArray()
                for (i in 0 until value.length()) {
                    arr.put(substituteValue(value.get(i), values))
                }
                arr
            }
            else -> value
        }
    }

    /** Variable names referenced anywhere in a step list. */
    fun referencedVariables(steps: JSONArray): List<String> {
        val found = LinkedHashSet<String>()
        val pattern = Regex("\\{\\{\\s*([A-Za-z0-9_]+)\\s*\\}\\}")
        fun walk(value: Any?) {
            when (value) {
                is String -> for (m in pattern.findAll(value)) {
                    found.add(m.groupValues[1])
                }
                is JSONObject -> {
                    val keys = value.keys()
                    while (keys.hasNext()) walk(value.get(keys.next()))
                }
                is JSONArray -> for (i in 0 until value.length()) {
                    walk(value.get(i))
                }
            }
        }
        walk(steps)
        return found.toList()
    }
}
