package com.twig.app

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/** Reorder the matching slots, keeping other groups and newly added entries in place. */
internal fun <T> List<T>.inSavedItemOrder(ids: List<String>, idOf: (T) -> String): List<T> {
    val matching = ids.toSet()
    val entries = map { idOf(it) to it }
    val byId = entries.groupBy({ it.first }, { it.second })
    val next = matching.flatMap { byId[it].orEmpty() }.iterator()
    return entries.map { (id, item) -> if (id in matching) next.next() else item }
}

/** Move the latest stored records without changing their fields or opening their secrets. */
internal fun reorderSavedItems(
    prefs: SharedPreferences,
    key: String,
    ids: List<String>,
    idOf: (JSONObject) -> String,
) {
    val raw = prefs.getString(key, null) ?: return
    val sorted = runCatching {
        val array = JSONArray(raw)
        val current = List(array.length()) { array.getJSONObject(it) }
        current.inSavedItemOrder(ids, idOf).takeIf { it != current }
    }.getOrNull() ?: return
    prefs.edit().putString(key, JSONArray(sorted).toString()).apply()
}
