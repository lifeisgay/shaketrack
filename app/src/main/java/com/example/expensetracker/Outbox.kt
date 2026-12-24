package com.example.expensetracker

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

/** Entries saved on this phone that the sheet hasn't confirmed yet. Survives restarts. */
object Outbox {
    fun prefs(c: Context): SharedPreferences =
        c.applicationContext.getSharedPreferences("outbox", Context.MODE_PRIVATE)

    fun put(c: Context, entry: JSONObject) {
        prefs(c).edit().putString(entry.getString("id"), entry.toString()).commit()
    }

    fun remove(c: Context, id: String) {
        prefs(c).edit().remove(id).commit()
    }

    /** Taken back on this phone; hidden until the sheet confirms it's gone. */
    fun takeBack(c: Context, id: String) {
        prefs(c).edit().remove(id).putString("$GONE$id", "").commit()
    }

    fun takenBack(c: Context, id: String) = prefs(c).contains("$GONE$id")

    fun confirmGone(c: Context, id: String) = remove(c, "$GONE$id")

    private const val GONE = "gone:"

    /** Newest first. */
    fun all(c: Context): List<JSONObject> = prefs(c).all.filterKeys { !it.startsWith(GONE) }.values
        .mapNotNull { try { JSONObject(it as String) } catch (_: Exception) { null } }
        .sortedByDescending { it.optLong("ts") }
}
