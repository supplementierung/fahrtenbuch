package de.buelow.fahrtenbuch

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Lokaler Zwischenspeicher für erkannte, noch nicht eingeordnete Fahrten.
 * Privatfahrten werden hier einfach gelöscht und verlassen nie das Handy.
 */
object TripStore {
    private const val PREFS = "fahrtenbuch_native"
    private const val KEY_PENDING = "pending_trips"
    private const val KEY_ENABLED = "detection_enabled"

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    fun pending(c: Context): JSONArray =
        try { JSONArray(prefs(c).getString(KEY_PENDING, "[]")) } catch (_: Exception) { JSONArray() }

    @Synchronized
    fun addPending(c: Context, trip: JSONObject) {
        val arr = pending(c)
        arr.put(trip)
        prefs(c).edit().putString(KEY_PENDING, arr.toString()).commit()
    }

    @Synchronized
    fun removePending(c: Context, id: String) {
        val arr = pending(c)
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("id") != id) out.put(o)
        }
        prefs(c).edit().putString(KEY_PENDING, out.toString()).commit()
    }

    fun isEnabled(c: Context) = prefs(c).getBoolean(KEY_ENABLED, false)

    fun setEnabled(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean(KEY_ENABLED, on).apply()
    }
}
