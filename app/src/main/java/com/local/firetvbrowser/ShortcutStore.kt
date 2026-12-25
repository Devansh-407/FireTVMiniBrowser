package com.local.firetvbrowser

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class ShortcutItem(val label: String, val url: String)

object ShortcutStore {
    private const val PREFS_NAME = "firetv_browser_prefs"
    private const val KEY_SHORTCUTS = "shortcuts_json"

    private val defaultShortcuts = listOf(
        ShortcutItem("DuckDuckGo", "https://duckduckgo.com"),
        ShortcutItem("Wikipedia", "https://en.wikipedia.org"),
        ShortcutItem("YouTube", "https://m.youtube.com")
    )

    fun load(context: Context): MutableList<ShortcutItem> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_SHORTCUTS, null) ?: return defaultShortcuts.toMutableList()
        return try {
            val arr = JSONArray(raw)
            val result = mutableListOf<ShortcutItem>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val label = obj.optString("label").trim()
                val url = obj.optString("url").trim()
                if (label.isNotEmpty() && url.isNotEmpty()) {
                    result.add(ShortcutItem(label, url))
                }
            }
            if (result.isEmpty()) defaultShortcuts.toMutableList() else result
        } catch (_: Exception) {
            defaultShortcuts.toMutableList()
        }
    }

    fun save(context: Context, items: List<ShortcutItem>) {
        val arr = JSONArray()
        for (item in items) {
            arr.put(
                JSONObject()
                    .put("label", item.label)
                    .put("url", item.url)
            )
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SHORTCUTS, arr.toString())
            .apply()
    }
}
