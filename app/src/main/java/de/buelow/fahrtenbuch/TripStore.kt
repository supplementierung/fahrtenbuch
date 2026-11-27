package de.buelow.fahrtenbuch

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import kotlin.math.roundToInt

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

    /** Mehrere offene Fahrten zu einer zusammenlegen. Gibt die neue ID zurück. */
    @Synchronized
    fun mergePending(c: Context, ids: Set<String>): String? {
        val arr = pending(c)
        val pick = mutableListOf<JSONObject>()
        val rest = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("id") in ids) pick += o else rest.put(o)
        }
        if (pick.size < 2) return null
        pick.sortBy { it.optLong("start") }
        val first = pick.first()
        val last = pick.last()
        val km = (pick.sumOf { it.optDouble("km", 0.0) } * 10).roundToInt() / 10.0
        val id = UUID.randomUUID().toString()
        val m = JSONObject()
            .put("id", id)
            .put("start", first.optLong("start"))
            .put("end", pick.maxOf { it.optLong("end") })
            .put("km", km)
            .put("fromAddress", first.optString("fromAddress"))
            .put("toAddress", last.optString("toAddress"))
            .put("merged", pick.size)
        for (k in listOf("fromLat", "fromLng")) if (first.has(k)) m.put(k, first.optDouble(k))
        for (k in listOf("toLat", "toLng")) if (last.has(k)) m.put(k, last.optDouble(k))
        rest.put(m)
        prefs(c).edit().putString(KEY_PENDING, rest.toString()).commit()
        return id
    }

    fun autoEndMinutes(c: Context) = prefs(c).getInt("auto_end_min", 15)

    fun setAutoEndMinutes(c: Context, min: Int) {
        prefs(c).edit().putInt("auto_end_min", min.coerceIn(5, 60)).apply()
    }

    fun isEnabled(c: Context) = prefs(c).getBoolean(KEY_ENABLED, false)

    fun setEnabled(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean(KEY_ENABLED, on).apply()
    }
}
