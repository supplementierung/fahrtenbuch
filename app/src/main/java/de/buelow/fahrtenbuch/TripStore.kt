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
        // Zwischenstopps aller Teile + die Zwischenziele der Teilfahrten, in zeitlicher Reihenfolge
        val st = JSONArray()
        pick.forEachIndexed { i, o ->
            val inner = o.optJSONArray("stops")
            if (inner != null) for (j in 0 until inner.length()) st.put(inner.getJSONObject(j))
            if (i < pick.size - 1) {
                val nxt = pick[i + 1]
                val s = JSONObject().put("address", o.optString("toAddress")).put("from", o.optLong("end")).put("until", nxt.optLong("start"))
                if (o.has("toLat")) s.put("lat", o.optDouble("toLat")).put("lng", o.optDouble("toLng"))
                st.put(s)
            }
        }
        m.put("stops", st)
        for (k in listOf("fromLat", "fromLng")) if (first.has(k)) m.put(k, first.optDouble(k))
        for (k in listOf("toLat", "toLng")) if (last.has(k)) m.put(k, last.optDouble(k))
        rest.put(m)
        prefs(c).edit().putString(KEY_PENDING, rest.toString()).commit()
        return id
    }

    fun autoEndMinutes(c: Context) = prefs(c).getInt("auto_end_min", 20)

    /** „Ich fahre nicht" / „Privat": Erkennung schweigt, bis man aussteigt (höchstens 3 Std.). */
    fun snoozeUntilExit(c: Context) {
        prefs(c).edit().putLong("snooze_at", System.currentTimeMillis()).apply()
    }

    fun isSnoozed(c: Context): Boolean {
        val at = prefs(c).getLong("snooze_at", 0L)
        return at > 0 && System.currentTimeMillis() - at < 3 * 60 * 60_000L
    }

    fun clearSnooze(c: Context) {
        prefs(c).edit().remove("snooze_at").apply()
    }

    fun setAutoEndMinutes(c: Context, min: Int) {
        prefs(c).edit().putInt("auto_end_min", min.coerceIn(5, 60)).apply()
    }

    // ── Auslöser: Bewegung und/oder Bluetooth-Gerät im Auto (z. B. OOONO) ──

    const val MODE_CONFIRM = "confirm"   // Bewegung startet still, Auto-Gerät bestätigt
    const val MODE_BT_ONLY = "bt"        // nur Verbindung mit dem Auto-Gerät startet
    const val MODE_MOTION = "motion"     // nur Bewegungserkennung (wie früher)

    fun triggerMode(c: Context): String = prefs(c).getString("trigger_mode", MODE_MOTION) ?: MODE_MOTION

    fun setTriggerMode(c: Context, mode: String) {
        prefs(c).edit().putString("trigger_mode", mode).apply()
    }

    fun carAddress(c: Context): String = prefs(c).getString("car_addr", "") ?: ""
    fun carName(c: Context): String = prefs(c).getString("car_name", "") ?: ""

    fun setCarDevice(c: Context, address: String, name: String) {
        prefs(c).edit().putString("car_addr", address).putString("car_name", name).apply()
        if (triggerMode(c) == MODE_MOTION && address.isNotBlank()) setTriggerMode(c, MODE_CONFIRM)
    }

    fun isCarDevice(c: Context, address: String?, name: String?): Boolean {
        val a = carAddress(c); val n = carName(c)
        if (a.isBlank() && n.isBlank()) return false
        return (a.isNotBlank() && a.equals(address, ignoreCase = true)) ||
            (n.isNotBlank() && !name.isNullOrBlank() && n == name)
    }

    fun setCarConnected(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean("car_connected", on).putLong("car_connected_at", System.currentTimeMillis()).apply()
    }

    fun isCarConnected(c: Context) = prefs(c).getBoolean("car_connected", false)

    /** Zuletzt verbundene Bluetooth-Geräte (zum Anlernen des Auto-Geräts). */
    @Synchronized
    fun rememberDevice(c: Context, address: String, name: String) {
        val old = try { JSONArray(prefs(c).getString("recent_bt", "[]")) } catch (_: Exception) { JSONArray() }
        val out = JSONArray().put(JSONObject().put("address", address).put("name", name).put("at", System.currentTimeMillis()))
        for (i in 0 until old.length()) {
            val o = old.optJSONObject(i) ?: continue
            if (o.optString("address") != address && out.length() < 10) out.put(o)
        }
        prefs(c).edit().putString("recent_bt", out.toString()).apply()
    }

    fun recentDevices(c: Context): JSONArray =
        try { JSONArray(prefs(c).getString("recent_bt", "[]")) } catch (_: Exception) { JSONArray() }

    fun isEnabled(c: Context) = prefs(c).getBoolean(KEY_ENABLED, false)

    fun setEnabled(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean(KEY_ENABLED, on).apply()
    }
}
